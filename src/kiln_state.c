/*
 * kiln_state.c  --  KriSHE Carbon firmware v2.0.0
 *
 * dMRV kiln state machine, implemented as a transition table.
 *
 * WAKE criterion: RESTING wakes to PREHEATING if ANY single valid probe
 * is above THRESH_PREHEAT_C.  Rationale: at the start of a burn, only one
 * zone may be hot initially; waiting for a majority would delay capture of
 * the preheat event.  This choice is documented here and in the README.
 *
 * ACTIVE entry criterion: majority (>= MIN_VALID_PROBES_FOR_ACTIVE = 2)
 * of valid probes above THRESH_ACTIVE_C.  Below that threshold, a session
 * is started but flagged DEGRADED with reason "LOW_PROBE_COUNT".
 *
 * File: src/kiln_state.c
 */

#include "kiln_state.h"
#include "config.h"
#include "data_model.h"

#include <string.h>
#include <stdio.h>
#include <inttypes.h>

#include "esp_log.h"
#include "esp_mac.h"
#include "esp_timer.h"
#include "nvs_flash.h"
#include "nvs.h"

static const char *TAG = "kiln_state";

/* =========================================================================
 * Session-level persistent state
 * ======================================================================= */

typedef struct {
    kiln_state_t state;

    /* Counters driving state transitions.                                   */
    uint32_t no_heat_counter;     /* consecutive samples below PREHEAT       */
    uint32_t preheat_dropout_cnt; /* consecutive samples below PREHEAT in PREHEAT state */
    uint32_t cooldown_counter;    /* consecutive samples below COOLDOWN in COOLDOWN     */
    uint32_t complete_hold_s;     /* seconds since entering COMPLETE          */
    bool     complete_acked;      /* BLE ACK received                         */

    /* Batch identity.                                                       */
    char     device_id[13];       /* last 6 MAC hex chars + NUL              */
    char     batch_id[32];
    uint32_t session_counter;     /* persisted in NVS                        */

    /* Session UTC start (milliseconds epoch).  0 until first valid GNSS.   */
    int64_t  session_start_ms;
    bool     session_start_locked; /* location and time locked on ACTIVE entry*/

    /* Location locked at ACTIVE entry.                                      */
    gnss_location_t locked_location;

    /* Verification metrics.                                                 */
    float    peak_temp_c;
    uint32_t samples_above_300;
    uint32_t samples_above_500;
    uint32_t samples_above_600;
    uint32_t current_run_above_500;
    uint32_t longest_run_above_500;
    int32_t  degree_minutes_above_300; /* integer: incremented by 1/60 per sample above 300 */
    uint32_t verify_run_counter;       /* consecutive samples meeting verification rule */
    bool     verified_pyrolysis;

    /* DEGRADED flag.                                                        */
    bool     degraded;
    char     degraded_reason[32];

    /* Sample sequence counter (boot-level, not session-level).              */
    uint32_t seq;
} session_state_t;

static session_state_t s_session;

/* =========================================================================
 * Helper: count valid probes and max temperature
 * ======================================================================= */

static int count_valid_probes(const telemetry_sample_t *s)
{
    int n = 0;
    if (s->top.status == SENSOR_OK) n++;
    if (s->mid.status == SENSOR_OK) n++;
    if (s->bot.status == SENSOR_OK) n++;
    return n;
}

/* Maximum temperature across valid probes in Celsius.  Returns -999 if no
 * valid probe exists.                                                        */
static float max_valid_temp_c(const telemetry_sample_t *s)
{
    float max = -999.0f;
    if (s->top.status == SENSOR_OK) {
        float c = (float)s->top.raw_qdeg / 4.0f;
        if (c > max) max = c;
    }
    if (s->mid.status == SENSOR_OK) {
        float c = (float)s->mid.raw_qdeg / 4.0f;
        if (c > max) max = c;
    }
    if (s->bot.status == SENSOR_OK) {
        float c = (float)s->bot.raw_qdeg / 4.0f;
        if (c > max) max = c;
    }
    return max;
}

/* Count probes above a threshold.                                           */
static int probes_above(const telemetry_sample_t *s, float thresh_c)
{
    int n = 0;
    if (s->top.status == SENSOR_OK && (float)s->top.raw_qdeg / 4.0f >= thresh_c) n++;
    if (s->mid.status == SENSOR_OK && (float)s->mid.raw_qdeg / 4.0f >= thresh_c) n++;
    if (s->bot.status == SENSOR_OK && (float)s->bot.raw_qdeg / 4.0f >= thresh_c) n++;
    return n;
}

/* =========================================================================
 * Device ID from MAC
 * ======================================================================= */

static void build_device_id(char out[13])
{
    uint8_t mac[6];
    esp_read_mac(mac, ESP_MAC_WIFI_STA);
    /* Use Wi-Fi station MAC as the canonical hardware identity.             */
    int ret = snprintf(out, 13, "%02X%02X%02X%02X%02X%02X",
                       mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
    if (ret < 0 || ret >= 13) {
        /* Truncation guard: should never happen with a 12+1 byte buffer.   */
        out[12] = '\0';
    }
}

/* BLE name: prefix + last 6 MAC hex chars (device_id[6..11]).              */
void kiln_state_get_ble_name(char out[16])
{
    int ret = snprintf(out, 16, "%s%s", DEVICE_NAME_PREFIX, s_session.device_id + 6);
    if (ret < 0 || ret >= 16) out[15] = '\0';
}

/* =========================================================================
 * Batch ID construction (section 5, req 6)
 *
 * Format: <DeviceID>-<UTCStartHex8>-<SessionCounterHex4>
 * Example: AABBCCDDEEFF-5F3A1B0C-0042
 * This eliminates the 16-bit collision risk of the old random ID.
 * ======================================================================= */

static void build_batch_id(char out[32], int64_t utc_ms, uint32_t counter)
{
    uint32_t utc_sec = (uint32_t)(utc_ms / 1000LL);
    int ret = snprintf(out, 32, "%s-%08" PRIX32 "-%04" PRIX32,
                       s_session.device_id, utc_sec, counter & 0xFFFFu);
    if (ret < 0 || ret >= 32) out[31] = '\0';
}

/* =========================================================================
 * NVS persistence
 * ======================================================================= */

static uint32_t nvs_load_session_counter(void)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READONLY, &h) != ESP_OK) return 0;
    uint32_t val = 0;
    nvs_get_u32(h, NVS_KEY_SESSION_COUNTER, &val);
    nvs_close(h);
    return val;
}

static void nvs_save_session_counter(uint32_t val)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u32(h, NVS_KEY_SESSION_COUNTER, val);
    nvs_commit(h);
    nvs_close(h);
}

void kiln_state_save_checkpoint(void)
{
    /* Minimal checkpoint: session counter.  Full session summary is written
     * at COMPLETE (see begin_complete()).                                    */
    nvs_save_session_counter(s_session.session_counter);
}

/* =========================================================================
 * State actions
 * ======================================================================= */

static void begin_active(const gnss_snapshot_t *gnss)
{
    s_session.session_counter++;
    nvs_save_session_counter(s_session.session_counter);

    int64_t utc_ms = gnss->valid_time ? gnss->utc_epoch_ms : 0;
    build_batch_id(s_session.batch_id, utc_ms, s_session.session_counter);

    s_session.session_start_ms     = utc_ms;
    s_session.session_start_locked = true;

    /* Lock location (never zeros if valid fix exists).                      */
    if (gnss->location.valid) {
        s_session.locked_location = gnss->location;
    } else {
        memset(&s_session.locked_location, 0, sizeof(gnss_location_t));
    }

    /* Reset metrics.                                                        */
    s_session.peak_temp_c              = 0.0f;
    s_session.samples_above_300        = 0;
    s_session.samples_above_500        = 0;
    s_session.samples_above_600        = 0;
    s_session.current_run_above_500    = 0;
    s_session.longest_run_above_500    = 0;
    s_session.degree_minutes_above_300 = 0;
    s_session.verify_run_counter       = 0;
    s_session.verified_pyrolysis       = false;
    s_session.cooldown_counter         = 0;

    s_session.state = KILN_STATE_ACTIVE;
    ESP_LOGI(TAG, "ACTIVE: batch=%s", s_session.batch_id);
}

static void update_metrics(const telemetry_sample_t *s)
{
    float max_c = max_valid_temp_c(s);
    if (max_c > s_session.peak_temp_c) s_session.peak_temp_c = max_c;

    if (max_c >= TRACK_THRESH_300_C) {
        s_session.samples_above_300++;
        /* degree-minutes: add 1/60 of a degree-minute per 1-Hz sample.
         * Using integer arithmetic scaled by 60 avoids float accumulation.
         * We store units of 1/60 degree-minute and divide on display.
         * Actually simpler: add floor(max_c / 60) per minute = 1 per sample/60.
         * Per requirement: "degree-minutes above 300 C".
         * = sum over samples of (T - 300) * (1 s / 60 s/min).
         * We accumulate in units of 0.01 degree-minutes for resolution.    */
        int32_t dm_increment = (int32_t)((max_c - 300.0f) / 60.0f * 100.0f);
        s_session.degree_minutes_above_300 += dm_increment;
    }
    if (max_c >= TRACK_THRESH_500_C) {
        s_session.samples_above_500++;
        s_session.current_run_above_500++;
        if (s_session.current_run_above_500 > s_session.longest_run_above_500) {
            s_session.longest_run_above_500 = s_session.current_run_above_500;
        }
    } else {
        s_session.current_run_above_500 = 0;
    }
    if (max_c >= TRACK_THRESH_600_C) {
        s_session.samples_above_600++;
    }

    /* Provisional verification rule (KriSHE process lead must confirm):
     * Middle probe, or Top and Middle together, >= VERIFY_TEMP_THRESHOLD_C
     * continuously for VERIFY_DURATION_SAMPLES.                             */
    bool mid_ok  = (s->mid.status == SENSOR_OK &&
                    (float)s->mid.raw_qdeg / 4.0f >= VERIFY_TEMP_THRESHOLD_C);
    bool top_ok  = (s->top.status == SENSOR_OK &&
                    (float)s->top.raw_qdeg / 4.0f >= VERIFY_TEMP_THRESHOLD_C);
    bool meeting = mid_ok || (top_ok && mid_ok);

    if (meeting) {
        s_session.verify_run_counter++;
        if (s_session.verify_run_counter >= VERIFY_DURATION_SAMPLES) {
            s_session.verified_pyrolysis = true;
        }
    } else {
        s_session.verify_run_counter = 0;
    }
}

static void begin_complete(void)
{
    s_session.state              = KILN_STATE_COMPLETE;
    s_session.complete_hold_s    = 0;
    s_session.complete_acked     = false;

    /* Write session summary to NVS for audit trail.                         */
    session_summary_t summary = {0};
    memcpy(summary.batch_id, s_session.batch_id, sizeof(summary.batch_id));
    summary.start_utc_ms            = s_session.session_start_ms;
    summary.total_samples           = s_session.seq;
    summary.peak_temp_c             = s_session.peak_temp_c;
    summary.samples_above_500       = s_session.samples_above_500;
    summary.longest_run_above_500   = s_session.longest_run_above_500;
    summary.degree_minutes_above_300= s_session.degree_minutes_above_300;
    summary.verified_pyrolysis      = s_session.verified_pyrolysis;
    summary.degraded                = s_session.degraded;
    memcpy(summary.degraded_reason, s_session.degraded_reason,
           sizeof(summary.degraded_reason));
    summary.location                = s_session.locked_location;

    /* Write to NVS under key "sess_last".                                   */
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) == ESP_OK) {
        nvs_set_blob(h, "sess_last", &summary, sizeof(summary));
        nvs_commit(h);
        nvs_close(h);
    }

    ESP_LOGI(TAG, "COMPLETE: batch=%s verified=%d peak=%.1f",
             s_session.batch_id, (int)s_session.verified_pyrolysis,
             s_session.peak_temp_c);
}

/* =========================================================================
 * Transition table
 *
 * | State      | Event                        | Guard                  | Action            | Next         |
 * |------------|------------------------------|------------------------|-------------------|--------------|
 * | IDLE       | sample below preheat N times | no_heat >= IDLE_REST   | -                 | RESTING      |
 * | IDLE       | any probe >= preheat         | -                      | -                 | PREHEATING   |
 * | RESTING    | any valid probe >= preheat   | -                      | -                 | PREHEATING   |
 * | PREHEATING | majority probes >= active    | valid_probes >= 2      | begin_active      | ACTIVE       |
 * | PREHEATING | all probes drop N samples    | dropout >= DROPOUT     | -                 | RESTING      |
 * | ACTIVE     | majority probes < cooldown   | -                      | -                 | COOLDOWN     |
 * | ACTIVE     | new sample                   | -                      | update_metrics    | ACTIVE       |
 * | COOLDOWN   | majority probes >= active    | -                      | -                 | ACTIVE       |
 * | COOLDOWN   | consecutive below N samples  | cooldown >= REQUIRED   | begin_complete    | COMPLETE     |
 * | COMPLETE   | hold elapsed AND acked       | hold_s >= MIN and acked| save, reset       | RESTING      |
 * ======================================================================= */

static void apply_transitions(telemetry_sample_t *s, const gnss_snapshot_t *gnss)
{
    int valid_probes  = count_valid_probes(s);
    float max_c       = max_valid_temp_c(s);
    bool any_above_preheat    = (max_c >= THRESH_PREHEAT_C);
    int probes_above_active   = probes_above(s, THRESH_ACTIVE_C);
    int probes_above_cooldown = probes_above(s, THRESH_COOLDOWN_C);

    switch (s_session.state) {

    case KILN_STATE_IDLE:
        if (any_above_preheat) {
            s_session.no_heat_counter = 0;
            s_session.state = KILN_STATE_PREHEATING;
            ESP_LOGI(TAG, "IDLE->PREHEATING");
        } else {
            s_session.no_heat_counter++;
            if (s_session.no_heat_counter >= IDLE_RESTING_SAMPLES) {
                s_session.state = KILN_STATE_RESTING;
                ESP_LOGI(TAG, "IDLE->RESTING");
            }
        }
        break;

    case KILN_STATE_RESTING:
        /* Wake on ANY single valid probe above preheat threshold.           */
        if (any_above_preheat && valid_probes >= 1) {
            s_session.preheat_dropout_cnt = 0;
            s_session.state = KILN_STATE_PREHEATING;
            ESP_LOGI(TAG, "RESTING->PREHEATING (probe=%.1f C)", max_c);
        }
        break;

    case KILN_STATE_PREHEATING:
        if (!any_above_preheat) {
            s_session.preheat_dropout_cnt++;
            if (s_session.preheat_dropout_cnt >= (uint32_t)PREHEAT_DROPOUT_SAMPLES) {
                s_session.state               = KILN_STATE_RESTING;
                s_session.preheat_dropout_cnt = 0;
                ESP_LOGI(TAG, "PREHEATING->RESTING (dropout)");
            }
        } else {
            s_session.preheat_dropout_cnt = 0;
        }

        if (probes_above_active >= MIN_VALID_PROBES_FOR_ACTIVE) {
            /* Enough probes are hot; enter ACTIVE normally.                 */
            s_session.degraded = false;
            memset(s_session.degraded_reason, 0, sizeof(s_session.degraded_reason));
            begin_active(gnss);
        } else if (probes_above_active >= 1 && valid_probes < MIN_VALID_PROBES_FOR_ACTIVE) {
            /* Some probes are hot but too few valid; enter ACTIVE DEGRADED. */
            s_session.degraded = true;
            int ret = snprintf(s_session.degraded_reason,
                               sizeof(s_session.degraded_reason),
                               "LOW_PROBE_COUNT:%d", valid_probes);
            if (ret < 0) s_session.degraded_reason[0] = '\0';
            begin_active(gnss);
            ESP_LOGW(TAG, "PREHEATING->ACTIVE DEGRADED (%s)", s_session.degraded_reason);
        }
        break;

    case KILN_STATE_ACTIVE:
        update_metrics(s);

        /* DEGRADED re-check: update the flag each sample.                  */
        if (valid_probes < MIN_VALID_PROBES_FOR_ACTIVE) {
            if (!s_session.degraded) {
                s_session.degraded = true;
                int ret = snprintf(s_session.degraded_reason,
                                   sizeof(s_session.degraded_reason),
                                   "LOW_PROBE_COUNT:%d", valid_probes);
                if (ret < 0) s_session.degraded_reason[0] = '\0';
                ESP_LOGW(TAG, "ACTIVE: session now DEGRADED (%s)",
                         s_session.degraded_reason);
            }
        }

        if (probes_above_cooldown < MIN_VALID_PROBES_FOR_ACTIVE &&
            max_c < THRESH_COOLDOWN_C) {
            s_session.state = KILN_STATE_COOLDOWN;
            s_session.cooldown_counter = 0;
            ESP_LOGI(TAG, "ACTIVE->COOLDOWN");
        }
        break;

    case KILN_STATE_COOLDOWN:
        if (probes_above_active >= MIN_VALID_PROBES_FOR_ACTIVE) {
            /* Temperatures recovered; return to ACTIVE.                     */
            s_session.state            = KILN_STATE_ACTIVE;
            s_session.cooldown_counter = 0;
            ESP_LOGI(TAG, "COOLDOWN->ACTIVE (recovered)");
        } else if (max_c < THRESH_COOLDOWN_C) {
            s_session.cooldown_counter++;
            if (s_session.cooldown_counter >= (uint32_t)COOLDOWN_SAMPLES_REQUIRED) {
                begin_complete();
            }
        } else {
            s_session.cooldown_counter = 0;
        }
        break;

    case KILN_STATE_COMPLETE:
        s_session.complete_hold_s++;
        if (s_session.complete_hold_s >= (uint32_t)COMPLETE_HOLD_MIN_S &&
            s_session.complete_acked) {
            /* Reset to RESTING, preserve batch metrics in NVS.             */
            s_session.session_start_locked = false;
            s_session.state = KILN_STATE_RESTING;
            ESP_LOGI(TAG, "COMPLETE->RESTING (acked after %"PRIu32"s)",
                     s_session.complete_hold_s);
        }
        break;
    }
}

/* =========================================================================
 * Public API
 * ======================================================================= */

void kiln_state_init(void)
{
    memset(&s_session, 0, sizeof(s_session));
    build_device_id(s_session.device_id);
    s_session.session_counter = nvs_load_session_counter();
    s_session.state = KILN_STATE_IDLE;
    ESP_LOGI(TAG, "state machine init: device_id=%s session_counter=%"PRIu32,
             s_session.device_id, s_session.session_counter);
}

kiln_state_t kiln_state_process(telemetry_sample_t *s, const gnss_snapshot_t *gnss)
{
    s_session.seq++;

    /* Stamp sample with sequence number before applying transitions.        */
    s->seq = s_session.seq;

    apply_transitions(s, gnss);

    /* Copy session state into the sample for downstream serialisation.      */
    s->state = s_session.state;
    memcpy(s->device_id, s_session.device_id, sizeof(s->device_id));
    memcpy(s->batch_id,  s_session.batch_id,  sizeof(s->batch_id));

    /* Location: always use the locked value during a session, zeros before. */
    if (s_session.session_start_locked) {
        s->location = s_session.locked_location;
    }

    s->session_degraded = s_session.degraded;
    if (s_session.degraded) {
        int r = snprintf(s->degraded_reason, sizeof(s->degraded_reason),
                         "%s", s_session.degraded_reason);
        if (r < 0) s->degraded_reason[0] = '\0';
    }

    /* Verification metrics (cumulative for this session).                   */
    s->samples_above_300      = s_session.samples_above_300;
    s->samples_above_500      = s_session.samples_above_500;
    s->samples_above_600      = s_session.samples_above_600;
    s->longest_run_above_500  = s_session.longest_run_above_500;
    s->degree_minutes_above_300= s_session.degree_minutes_above_300;
    s->peak_temp_c            = s_session.peak_temp_c;
    s->verified_pyrolysis     = s_session.verified_pyrolysis;

    return s_session.state;
}

kiln_state_t kiln_state_get_current(void)
{
    return s_session.state;
}

void kiln_state_ack_complete(void)
{
    if (s_session.state == KILN_STATE_COMPLETE) {
        s_session.complete_acked = true;
        ESP_LOGI(TAG, "COMPLETE acked via BLE");
    }
}
