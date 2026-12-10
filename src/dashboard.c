/*
 * dashboard.c  --  KriSHE Carbon firmware v2.0.0
 *
 * Wi-Fi SoftAP with MAC-derived SSID and NVS-stored random password.
 * HTTP REST endpoint /api/status returns the live telemetry snapshot.
 *
 * Wi-Fi / BLE cycling is made leak-safe by calling esp_wifi_stop() and
 * esp_wifi_start() rather than destroying the driver, so the TCP/IP adapter
 * is never torn down (which would leak lwIP netconn objects on some IDF
 * versions).
 *
 * Soak procedure: see the test section in the README.
 *
 * File: src/dashboard.c
 */

#include "dashboard.h"
#include "config.h"
#include "data_model.h"

#include <string.h>
#include <stdio.h>
#include <inttypes.h>

#include "esp_log.h"
#include "esp_wifi.h"
#include "esp_event.h"
#include "esp_mac.h"
#include "esp_http_server.h"
#include "nvs_flash.h"
#include "nvs.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

static const char *TAG = "dashboard";

static httpd_handle_t s_server      = NULL;
static bool           s_wifi_active = false;
static bool           s_diag_mode   = false;
static int64_t        s_diag_end_us = 0;  /* esp_timer_get_time() when diag ends */

static char s_ssid[32]     = {0};
static char s_password[32] = WIFI_AP_DEFAULT_PASS;

/* =========================================================================
 * Wi-Fi password: embedded default ("krishecarbon") stored in NVS.
 * ======================================================================= */

static void ensure_wifi_password(void)
{
    /* Always set to embedded default password matching companion app & README */
    snprintf(s_password, sizeof(s_password), "%s", WIFI_AP_DEFAULT_PASS);

    /* Also persist to NVS so NVS reads are consistent */
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_str(h, NVS_KEY_WIFI_PASS, s_password);
        nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "Wi-Fi SoftAP password: %s", s_password);
}

/* =========================================================================
 * HTTP handler
 * ======================================================================= */

static esp_err_t api_status_handler(httpd_req_t *req)
{
    telemetry_sample_t snap;
    data_model_get_snapshot(&snap);

    char buf[512];
    /* Temperature: null if invalid.                                         */
    char top_s[16], mid_s[16], bot_s[16];
    if (snap.top.status == SENSOR_OK) {
        snprintf(top_s, sizeof(top_s), "%.2f", (float)snap.top.raw_qdeg / 4.0f);
    } else {
        snprintf(top_s, sizeof(top_s), "null");
    }
    if (snap.mid.status == SENSOR_OK) {
        snprintf(mid_s, sizeof(mid_s), "%.2f", (float)snap.mid.raw_qdeg / 4.0f);
    } else {
        snprintf(mid_s, sizeof(mid_s), "null");
    }
    if (snap.bot.status == SENSOR_OK) {
        snprintf(bot_s, sizeof(bot_s), "%.2f", (float)snap.bot.raw_qdeg / 4.0f);
    } else {
        snprintf(bot_s, sizeof(bot_s), "null");
    }

    int len = snprintf(buf, sizeof(buf),
        "{\"proto\":%d,\"did\":\"%s\",\"fw\":\"%s\","
        "\"st\":\"%s\","
        "\"top\":%s,\"top_s\":\"%s\","
        "\"mid\":%s,\"mid_s\":\"%s\","
        "\"bot\":%s,\"bot_s\":\"%s\","
        "\"up\":%"PRIu32","
        "\"utc\":%"PRId64","
        "\"dg\":%d,"
        "\"die\":%.1f}",
        PROTO_VERSION,
        snap.device_id, FIRMWARE_VERSION,
        kiln_state_str(snap.state),
        top_s, sensor_status_str(snap.top.status),
        mid_s, sensor_status_str(snap.mid.status),
        bot_s, sensor_status_str(snap.bot.status),
        snap.uptime_s,
        snap.utc_epoch_ms,
        (int)snap.session_degraded,
        snap.die_temp_c);

    if (len < 0 || len >= (int)sizeof(buf)) {
        httpd_resp_send_500(req);
        return ESP_FAIL;
    }

    httpd_resp_set_type(req, "application/json");
    httpd_resp_set_hdr(req, "Access-Control-Allow-Origin", "*");
    httpd_resp_set_hdr(req, "Access-Control-Allow-Methods", "GET, OPTIONS");
    httpd_resp_set_hdr(req, "Access-Control-Allow-Headers", "Content-Type");
    httpd_resp_sendstr(req, buf);
    return ESP_OK;
}

static esp_err_t root_html_handler(httpd_req_t *req)
{
    httpd_resp_set_type(req, "text/html");
    httpd_resp_set_hdr(req, "Access-Control-Allow-Origin", "*");
    static const char root_html[] =
        "<!DOCTYPE html><html><head><meta charset='UTF-8'>"
        "<meta name='viewport' content='width=device-width,initial-scale=1.0'>"
        "<title>KriSHE Carbon</title>"
        "<style>"
        "body{background:#0a0e14;color:#f0f4f8;font-family:sans-serif;margin:0;padding:24px;text-align:center;}"
        ".card{background:#121820;border:1px solid #232d3d;border-radius:18px;padding:24px;max-width:540px;margin:20px auto;box-shadow:0 8px 24px rgba(0,0,0,0.5);}"
        ".val{font-size:2.2rem;font-weight:bold;margin:8px 0;font-family:monospace;}"
        ".row{display:flex;justify-content:space-around;margin:20px 0;}"
        ".pill{background:#182230;padding:6px 14px;border-radius:9999px;font-size:0.85rem;font-weight:bold;letter-spacing:0.05em;}"
        "a{color:#76b82a;text-decoration:none;font-weight:bold;}"
        "</style></head><body>"
        "<div class='card'>"
        "<h2 style='margin:0 0 12px 0;'>KriSHE Carbon dMRV</h2>"
        "<div id='st' class='pill' style='display:inline-block;color:#00e676;border:1px solid rgba(0,230,118,0.3);'>CONNECTING</div>"
        "<div class='row'>"
        "<div><div style='color:#64748b;font-size:0.8rem;text-transform:uppercase;'>Top Zone</div><div id='top' class='val' style='color:#ff7043;'>--.-</div></div>"
        "<div><div style='color:#64748b;font-size:0.8rem;text-transform:uppercase;'>Mid Core</div><div id='mid' class='val' style='color:#00e5ff;'>--.-</div></div>"
        "<div><div style='color:#64748b;font-size:0.8rem;text-transform:uppercase;'>Bot Bed</div><div id='bot' class='val' style='color:#e040fb;'>--.-</div></div>"
        "</div>"
        "<div style='font-size:0.85rem;color:#94a3b8;margin-top:10px;'>REST API: <a href='/api/status'>/api/status</a></div>"
        "</div>"
        "<script>"
        "setInterval(async()=>{"
        "try{"
        "const r=await fetch('/api/status');"
        "if(!r.ok)return;"
        "const d=await r.json();"
        "document.getElementById('top').innerText=d.top!==null?d.top.toFixed(1)+' °C':'--';"
        "document.getElementById('mid').innerText=d.mid!==null?d.mid.toFixed(1)+' °C':'--';"
        "document.getElementById('bot').innerText=d.bot!==null?d.bot.toFixed(1)+' °C':'--';"
        "document.getElementById('st').innerText=d.st;"
        "}catch(e){}"
        "},1000);"
        "</script></body></html>";
    httpd_resp_sendstr(req, root_html);
    return ESP_OK;
}

/* =========================================================================
 * Server lifecycle
 * ======================================================================= */

void start_web_server(void)
{
    if (s_server) return;

    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.stack_size = 6144;

    if (httpd_start(&s_server, &cfg) != ESP_OK) {
        ESP_LOGE(TAG, "Failed to start HTTP server");
        return;
    }

    httpd_uri_t api_uri = {
        .uri      = "/api/status",
        .method   = HTTP_GET,
        .handler  = api_status_handler,
    };
    httpd_register_uri_handler(s_server, &api_uri);

    httpd_uri_t root_uri = {
        .uri      = "/",
        .method   = HTTP_GET,
        .handler  = root_html_handler,
    };
    httpd_register_uri_handler(s_server, &root_uri);

    ESP_LOGI(TAG, "HTTP server started on 192.168.4.1 (endpoints: / and /api/status)");
}

static void stop_web_server(void)
{
    if (!s_server) return;
    httpd_stop(s_server);
    s_server = NULL;
}

/* =========================================================================
 * Wi-Fi SoftAP
 * ======================================================================= */

void wifi_init_softap(void)
{
    /* Build SSID from MAC.                                                  */
    uint8_t mac[6];
    esp_read_mac(mac, ESP_MAC_WIFI_SOFTAP);
    int r = snprintf(s_ssid, sizeof(s_ssid), "%s%02X%02X%02X",
                     WIFI_SSID_PREFIX, mac[3], mac[4], mac[5]);
    if (r < 0 || r >= (int)sizeof(s_ssid)) s_ssid[31] = '\0';

    ensure_wifi_password();

    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_create_default_wifi_ap();

    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&cfg));

    wifi_config_t wifi_cfg = {0};
    int ssid_len = snprintf((char *)wifi_cfg.ap.ssid, sizeof(wifi_cfg.ap.ssid),
                            "%s", s_ssid);
    if (ssid_len < 0) ssid_len = 0;
    wifi_cfg.ap.ssid_len = (uint8_t)ssid_len;

    int pass_len = snprintf((char *)wifi_cfg.ap.password, sizeof(wifi_cfg.ap.password),
                            "%s", s_password);
    if (pass_len < 0) pass_len = 0;

    wifi_cfg.ap.channel  = WIFI_AP_CHANNEL;
    wifi_cfg.ap.max_connection = WIFI_AP_MAX_CONN;
    wifi_cfg.ap.authmode = WIFI_AUTH_WPA2_PSK;

    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_AP));
    ESP_ERROR_CHECK(esp_wifi_set_config(WIFI_IF_AP, &wifi_cfg));
    ESP_ERROR_CHECK(esp_wifi_start());
    ESP_ERROR_CHECK(esp_wifi_set_max_tx_power(WIFI_AP_TX_POWER_DBM_X4));

    s_wifi_active = true;
    ESP_LOGI(TAG, "SoftAP started: SSID='%s' channel=%d (password in NVS)",
             s_ssid, WIFI_AP_CHANNEL);
}

void wifi_stop_softap(void)
{
    /* Do not stop if diagnostic mode is active.                            */
    if (s_diag_mode && esp_timer_get_time() < s_diag_end_us) {
        ESP_LOGI(TAG, "Wi-Fi kept on for diagnostic mode");
        return;
    }
    if (!s_wifi_active) return;
    stop_web_server();
    esp_wifi_stop();
    s_wifi_active = false;
    s_diag_mode   = false;
    ESP_LOGI(TAG, "Wi-Fi stopped");
}

void wifi_resume_softap(void)
{
    if (s_wifi_active) return;
    esp_wifi_start();
    s_wifi_active = true;
    start_web_server();
    ESP_LOGI(TAG, "Wi-Fi resumed");
}

void wifi_enable_diagnostic_mode(int duration_s)
{
    s_diag_mode   = true;
    s_diag_end_us = esp_timer_get_time() + (int64_t)duration_s * 1000000LL;
    if (!s_wifi_active) {
        wifi_resume_softap();
    }
    ESP_LOGI(TAG, "Wi-Fi diagnostic mode: %d seconds", duration_s);
}

bool wifi_is_active(void)
{
    return s_wifi_active;
}
