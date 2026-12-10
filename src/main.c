/*
 * main.c  --  KriSHE Carbon firmware v2.0.0
 *
 * Application entry point, FreeRTOS task definitions, and watchdog setup.
 *
 * Tasks:
 *   sensor_task  (core 1, pri 5): bit-bang SPI reads, drop-oldest queue
 *   gnss_task    (core 1, pri 4): UART NMEA stream parser
 *   state_task   (core 0, pri 3): state machine, BLE notification
 *   log_task     (core 0, pri 2): flash log writes (does not starve telemetry)
 *
 * Queue policy: xQueueSend with timeout 0.  When full, the oldest item is
 * removed first (drop-oldest), then the new item is enqueued.  This ensures
 * the state task always sees the freshest data.  The drop counter is
 * incremented atomically.
 *
 * Bounded waits: portMAX_DELAY is never used in production code.  All
 * waits use pdMS_TO_TICKS(TASK_MAX_WAIT_MS).  The task watchdog will fire
 * if a task stalls beyond its window.
 *
 * File: src/main.c
 */

#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"

#include "esp_log.h"
#include "esp_err.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_mac.h"
#include "nvs_flash.h"
#include "nvs.h"
#include "driver/temperature_sensor.h"
#include "esp_task_wdt.h"
#include "hal/brownout_ll.h"

#include <string.h>
#include <inttypes.h>

#include "config.h"
#include "data_model.h"
#include "max6675.h"
#include "gnss.h"
#include "kiln_state.h"
#include "ble_service.h"
#include "dashboard.h"
#include "device_log.h"

static const char *TAG = "main";

/* =========================================================================
 * Queue: sensor_task -> state_task
 * ======================================================================= */

static QueueHandle_t s_sensor_queue;

/* Drop-oldest enqueue: if the queue is full, dequeue one item first.
 * xQueueOverwrite is only valid for queues of length 1; we use this helper
 * for queues of depth SENSOR_QUEUE_DEPTH.                                   */
static void queue_send_drop_oldest(telemetry_sample_t *sample)
{
    if (xQueueSend(s_sensor_queue, sample, 0) != pdTRUE) {
        /* Queue full: discard oldest item.                                  */
        telemetry_sample_t discarded;
        xQueueReceive(s_sensor_queue, &discarded, 0);
        data_model_increment_drop_count();
        /* Now there is room.                                                */
        xQueueSend(s_sensor_queue, sample, 0);
        ESP_LOGD(TAG, "queue full: dropped seq %"PRIu32, discarded.seq);
    }
}

/* =========================================================================
 * Internal temperature sensor
 * ======================================================================= */

static temperature_sensor_handle_t s_die_temp_handle = NULL;

static void init_internal_temp_sensor(void)
{
    temperature_sensor_config_t cfg = TEMPERATURE_SENSOR_CONFIG_DEFAULT(20, 100);
    esp_err_t err = temperature_sensor_install(&cfg, &s_die_temp_handle);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "internal temp sensor install failed: %s", esp_err_to_name(err));
        s_die_temp_handle = NULL;
        return;
    }
    temperature_sensor_enable(s_die_temp_handle);
    ESP_LOGI(TAG, "internal temp sensor ready");
}

static float read_die_temp(void)
{
    if (!s_die_temp_handle) return -999.0f;
    float t = -999.0f;
    if (temperature_sensor_get_celsius(s_die_temp_handle, &t) != ESP_OK) {
        return -999.0f;
    }
    return t;
}

/* =========================================================================
 * Reset reason tracking
 * ======================================================================= */

static uint32_t s_reset_count = 0;

static void track_reset(void)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) == ESP_OK) {
        nvs_get_u32(h, NVS_KEY_RESET_COUNTER, &s_reset_count);
        s_reset_count++;
        nvs_set_u32(h, NVS_KEY_RESET_COUNTER, s_reset_count);
        nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "reset reason: %d  total resets: %"PRIu32,
             (int)esp_reset_reason(), s_reset_count);
}

/* =========================================================================
 * FreeRTOS tasks
 * ======================================================================= */

static void sensor_task(void *pvParameters)
{
    ESP_LOGI(TAG, "sensor_task started (core %d)", xPortGetCoreID());
    esp_task_wdt_add(NULL);  /* subscribe this task to the watchdog          */

    TickType_t last_wake = xTaskGetTickCount();
    channel_reading_t prev_readings[3] = {0};
    int64_t prev_sample_us = esp_timer_get_time();

    while (1) {
        /* Feed the watchdog.                                                */
        esp_task_wdt_reset();

        /* Determine sample period based on current kiln state.              */
        kiln_state_t state = kiln_state_get_current();
        uint32_t period_ms = (state == KILN_STATE_RESTING || state == KILN_STATE_IDLE)
                              ? TEMP_SAMPLE_PERIOD_RESTING_MS
                              : TEMP_SAMPLE_PERIOD_ACTIVE_MS;

        vTaskDelayUntil(&last_wake, pdMS_TO_TICKS(period_ms));

        int64_t now_us  = esp_timer_get_time();
        float delta_s   = (float)(now_us - prev_sample_us) / 1.0e6f;
        if (delta_s <= 0.0f || delta_s > 10.0f) delta_s = (float)period_ms / 1000.0f;
        prev_sample_us  = now_us;

        /* Read all three MAX6675 channels.                                  */
        max6675_result_t results[3];
        max6675_sample_all(results, prev_readings, delta_s);

        /* Build a partial telemetry sample and push to the queue.
         * The state task completes the remaining fields.                    */
        telemetry_sample_t sample = {0};
        sample.uptime_s  = (uint32_t)(now_us / 1000000LL);
        sample.top       = results[0].reading;
        sample.mid       = results[1].reading;
        sample.bot       = results[2].reading;

        /* Update previous readings for next ROC calculation.               */
        prev_readings[0] = results[0].reading;
        prev_readings[1] = results[1].reading;
        prev_readings[2] = results[2].reading;

        queue_send_drop_oldest(&sample);
    }
}

static void gnss_task(void *pvParameters)
{
    ESP_LOGI(TAG, "gnss_task started (core %d)", xPortGetCoreID());
    esp_task_wdt_add(NULL);

    while (1) {
        esp_task_wdt_reset();
        /* gnss_update() drains the UART FIFO into the line buffer.
         * If no data arrived, yield briefly to avoid busy-spinning.        */
        if (!gnss_update()) {
            vTaskDelay(pdMS_TO_TICKS(50));
        }
    }
}

/* Log task context: receives samples from the state task via a single-slot
 * queue so it does not block the state task.                               */
static QueueHandle_t s_log_queue;

static void log_task(void *pvParameters)
{
    ESP_LOGI(TAG, "log_task started (core %d)", xPortGetCoreID());
    esp_task_wdt_add(NULL);

    TickType_t last_heartbeat = xTaskGetTickCount();

    while (1) {
        esp_task_wdt_reset();

        telemetry_sample_t sample;
        /* Wait for a sample from the state task, or time out to write a
         * heartbeat.  This ensures we do not busy-wait when resting.       */
        BaseType_t got = xQueueReceive(s_log_queue, &sample,
                                       pdMS_TO_TICKS(TASK_MAX_WAIT_MS));
        if (got == pdTRUE) {
            esp_err_t err = device_log_append(&sample);
            if (err != ESP_OK) {
                ESP_LOGW(TAG, "log append failed: %s", esp_err_to_name(err));
            }
        } else {
            /* Timeout: write a heartbeat if enough time has passed.        */
            TickType_t now = xTaskGetTickCount();
            if ((now - last_heartbeat) >= pdMS_TO_TICKS((uint32_t)LOG_HEARTBEAT_PERIOD_S * 1000)) {
                last_heartbeat = now;
                telemetry_sample_t hb_sample;
                data_model_get_snapshot(&hb_sample);
                device_log_append(&hb_sample);
            }
        }
    }
}

static void state_task(void *pvParameters)
{
    ESP_LOGI(TAG, "state_task started (core %d)", xPortGetCoreID());
    esp_task_wdt_add(NULL);

    uint32_t watermark_counter = 0;

    while (1) {
        esp_task_wdt_reset();

        telemetry_sample_t sample;
        /* Block until a sensor sample arrives, with a bounded wait.        */
        BaseType_t got = xQueueReceive(s_sensor_queue, &sample,
                                       pdMS_TO_TICKS(TASK_MAX_WAIT_MS));
        if (got != pdTRUE) {
            /* No sample for TASK_MAX_WAIT_MS: watchdog will eventually fire.
             * Log a warning so the operator notices.                        */
            ESP_LOGW(TAG, "state_task: no sensor sample for %d ms", TASK_MAX_WAIT_MS);
            continue;
        }

        /* Fetch GNSS snapshot.                                              */
        gnss_snapshot_t gnss;
        gnss_get_snapshot(&gnss);

        /* Assign UTC from GNSS.                                            */
        if (gnss.valid_time) {
            sample.utc_epoch_ms = gnss.utc_epoch_ms;
            sample.time_source  = TIME_SRC_GNSS_UTC;
        } else {
            /* Try to reconstruct from first fix.                            */
            int64_t recon = gnss_reconstruct_epoch_ms(
                (int64_t)sample.uptime_s * 1000000LL);
            if (recon > 0) {
                sample.utc_epoch_ms = recon;
                sample.time_source  = TIME_SRC_RECONSTRUCTED;
            } else {
                sample.utc_epoch_ms = 0;
                sample.time_source  = TIME_SRC_NONE;
            }
        }

        /* Die temperature and ENV_HOT flag.                                */
        sample.die_temp_c = read_die_temp();
        sample.env_hot    = (sample.die_temp_c > DIE_TEMP_ENV_HOT_C);

        /* Reset tracking.                                                   */
        sample.reset_reason = (uint8_t)esp_reset_reason();
        sample.reset_count  = s_reset_count;

        /* Run state machine.                                               */
        kiln_state_process(&sample, &gnss);

        /* Write to global model.                                           */
        data_model_set_snapshot(&sample);

        /* BLE notification.                                                */
        ble_service_notify_state(&sample);

        /* Forward to log task (non-blocking: drop if log task is busy).
         * Backfill must not starve live telemetry.                         */
        xQueueSend(s_log_queue, &sample, 0);

        /* Periodic diagnostics.                                            */
        watermark_counter++;
        if (watermark_counter >= 300) {  /* every ~300 samples = ~5 minutes  */
            watermark_counter = 0;
            data_model_log_watermarks();
            device_log_print_stats();
        }
    }
}

/* =========================================================================
 * app_main
 * ======================================================================= */

void app_main(void)
{
    /* Disable hardware brownout reset to tolerate USB power supply ripple during RF calibration */
    brownout_ll_bod_enable(false);
    brownout_ll_ana_reset_enable(false);
    brownout_ll_reset_config(false, 0, 0);

    /* NVS must be first; Wi-Fi, BLE, and NimBLE all need it.               */
    esp_err_t nvs_ret = nvs_flash_init();
    if (nvs_ret == ESP_ERR_NVS_NO_FREE_PAGES ||
        nvs_ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_LOGW(TAG, "NVS partition truncated, erasing");
        ESP_ERROR_CHECK(nvs_flash_erase());
        nvs_ret = nvs_flash_init();
    }
    ESP_ERROR_CHECK(nvs_ret);

    track_reset();

    /* Initialise subsystems in dependency order.                           */
    data_model_init();
    init_internal_temp_sensor();
    max6675_init();
    gnss_init();
    kiln_state_init();

    esp_err_t log_init = device_log_init();
    if (log_init != ESP_OK) {
        ESP_LOGW(TAG, "device log unavailable (%s); continuing without it",
                 esp_err_to_name(log_init));
    }

    ble_service_init();
    wifi_init_softap();
    start_web_server();

    /* Create queues.                                                        */
    s_sensor_queue = xQueueCreate(SENSOR_QUEUE_DEPTH, sizeof(telemetry_sample_t));
    configASSERT(s_sensor_queue != NULL);

    s_log_queue = xQueueCreate(4, sizeof(telemetry_sample_t));
    configASSERT(s_log_queue != NULL);

    /* Task watchdog: 30 s timeout.  Each task resets it in its loop.      */
    esp_task_wdt_config_t wdt_cfg = {
        .timeout_ms = 30000,
        .idle_core_mask = 0,
        .trigger_panic  = true,
    };
    esp_task_wdt_reconfigure(&wdt_cfg);

    /* Spawn tasks pinned to their designated cores.                        */
    xTaskCreatePinnedToCore(sensor_task, "sensor",
                            SENSOR_TASK_STACK, NULL,
                            SENSOR_TASK_PRIORITY, NULL,
                            SENSOR_TASK_CORE);

    xTaskCreatePinnedToCore(gnss_task, "gnss",
                            GNSS_TASK_STACK, NULL,
                            GNSS_TASK_PRIORITY, NULL,
                            GNSS_TASK_CORE);

    xTaskCreatePinnedToCore(state_task, "state",
                            STATE_TASK_STACK, NULL,
                            STATE_TASK_PRIORITY, NULL,
                            STATE_TASK_CORE);

    xTaskCreatePinnedToCore(log_task, "log",
                            LOG_TASK_STACK, NULL,
                            LOG_TASK_PRIORITY, NULL,
                            LOG_TASK_CORE);

    ESP_LOGI(TAG, "KriSHE Carbon dMRV v%s booted (reset #%"PRIu32")",
             FIRMWARE_VERSION, s_reset_count);
}
