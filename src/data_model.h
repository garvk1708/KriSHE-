/*
 * data_model.h  --  KriSHE Carbon firmware v2.0.0
 *
 * Defines every shared data structure and the thread-safe snapshot API.
 * All tasks read or write the global telemetry state exclusively through
 * the functions declared here; direct field access is forbidden outside
 * data_model.c.
 *
 * File: src/data_model.h
 */

#pragma once

#include <stdint.h>
#include <stdbool.h>
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "config.h"

/* =========================================================================
 * Per-channel sensor status  (section 5, req 1)
 * ======================================================================= */

typedef enum {
    SENSOR_OK        = 0,  /* D15=0, D1=0, not open, not saturated, fresh   */
    SENSOR_OPEN      = 1,  /* D2=1: thermocouple open-circuit                */
    SENSOR_BUS_FAULT = 2,  /* D15=1 or D1=1: line floating or short          */
    SENSOR_SATURATED = 3,  /* raw value >= MAX6675_SATURATED_RAW             */
    SENSOR_STALE     = 4,  /* conversion period not elapsed since last CS rise*/
    SENSOR_NOT_READY = 5,  /* first read after power-on, discarded           */
} sensor_status_t;

static inline const char *sensor_status_str(sensor_status_t s) {
    switch (s) {
        case SENSOR_OK:        return "OK";
        case SENSOR_OPEN:      return "OPEN";
        case SENSOR_BUS_FAULT: return "BUS_FAULT";
        case SENSOR_SATURATED: return "SATURATED";
        case SENSOR_STALE:     return "STALE";
        case SENSOR_NOT_READY: return "NOT_READY";
        default:               return "UNKNOWN";
    }
}

/* =========================================================================
 * Time source  (section 5, req 2)
 * ======================================================================= */

typedef enum {
    TIME_SRC_NONE          = 0,   /* No UTC available                       */
    TIME_SRC_GNSS_UTC      = 1,   /* Direct GNSS time from valid RMC/ZDA    */
    TIME_SRC_RECONSTRUCTED = 2,   /* Back-filled from first GNSS fix        */
} time_source_t;

static inline const char *time_source_str(time_source_t t) {
    switch (t) {
        case TIME_SRC_NONE:          return "NONE";
        case TIME_SRC_GNSS_UTC:      return "GNSS_UTC";
        case TIME_SRC_RECONSTRUCTED: return "RECONSTRUCTED";
        default:                     return "UNKNOWN";
    }
}

/* =========================================================================
 * Kiln state machine states  (section 5, req 5)
 * ======================================================================= */

typedef enum {
    KILN_STATE_IDLE      = 0,
    KILN_STATE_RESTING   = 1,
    KILN_STATE_PREHEATING= 2,
    KILN_STATE_ACTIVE    = 3,
    KILN_STATE_COOLDOWN  = 4,
    KILN_STATE_COMPLETE  = 5,
} kiln_state_t;

static inline const char *kiln_state_str(kiln_state_t s) {
    switch (s) {
        case KILN_STATE_IDLE:       return "IDLE";
        case KILN_STATE_RESTING:    return "RESTING";
        case KILN_STATE_PREHEATING: return "PREHEATING";
        case KILN_STATE_ACTIVE:     return "ACTIVE";
        case KILN_STATE_COOLDOWN:   return "COOLDOWN";
        case KILN_STATE_COMPLETE:   return "COMPLETE";
        default:                    return "UNKNOWN";
    }
}

/* =========================================================================
 * Per-channel temperature reading  (section 5, req 2)
 *
 * Temperature is stored as integer quarter-degrees Celsius
 * (raw_qdeg / 4 = degrees Celsius) to avoid floating-point in the
 * data model.  A value of INT16_MIN means the channel is invalid.
 * ======================================================================= */

#define TEMP_INVALID_QDEG   INT16_MIN

typedef struct {
    int16_t         raw_qdeg;       /* quarter-degrees C; INT16_MIN = invalid  */
    int16_t         filt_qdeg;      /* filtered value (same encoding)          */
    uint16_t        raw_word;       /* full 16-bit SPI word for raw-capture mode*/
    sensor_status_t status;         /* per-channel validity                    */
    bool            roc_flagged;    /* rate-of-change exceeded threshold        */
    int16_t         roc_qdeg_per_s; /* actual rate, quarter-deg / s            */
} channel_reading_t;

/* =========================================================================
 * GNSS location  (section 5, req 4)
 *
 * Stored as integer micro-degrees to avoid float precision loss.
 * 1 micro-degree = 0.000001 deg = ~0.11 m at the equator.
 * ======================================================================= */

typedef struct {
    int32_t lat_udeg;       /* micro-degrees, positive = North              */
    int32_t lon_udeg;       /* micro-degrees, positive = East               */
    uint8_t satellites;
    uint8_t hdop_x10;       /* HDOP * 10 to avoid float; 255 = unknown      */
    bool    valid;          /* true only if a genuine fix has been received  */
} gnss_location_t;

/* =========================================================================
 * Full telemetry sample  (section 5, req 2)
 * ======================================================================= */

typedef struct {
    /* Sequence and timing */
    uint32_t        seq;            /* monotonic sequence number, 32-bit      */
    uint32_t        uptime_s;       /* ESP32 uptime in seconds                */
    int64_t         utc_epoch_ms;   /* UTC milliseconds since Unix epoch; 0 if unknown*/
    time_source_t   time_source;

    /* Temperature channels */
    channel_reading_t top;
    channel_reading_t mid;
    channel_reading_t bot;

    /* Diagnostics */
    uint32_t        drop_count;     /* samples dropped from the FreeRTOS queue*/
    uint32_t        filt_event_count; /* times ROC filter was triggered so far*/

    /* State */
    kiln_state_t    state;

    /* Location (locked on ACTIVE entry; zeros until then)                   */
    gnss_location_t location;

    /* Batch identity */
    char            device_id[13];  /* "AABBCC" = last 6 MAC hex chars + NUL  */
    char            batch_id[32];   /* "MAC-UTCSTART-SEQCTR" format            */

    /* Session degradation flag */
    bool            session_degraded;
    char            degraded_reason[32]; /* short machine-readable code        */

    /* Hardware health */
    float           die_temp_c;     /* ESP32 internal temperature sensor      */
    bool            env_hot;        /* die >= DIE_TEMP_ENV_HOT_C              */

    /* Reset tracking */
    uint8_t         reset_reason;   /* esp_reset_reason_t cast to uint8_t     */
    uint32_t        reset_count;    /* persistent NVS counter                 */

    /* Verification metrics  (section 4)                                      */
    uint32_t        samples_above_300;  /* count of samples with any probe >= 300 C*/
    uint32_t        samples_above_500;
    uint32_t        samples_above_600;
    uint32_t        longest_run_above_500; /* consecutive samples             */
    int32_t         degree_minutes_above_300; /* integer degree-minutes, accumulated*/
    float           peak_temp_c;    /* highest single-probe reading this session*/

    /* Pyrolysis verification flag (provisional)                              */
    bool            verified_pyrolysis;
} telemetry_sample_t;

/* =========================================================================
 * Session summary  (written to NVS at COMPLETE)
 * ======================================================================= */

typedef struct {
    char     batch_id[32];
    int64_t  start_utc_ms;
    int64_t  end_utc_ms;
    uint32_t total_samples;
    float    peak_temp_c;
    uint32_t samples_above_500;
    uint32_t longest_run_above_500;
    int32_t  degree_minutes_above_300;
    bool     verified_pyrolysis;
    bool     degraded;
    char     degraded_reason[32];
    gnss_location_t location;
} session_summary_t;

/* =========================================================================
 * On-device log record header  (section 5, req 7)
 * ======================================================================= */

typedef struct __attribute__((packed)) {
    uint32_t magic;         /* LOG_RECORD_MAGIC                               */
    uint32_t crc32;         /* CRC32 of everything after this field           */
    uint8_t  prev_hash[8];  /* first 8 bytes of SHA-256 of previous record   */
    uint32_t seq;           /* same sequence number as the embedded sample    */
    uint32_t payload_len;   /* byte length of the payload that follows        */
} log_record_hdr_t;

/* =========================================================================
 * Data model API
 * ======================================================================= */

/*
 * Initialise the mutex and zero the telemetry snapshot.
 * Must be called before any task reads or writes the model.
 */
void data_model_init(void);

/*
 * Write a new snapshot from the state task.
 * Acquires the mutex for the duration of the memcpy.
 */
void data_model_set_snapshot(const telemetry_sample_t *sample);

/*
 * Read a consistent snapshot (copies under the mutex).
 * Safe to call from any task or interrupt-safe context.
 */
void data_model_get_snapshot(telemetry_sample_t *out);

/*
 * Increment the drop counter atomically (called by sensor_task when the
 * queue is full and it must discard the oldest item).
 */
void data_model_increment_drop_count(void);

/*
 * Return the current drop count (no mutex needed; it is read atomically).
 */
uint32_t data_model_get_drop_count(void);

/*
 * Increment the filtered-event counter (called by the ROC filter).
 */
void data_model_increment_filt_event_count(void);

/* Stack and heap watermarks logged by the watchdog monitor.                  */
void data_model_log_watermarks(void);
