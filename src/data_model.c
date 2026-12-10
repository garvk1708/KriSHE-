/*
 * data_model.c  --  KriSHE Carbon firmware v2.0.0
 *
 * Thread-safe global telemetry state.  All data flows through a single
 * FreeRTOS mutex.  Callers never touch the static storage directly.
 *
 * File: src/data_model.c
 */

#include "data_model.h"

#include <string.h>
#include <stdatomic.h>

#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "config.h"

static const char *TAG = "data_model";

/* =========================================================================
 * Internal state
 * ======================================================================= */

static SemaphoreHandle_t  s_mutex;
static telemetry_sample_t s_snapshot;

/* Atomic counters so sensor_task can write them without the mutex.          */
static atomic_uint s_drop_count;
static atomic_uint s_filt_event_count;

/* =========================================================================
 * Public API
 * ======================================================================= */

void data_model_init(void)
{
    s_mutex = xSemaphoreCreateMutex();
    configASSERT(s_mutex != NULL);

    memset(&s_snapshot, 0, sizeof(s_snapshot));
    atomic_store(&s_drop_count, 0u);
    atomic_store(&s_filt_event_count, 0u);

    /* Pre-fill with clearly-invalid sentinel values so any read before the
     * first real sample is obviously wrong rather than silently zero.       */
    s_snapshot.top.raw_qdeg  = TEMP_INVALID_QDEG;
    s_snapshot.top.filt_qdeg = TEMP_INVALID_QDEG;
    s_snapshot.mid.raw_qdeg  = TEMP_INVALID_QDEG;
    s_snapshot.mid.filt_qdeg = TEMP_INVALID_QDEG;
    s_snapshot.bot.raw_qdeg  = TEMP_INVALID_QDEG;
    s_snapshot.bot.filt_qdeg = TEMP_INVALID_QDEG;

    ESP_LOGI(TAG, "data model initialised");
}

void data_model_set_snapshot(const telemetry_sample_t *sample)
{
    /* Bounded wait: if the mutex is held for longer than TASK_MAX_WAIT_MS
     * something has gone very wrong; the task watchdog will catch it.       */
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) != pdTRUE) {
        ESP_LOGE(TAG, "set_snapshot: mutex timeout -- data not updated");
        return;
    }
    memcpy(&s_snapshot, sample, sizeof(telemetry_sample_t));
    /* Merge atomic counters into the snapshot so readers see consistent data.*/
    s_snapshot.drop_count       = atomic_load(&s_drop_count);
    s_snapshot.filt_event_count = atomic_load(&s_filt_event_count);
    xSemaphoreGive(s_mutex);
}

void data_model_get_snapshot(telemetry_sample_t *out)
{
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) != pdTRUE) {
        ESP_LOGE(TAG, "get_snapshot: mutex timeout -- returning stale data");
        /* Return whatever was last written; stale but not corrupted.         */
    } else {
        memcpy(out, &s_snapshot, sizeof(telemetry_sample_t));
        xSemaphoreGive(s_mutex);
    }
}

void data_model_increment_drop_count(void)
{
    atomic_fetch_add(&s_drop_count, 1u);
}

uint32_t data_model_get_drop_count(void)
{
    return (uint32_t)atomic_load(&s_drop_count);
}

void data_model_increment_filt_event_count(void)
{
    atomic_fetch_add(&s_filt_event_count, 1u);
}

void data_model_log_watermarks(void)
{
    /* Log free heap and per-task stack high-water marks.                    */
    ESP_LOGI(TAG, "free heap: %lu bytes", (unsigned long)esp_get_free_heap_size());
    ESP_LOGI(TAG, "min free heap: %lu bytes", (unsigned long)esp_get_minimum_free_heap_size());

#if (configUSE_TRACE_FACILITY == 1)
    /* Task list walks the scheduler internals -- only safe when called from
     * a normal task context, never from an ISR.                             */
    TaskStatus_t tasks[16];
    UBaseType_t n = uxTaskGetSystemState(tasks, 16, NULL);
    for (UBaseType_t i = 0; i < n; i++) {
        ESP_LOGI(TAG, "task %-20s  stack HWM %5u words",
                 tasks[i].pcTaskName,
                 (unsigned)tasks[i].usStackHighWaterMark);
    }
#endif
}
