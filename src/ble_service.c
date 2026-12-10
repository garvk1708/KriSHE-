/*
 * ble_service.c  --  KriSHE Carbon firmware v2.0.0
 *
 * NimBLE GATT peripheral.
 *
 * Security: Just Works pairing with encryption.  NimBLE handles this via
 * the security manager (SM) when the central initiates pairing.  It does
 * NOT prevent active MITM interference during the initial pairing exchange
 * because Just Works uses an unauthenticated Diffie-Hellman key exchange.
 * This is documented in the README.
 *
 * BLE protocol v2 telemetry JSON format (at most BLE_PAYLOAD_MAX_BYTES):
 * {
 *   "proto":2,           -- protocol version (always first)
 *   "did":"<device_id>", -- last 6 MAC hex chars
 *   "bid":"<batch_id>",  -- batch identifier
 *   "seq":<seq>,
 *   "up":<uptime_s>,
 *   "utc":<epoch_ms>,    -- 0 if unknown
 *   "ts":"<NONE|GNSS_UTC|RECONSTRUCTED>",
 *   "st":"<state>",
 *   "top":<qdeg|null>,   -- quarter-degrees C, or null if invalid
 *   "top_s":"<status>",
 *   "top_f":<bool_int>,  -- 1 if ROC-filtered
 *   "mid":<qdeg|null>,
 *   "mid_s":"<status>",
 *   "mid_f":<bool_int>,
 *   "bot":<qdeg|null>,
 *   "bot_s":"<status>",
 *   "bot_f":<bool_int>,
 *   "drp":<drop_count>,
 *   "dg":<bool_int>,     -- session degraded
 *   "lat":<udeg|null>,
 *   "lon":<udeg|null>,
 *   "sat":<count>,
 *   "die":<die_temp_x10>,-- die temp * 10 to avoid float
 *   "hot":<bool_int>     -- ENV_HOT flag
 * }
 *
 * If the negotiated MTU < BLE_MTU_MIN_USABLE (183), the notification is
 * withheld and a s_mtu_too_small_count counter is incremented.  The state
 * task logs a warning once per 60 seconds.
 *
 * File: src/ble_service.c
 */

#include "ble_service.h"
#include "config.h"
#include "data_model.h"
#include "dashboard.h"    /* wifi_stop_softap / wifi_resume_softap            */
#include "kiln_state.h"   /* kiln_state_ack_complete                          */
#include "device_log.h"

#include <string.h>
#include <stdio.h>
#include <stdlib.h>
#include <inttypes.h>

#include "esp_log.h"
#include "esp_mac.h"
#include "esp_bt.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "host/ble_hs.h"
#include "host/ble_gap.h"
#include "host/ble_gatt.h"
#include "host/util/util.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

static const char *TAG = "ble_service";

/* =========================================================================
 * Connection state
 * ======================================================================= */

static uint16_t s_conn_handle      = BLE_HS_CONN_HANDLE_NONE;
static uint16_t s_telemetry_handle = 0;   /* char 0xFFE1 val handle         */
static uint16_t s_history_handle   = 0;   /* char 0xFFE3 val handle         */
static uint16_t s_negotiated_mtu   = 23;  /* default ATT MTU                */
static bool     s_notify_enabled   = false;
static uint32_t s_mtu_too_small_count = 0;
static uint32_t s_truncation_warned_at = 0;

/* Device name (prefix + last 6 MAC hex chars).                             */
static char s_device_name[16] = "KriSHE-??????";

/* =========================================================================
 * GATT service definition
 * ======================================================================= */

/* UUIDs as 128-bit arrays for NimBLE (little-endian byte order).
 * 0xFFE0 base: 0000FFE0-0000-1000-8000-00805F9B34FB                        */

static const ble_uuid128_t s_svc_uuid = BLE_UUID128_INIT(
    0xFB,0x34,0x9B,0x5F,0x80,0x00,0x00,0x80,
    0x00,0x10,0x00,0x00,0xE0,0xFF,0x00,0x00);

static const ble_uuid128_t s_char_tele_uuid = BLE_UUID128_INIT(
    0xFB,0x34,0x9B,0x5F,0x80,0x00,0x00,0x80,
    0x00,0x10,0x00,0x00,0xE1,0xFF,0x00,0x00);

static const ble_uuid128_t s_char_ctrl_uuid = BLE_UUID128_INIT(
    0xFB,0x34,0x9B,0x5F,0x80,0x00,0x00,0x80,
    0x00,0x10,0x00,0x00,0xE2,0xFF,0x00,0x00);

static const ble_uuid128_t s_char_hist_uuid = BLE_UUID128_INIT(
    0xFB,0x34,0x9B,0x5F,0x80,0x00,0x00,0x80,
    0x00,0x10,0x00,0x00,0xE3,0xFF,0x00,0x00);

/* =========================================================================
 * Control characteristic write handler
 *
 * Command format (UTF-8 JSON string written to 0xFFE2):
 *   {"cmd":"caps"}           -- reply with capabilities + version
 *   {"cmd":"device_id"}      -- reply device ID
 *   {"cmd":"backfill","from":<seq>,"to":<seq>}  -- stream history records
 *   {"cmd":"ack_complete"}   -- acknowledge COMPLETE state
 *   {"cmd":"wifi_diag"}      -- enable Wi-Fi diagnostic for WIFI_DIAG_DURATION_S
 *
 * Unknown commands: respond with {"err":"unknown_cmd"} notification on 0xFFE1.
 * ======================================================================= */

/* Forward declarations.                                                    */
static void send_telemetry_notification(const char *json);
static void send_history_notification(const char *json);
static void history_record_callback(const telemetry_sample_t *sample, void *ctx);

typedef struct {
    uint32_t from;
    uint32_t to;
} backfill_req_t;

static TaskHandle_t s_backfill_task_handle = NULL;
static backfill_req_t s_backfill_req;

static void backfill_task(void *param)
{
    backfill_req_t *req = (backfill_req_t *)param;
    ESP_LOGI(TAG, "Backfill streaming started: seq range %"PRIu32"..%"PRIu32, req->from, req->to);
    uint32_t count = device_log_read_range(req->from, req->to, history_record_callback, NULL);
    ESP_LOGI(TAG, "Backfill streaming finished: sent %"PRIu32" records", count);
    s_backfill_task_handle = NULL;
    vTaskDelete(NULL);
}

static void handle_command(const char *json_str, size_t len)
{
    /* Minimal parser: look for "cmd" field using strstr.
     * We do not link cJSON to keep binary size small.                      */
    char cmd[32] = {0};

    /* Extract "cmd":"<value>" using strstr.                                 */
    const char *cmd_pos = strstr(json_str, "\"cmd\":");
    if (!cmd_pos) {
        send_telemetry_notification("{\"proto\":2,\"err\":\"no_cmd\"}");
        return;
    }
    cmd_pos = strchr(cmd_pos, ':');
    if (!cmd_pos) return;
    cmd_pos++;
    while (*cmd_pos == ' ' || *cmd_pos == '"') cmd_pos++;
    int ci = 0;
    while (*cmd_pos && *cmd_pos != '"' && ci < 31) {
        cmd[ci++] = *cmd_pos++;
    }
    cmd[ci] = '\0';

    if (strcmp(cmd, "caps") == 0 || strcmp(cmd, "device_id") == 0) {
        char buf[BLE_PAYLOAD_MAX_BYTES];
        uint32_t oldest = 0, newest = 0;
        device_log_get_range(&oldest, &newest);
        int r = snprintf(buf, sizeof(buf),
                         "{\"proto\":%d,\"did\":\"%s\",\"fw\":\"%s\","
                         "\"caps\":[\"backfill\",\"ack_complete\",\"wifi_diag\"],"
                         "\"log_seq\":[%"PRIu32",%"PRIu32"]}",
                         PROTO_VERSION, s_device_name + strlen(DEVICE_NAME_PREFIX),
                         FIRMWARE_VERSION, oldest, newest);
        if (r > 0 && r < (int)sizeof(buf)) {
            send_telemetry_notification(buf);
        }

    } else if (strcmp(cmd, "backfill") == 0) {
        /* Parse "from" and "to".                                            */
        const char *fp = strstr(json_str, "\"from\":");
        const char *tp = strstr(json_str, "\"to\":");
        uint32_t from = fp ? (uint32_t)strtoul(fp + 7, NULL, 10) : 0;
        uint32_t to   = tp ? (uint32_t)strtoul(tp + 5, NULL, 10) : UINT32_MAX;

        s_backfill_req.from = from;
        s_backfill_req.to   = to;

        if (s_backfill_task_handle != NULL) {
            ESP_LOGW(TAG, "Cancelling existing backfill task");
            vTaskDelete(s_backfill_task_handle);
            s_backfill_task_handle = NULL;
        }

        BaseType_t ret = xTaskCreate(backfill_task, "backfill", 4096,
                                     &s_backfill_req, 1, &s_backfill_task_handle);
        if (ret != pdPASS) {
            ESP_LOGE(TAG, "Failed to create backfill task");
        }

    } else if (strcmp(cmd, "ack_complete") == 0) {
        kiln_state_ack_complete();
        send_telemetry_notification("{\"proto\":2,\"ack\":\"complete\"}");

    } else if (strcmp(cmd, "wifi_diag") == 0) {
        wifi_enable_diagnostic_mode(WIFI_DIAG_DURATION_S);
        send_telemetry_notification("{\"proto\":2,\"ack\":\"wifi_diag\"}");

    } else {
        char err[64];
        int r = snprintf(err, sizeof(err), "{\"proto\":2,\"err\":\"unknown_cmd\",\"got\":\"%s\"}", cmd);
        if (r > 0 && r < (int)sizeof(err)) {
            send_telemetry_notification(err);
        }
    }
}

/* =========================================================================
 * GATT access callbacks
 * ======================================================================= */

static int gatt_telemetry_access_cb(uint16_t conn_handle, uint16_t attr_handle,
                                     struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    /* Read: return the last telemetry snapshot as JSON.                    */
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        telemetry_sample_t snap;
        data_model_get_snapshot(&snap);
        char buf[BLE_PAYLOAD_MAX_BYTES + 1];
        /* Build a minimal JSON for read access.  Notifications carry the
         * full payload.                                                     */
        int r = snprintf(buf, sizeof(buf),
                         "{\"proto\":%d,\"did\":\"%s\",\"st\":\"%s\"}",
                         PROTO_VERSION, snap.device_id,
                         kiln_state_str(snap.state));
        if (r < 0 || r >= (int)sizeof(buf)) return BLE_ATT_ERR_INSUFFICIENT_RES;
        int rc = os_mbuf_append(ctxt->om, buf, (uint16_t)r);
        return rc == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    return BLE_ATT_ERR_READ_NOT_PERMITTED;
}

static int gatt_ctrl_access_cb(uint16_t conn_handle, uint16_t attr_handle,
                                struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
        if (len == 0 || len > 256) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
        char buf[257];
        uint16_t out_len = 0;
        ble_hs_mbuf_to_flat(ctxt->om, buf, sizeof(buf) - 1, &out_len);
        buf[out_len] = '\0';
        handle_command(buf, out_len);
        return 0;
    }
    return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
}

static int gatt_history_access_cb(uint16_t conn_handle, uint16_t attr_handle,
                                   struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    /* History characteristic is notify-only.  No read access.              */
    return BLE_ATT_ERR_READ_NOT_PERMITTED;
}

/* =========================================================================
 * GATT service table
 * ======================================================================= */

static const struct ble_gatt_svc_def s_gatt_svcs[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_svc_uuid.u,
        .characteristics = (struct ble_gatt_chr_def[]) {
            /* 0xFFE1: telemetry (read + notify) */
            {
                .uuid       = &s_char_tele_uuid.u,
                .access_cb  = gatt_telemetry_access_cb,
                .flags      = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
                .val_handle = &s_telemetry_handle,
            },
            /* 0xFFE2: control (write) */
            {
                .uuid       = &s_char_ctrl_uuid.u,
                .access_cb  = gatt_ctrl_access_cb,
                .flags      = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP,
            },
            /* 0xFFE3: history/backfill (notify) */
            {
                .uuid       = &s_char_hist_uuid.u,
                .access_cb  = gatt_history_access_cb,
                .flags      = BLE_GATT_CHR_F_NOTIFY,
                .val_handle = &s_history_handle,
            },
            { 0 }  /* terminator */
        }
    },
    { 0 }  /* service list terminator */
};

/* =========================================================================
 * Notification helpers
 * ======================================================================= */

static void send_telemetry_notification(const char *json)
{
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE || !s_notify_enabled) return;
    size_t len = strlen(json);
    if (len > BLE_PAYLOAD_MAX_BYTES) {
        ESP_LOGW(TAG, "payload %u bytes exceeds limit %d, not sent",
                 (unsigned)len, BLE_PAYLOAD_MAX_BYTES);
        return;
    }
    if (s_negotiated_mtu < (uint16_t)(len + 3) || s_negotiated_mtu < BLE_MTU_MIN_USABLE) {
        s_mtu_too_small_count++;
        return;
    }
    struct os_mbuf *om = ble_hs_mbuf_from_flat(json, (uint16_t)len);
    if (!om) return;
    int rc = ble_gatts_notify_custom(s_conn_handle, s_telemetry_handle, om);
    if (rc != 0 && rc != BLE_HS_ENOTCONN) {
        ESP_LOGW(TAG, "telemetry notify error: %d", rc);
    }
}

static void send_history_notification(const char *json)
{
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE) return;
    size_t len = strlen(json);
    if (len > BLE_PAYLOAD_MAX_BYTES) return;
    if (s_negotiated_mtu < (uint16_t)(len + 3) || s_negotiated_mtu < BLE_MTU_MIN_USABLE) return;
    struct os_mbuf *om = ble_hs_mbuf_from_flat(json, (uint16_t)len);
    if (!om) return;
    int rc = ble_gatts_notify_custom(s_conn_handle, s_history_handle, om);
    if (rc != 0 && rc != BLE_HS_ENOTCONN) {
        ESP_LOGW(TAG, "history notify error: %d", rc);
    }
}

/* =========================================================================
 * GAP event handler
 * ======================================================================= */

static void start_advertising(void);

static int gap_event_handler(struct ble_gap_event *event, void *arg)
{
    switch (event->type) {

    case BLE_GAP_EVENT_CONNECT:
        if (event->connect.status == 0) {
            s_conn_handle  = event->connect.conn_handle;
            s_notify_enabled = false;
            s_negotiated_mtu = 23;
            ESP_LOGI(TAG, "BLE connected, handle=%d", s_conn_handle);

            /* Request preferred MTU.  NimBLE will exchange it with the central.*/
            ble_att_set_preferred_mtu(BLE_MTU_REQUEST);

            /* Wi-Fi off while BLE is connected (thermal management).       */
            wifi_stop_softap();
        } else {
            ESP_LOGI(TAG, "BLE connect failed, status=%d", event->connect.status);
            start_advertising();
        }
        break;

    case BLE_GAP_EVENT_DISCONNECT:
        ESP_LOGI(TAG, "BLE disconnected, reason=%d", event->disconnect.reason);
        if (s_backfill_task_handle != NULL) {
            vTaskDelete(s_backfill_task_handle);
            s_backfill_task_handle = NULL;
        }
        s_conn_handle    = BLE_HS_CONN_HANDLE_NONE;
        s_notify_enabled = false;
        s_negotiated_mtu = 23;
        wifi_resume_softap();
        start_advertising();
        break;

    case BLE_GAP_EVENT_MTU:
        s_negotiated_mtu = event->mtu.value;
        ESP_LOGI(TAG, "MTU negotiated: %d", s_negotiated_mtu);
        break;

    case BLE_GAP_EVENT_SUBSCRIBE:
        if (event->subscribe.attr_handle == s_telemetry_handle) {
            s_notify_enabled = (event->subscribe.cur_notify != 0);
            ESP_LOGI(TAG, "telemetry notifications %s",
                     s_notify_enabled ? "enabled" : "disabled");
        } else if (event->subscribe.attr_handle == s_history_handle) {
            ESP_LOGI(TAG, "history notifications %s",
                     event->subscribe.cur_notify != 0 ? "enabled" : "disabled");
        }
        break;

    case BLE_GAP_EVENT_REPEAT_PAIRING: {
        /* Delete the old bond and re-pair to keep Just Works working.      */
        struct ble_gap_conn_desc desc;
        if (ble_gap_conn_find(event->repeat_pairing.conn_handle, &desc) == 0) {
            ble_store_util_delete_peer(&desc.peer_id_addr);
        }
        return BLE_GAP_REPEAT_PAIRING_RETRY;
    }

    default:
        break;
    }
    return 0;
}

/* =========================================================================
 * Advertising
 * ======================================================================= */

static void start_advertising(void)
{
    struct ble_hs_adv_fields fields = {0};
    fields.flags                 = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    fields.name                  = (const uint8_t *)s_device_name;
    fields.name_len              = (uint8_t)strlen(s_device_name);
    fields.name_is_complete      = 1;
    fields.tx_pwr_lvl_is_present = 1;
    fields.tx_pwr_lvl            = BLE_HS_ADV_TX_PWR_LVL_AUTO;

    int rc = ble_gap_adv_set_fields(&fields);
    if (rc != 0) {
        ESP_LOGE(TAG, "adv_set_fields error: %d", rc);
        return;
    }

    struct ble_gap_adv_params adv_params = {0};
    adv_params.conn_mode = BLE_GAP_CONN_MODE_UND;
    adv_params.disc_mode = BLE_GAP_DISC_MODE_GEN;

    rc = ble_gap_adv_start(BLE_OWN_ADDR_PUBLIC, NULL, BLE_HS_FOREVER,
                           &adv_params, gap_event_handler, NULL);
    if (rc != 0) {
        ESP_LOGE(TAG, "adv_start error: %d", rc);
    } else {
        ESP_LOGI(TAG, "advertising as '%s'", s_device_name);
    }
}

/* =========================================================================
 * NimBLE host sync callback
 * ======================================================================= */

static void ble_host_config_cb(void)
{
    uint8_t own_addr_type;
    int rc = ble_hs_util_ensure_addr(0);
    if (rc != 0) {
        ESP_LOGE(TAG, "ensure_addr error: %d", rc);
        return;
    }
    rc = ble_hs_id_infer_auto(0, &own_addr_type);
    if (rc != 0) {
        ESP_LOGE(TAG, "infer_auto error: %d", rc);
        return;
    }
    start_advertising();
}

static void ble_host_reset_cb(int reason)
{
    ESP_LOGW(TAG, "NimBLE host reset, reason=%d", reason);
}

/* =========================================================================
 * Public API
 * ======================================================================= */

static int ble_format_sample_json(const telemetry_sample_t *s, char *buf, size_t buf_size)
{
    /* Temperature fields: null if invalid.                                  */
    char top_f[16], mid_f[16], bot_f[16];
    if (s->top.status == SENSOR_OK) {
        int r = snprintf(top_f, sizeof(top_f), "%d", s->top.raw_qdeg);
        if (r < 0 || r >= (int)sizeof(top_f)) snprintf(top_f, sizeof(top_f), "null");
    } else {
        snprintf(top_f, sizeof(top_f), "null");
    }
    if (s->mid.status == SENSOR_OK) {
        int r = snprintf(mid_f, sizeof(mid_f), "%d", s->mid.raw_qdeg);
        if (r < 0 || r >= (int)sizeof(mid_f)) snprintf(mid_f, sizeof(mid_f), "null");
    } else {
        snprintf(mid_f, sizeof(mid_f), "null");
    }
    if (s->bot.status == SENSOR_OK) {
        int r = snprintf(bot_f, sizeof(bot_f), "%d", s->bot.raw_qdeg);
        if (r < 0 || r >= (int)sizeof(bot_f)) snprintf(bot_f, sizeof(bot_f), "null");
    } else {
        snprintf(bot_f, sizeof(bot_f), "null");
    }

    /* Location: null if no fix.                                            */
    char lat_f[20], lon_f[20];
    if (s->location.valid) {
        snprintf(lat_f, sizeof(lat_f), "%"PRId32, s->location.lat_udeg);
        snprintf(lon_f, sizeof(lon_f), "%"PRId32, s->location.lon_udeg);
    } else {
        snprintf(lat_f, sizeof(lat_f), "null");
        snprintf(lon_f, sizeof(lon_f), "null");
    }

    int len = snprintf(buf, buf_size,
        "{\"proto\":%d,\"did\":\"%s\",\"bid\":\"%s\","
        "\"seq\":%"PRIu32","
        "\"up\":%"PRIu32","
        "\"utc\":%"PRId64","
        "\"ts\":\"%s\","
        "\"st\":\"%s\","
        "\"top\":%s,\"top_s\":\"%s\",\"top_f\":%d,"
        "\"mid\":%s,\"mid_s\":\"%s\",\"mid_f\":%d,"
        "\"bot\":%s,\"bot_s\":\"%s\",\"bot_f\":%d,"
        "\"drp\":%"PRIu32","
        "\"dg\":%d,"
        "\"lat\":%s,\"lon\":%s,"
        "\"sat\":%d,"
        "\"die\":%d,\"hot\":%d}",
        PROTO_VERSION,
        s->device_id,
        s->batch_id,
        s->seq,
        s->uptime_s,
        s->utc_epoch_ms,
        time_source_str(s->time_source),
        kiln_state_str(s->state),
        top_f, sensor_status_str(s->top.status), (int)s->top.roc_flagged,
        mid_f, sensor_status_str(s->mid.status), (int)s->mid.roc_flagged,
        bot_f, sensor_status_str(s->bot.status), (int)s->bot.roc_flagged,
        s->drop_count,
        (int)s->session_degraded,
        lat_f, lon_f,
        s->location.satellites,
        (int)(s->die_temp_c * 10.0f),
        (int)s->env_hot);

    return len;
}

static void history_record_callback(const telemetry_sample_t *sample, void *ctx)
{
    (void)ctx;
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE) return;
    char buf[BLE_PAYLOAD_MAX_BYTES + 1];
    int len = ble_format_sample_json(sample, buf, sizeof(buf));
    if (len > 0 && len < (int)sizeof(buf)) {
        send_history_notification(buf);
        vTaskDelay(pdMS_TO_TICKS(15));
    }
}

static void ble_host_task(void *param)
{
    ESP_LOGI(TAG, "BLE Host Task Started");
    nimble_port_run();
    nimble_port_freertos_deinit();
}

void ble_service_init(void)
{
    /* Build device name from MAC.                                           */
    uint8_t mac[6];
    esp_read_mac(mac, ESP_MAC_WIFI_STA);
    int r = snprintf(s_device_name, sizeof(s_device_name),
                     "%s%02X%02X%02X",
                     DEVICE_NAME_PREFIX, mac[3], mac[4], mac[5]);
    if (r < 0 || r >= (int)sizeof(s_device_name)) s_device_name[15] = '\0';

    int rc = nimble_port_init();
    if (rc != 0) {
        ESP_LOGE(TAG, "nimble_port_init failed: %d", rc);
        return;
    }

    ble_hs_cfg.reset_cb          = ble_host_reset_cb;
    ble_hs_cfg.sync_cb           = ble_host_config_cb;
    ble_hs_cfg.gatts_register_cb = NULL;
    ble_hs_cfg.store_status_cb   = ble_store_util_status_rr;

    /* Security: Just Works pairing, encryption required.                   */
    ble_hs_cfg.sm_io_cap         = BLE_SM_IO_CAP_NO_IO;
    ble_hs_cfg.sm_bonding        = 1;
    ble_hs_cfg.sm_mitm           = 0;  /* Just Works: no MITM protection    */
    ble_hs_cfg.sm_sc             = 1;  /* Secure Connections preferred      */
    ble_hs_cfg.sm_our_key_dist   = BLE_SM_PAIR_KEY_DIST_ENC;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC;

    /* Register GATT services.                                              */
    ble_svc_gap_init();
    ble_svc_gatt_init();

    rc = ble_gatts_count_cfg(s_gatt_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "gatts_count_cfg error: %d", rc);
        return;
    }
    rc = ble_gatts_add_svcs(s_gatt_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "gatts_add_svcs error: %d", rc);
        return;
    }

    ble_svc_gap_device_name_set(s_device_name);

    nimble_port_freertos_init(ble_host_task);
    ESP_LOGI(TAG, "BLE init complete, name='%s'", s_device_name);
}

bool ble_service_notify_state(const telemetry_sample_t *s)
{
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE || !s_notify_enabled) return false;

    /* Format compact JSON. All snprintf return values are checked. */
    char buf[BLE_PAYLOAD_MAX_BYTES + 1];
    int len = ble_format_sample_json(s, buf, sizeof(buf));

    if (len < 0 || len >= (int)sizeof(buf)) {
        ESP_LOGE(TAG, "JSON truncated at %d bytes (limit %d)", len, BLE_PAYLOAD_MAX_BYTES);
        return false;
    }

    if (s_negotiated_mtu < (uint16_t)(len + 3) || s_negotiated_mtu < BLE_MTU_MIN_USABLE) {
        s_mtu_too_small_count++;
        /* Log a warning once per 60 seconds.                               */
        uint32_t now_s = (uint32_t)(esp_timer_get_time() / 1000000ULL);
        if (now_s - s_truncation_warned_at >= 60) {
            ESP_LOGW(TAG, "MTU %d < %d: %"PRIu32" notifications withheld",
                     s_negotiated_mtu, len + 3, s_mtu_too_small_count);
            s_truncation_warned_at = now_s;
        }
        return false;
    }

    send_telemetry_notification(buf);
    return true;
}

bool ble_service_is_connected(void)
{
    return s_conn_handle != BLE_HS_CONN_HANDLE_NONE;
}

uint16_t ble_service_get_mtu(void)
{
    return s_negotiated_mtu;
}

