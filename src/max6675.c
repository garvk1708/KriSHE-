/*
 * max6675.c  --  KriSHE Carbon firmware v2.0.0
 *
 * MAX6675 bit-banged SPI driver with per-channel validity, conversion-timing
 * enforcement, ROC flagging, and raw-capture support.
 *
 * References:
 *   Datasheet 19-2235 Rev 3, "Functional Description" and
 *   "Electrical Characteristics" sections.
 *
 * File: src/max6675.c
 */

#include "max6675.h"
#include "config.h"
#include "data_model.h"

#include <string.h>
#include <stdlib.h>

#include "driver/gpio.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "rom/ets_sys.h"   /* ets_delay_us() */

static const char *TAG = "max6675";

/* =========================================================================
 * Channel descriptor
 * ======================================================================= */

typedef struct {
    int      cs_pin;
    int64_t  last_cs_rise_us;  /* time of the last CS rising edge            */
    bool     first_read_done;  /* false until the very first read completes  */
} channel_t;

static channel_t s_channels[3] = {
    { .cs_pin = PIN_MAX6675_CS_TOP, .last_cs_rise_us = 0, .first_read_done = false },
    { .cs_pin = PIN_MAX6675_CS_MID, .last_cs_rise_us = 0, .first_read_done = false },
    { .cs_pin = PIN_MAX6675_CS_BOT, .last_cs_rise_us = 0, .first_read_done = false },
};

/* =========================================================================
 * GPIO initialisation
 * ======================================================================= */

void max6675_init(void)
{
    /* SCK: output, start LOW (CPOL=0).                                      */
    gpio_config_t sck_cfg = {
        .pin_bit_mask = (1ULL << PIN_MAX6675_SCK),
        .mode         = GPIO_MODE_OUTPUT,
        .pull_up_en   = GPIO_PULLUP_DISABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type    = GPIO_INTR_DISABLE,
    };
    ESP_ERROR_CHECK(gpio_config(&sck_cfg));
    gpio_set_level(PIN_MAX6675_SCK, 0);

    /* SO: input with pull-up.  Pull-up ensures a disconnected bus reads 1
     * (which will fail the D15=0 check) rather than floating 0.            */
    gpio_config_t so_cfg = {
        .pin_bit_mask = (1ULL << PIN_MAX6675_SO),
        .mode         = GPIO_MODE_INPUT,
        .pull_up_en   = GPIO_PULLUP_ENABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type    = GPIO_INTR_DISABLE,
    };
    ESP_ERROR_CHECK(gpio_config(&so_cfg));

    /* CS pins: output, start HIGH (inactive).  All chips share SO, so we
     * must never lower more than one CS at a time.                          */
    int cs_pins[] = { PIN_MAX6675_CS_TOP, PIN_MAX6675_CS_MID, PIN_MAX6675_CS_BOT };
    for (int i = 0; i < 3; i++) {
        gpio_config_t cs_cfg = {
            .pin_bit_mask = (1ULL << cs_pins[i]),
            .mode         = GPIO_MODE_OUTPUT,
            .pull_up_en   = GPIO_PULLUP_ENABLE,  /* idle high when float    */
            .pull_down_en = GPIO_PULLDOWN_DISABLE,
            .intr_type    = GPIO_INTR_DISABLE,
        };
        ESP_ERROR_CHECK(gpio_config(&cs_cfg));
        gpio_set_level(cs_pins[i], 1);   /* de-assert                        */
    }

    ESP_LOGI(TAG, "MAX6675 GPIO initialised (SCK=%d SO=%d CS=%d/%d/%d)",
             PIN_MAX6675_SCK, PIN_MAX6675_SO,
             PIN_MAX6675_CS_TOP, PIN_MAX6675_CS_MID, PIN_MAX6675_CS_BOT);
}

/* =========================================================================
 * Low-level bit-bang read
 *
 * Timing (datasheet Fig. 1):
 *   - CS goes LOW to start the transaction.
 *   - After tCSS (>= 100 ns, we use MAX6675_CSS_US for margin), the first
 *     SCK rising edge is valid.
 *   - Data is shifted on SCK falling edge and valid on SCK rising edge
 *     (SPI Mode 0: CPOL=0, CPHA=0).
 *   - CS goes HIGH to end the transaction and start the next conversion.
 *
 * Returns the raw 16-bit word exactly as the MAX6675 clocked it out.
 * Does NOT check timing -- the caller is responsible.
 * ======================================================================= */

uint16_t max6675_read_raw_word(int cs_pin)
{
    uint16_t word = 0;

    gpio_set_level(cs_pin, 0);           /* assert CS (active LOW)           */
    ets_delay_us(MAX6675_CSS_US);        /* tCSS: wait for bus to settle      */

    for (int bit = 15; bit >= 0; bit--) {
        gpio_set_level(PIN_MAX6675_SCK, 1);   /* rising edge: sample data   */
        ets_delay_us(MAX6675_CLK_HALF_US);
        if (gpio_get_level(PIN_MAX6675_SO)) {
            word |= (uint16_t)(1u << bit);
        }
        gpio_set_level(PIN_MAX6675_SCK, 0);   /* falling edge: chip shifts next bit*/
        ets_delay_us(MAX6675_CLK_HALF_US);
    }

    gpio_set_level(cs_pin, 1);           /* de-assert CS; starts next conversion */
    return word;
}

/* =========================================================================
 * Decode one raw word into a channel_reading_t
 *
 * Bit layout (datasheet Rev 3, "Electrical Characteristics"):
 *   D15       dummy, always 0
 *   D14..D3   12-bit temperature, 0.25 C per LSB
 *   D2        open thermocouple flag (1 = open)
 *   D1        device ID, always 0
 *   D0        tri-state indicator
 * ======================================================================= */

static void decode_word(uint16_t word, channel_reading_t *out)
{
    memset(out, 0, sizeof(*out));
    out->raw_word = word;

    /* D15 must be 0.  If it is 1, the bus is floating or shorted.          */
    if (word & 0x8000u) {
        out->status   = SENSOR_BUS_FAULT;
        out->raw_qdeg = TEMP_INVALID_QDEG;
        return;
    }

    /* 0xFFFF: all-ones is explicitly invalid (datasheet note; CS was low
     * during a conversion, or the chip is unpowered).                      */
    if (word == 0xFFFFu) {
        out->status   = SENSOR_BUS_FAULT;
        out->raw_qdeg = TEMP_INVALID_QDEG;
        return;
    }

    /* D1 device ID must be 0.                                              */
    if (word & 0x0002u) {
        out->status   = SENSOR_BUS_FAULT;
        out->raw_qdeg = TEMP_INVALID_QDEG;
        return;
    }

    /* D2 open thermocouple flag.                                           */
    if (word & 0x0004u) {
        out->status   = SENSOR_OPEN;
        out->raw_qdeg = TEMP_INVALID_QDEG;
        return;
    }

    /* 0x0000: all-zeros.  This can mean either 0.0 C (valid, unlikely in a
     * kiln environment but possible at startup) or a stuck bus.  We accept
     * it as a valid 0 C reading because rejecting it would silently discard
     * a real below-ambient reading; the raw_word in the log allows auditors
     * to investigate.  We do NOT fill it with a fake number.               */

    /* Extract 12-bit temperature field (D14..D3).                          */
    uint16_t raw_12 = (word >> 3) & 0x0FFFu;

    /* SATURATED check: raw_12 >= MAX6675_SATURATED_RAW.                    */
    if (raw_12 >= (uint16_t)MAX6675_SATURATED_RAW) {
        out->status   = SENSOR_SATURATED;
        /* We still decode the value so it appears in the log, flagged.      */
        out->raw_qdeg = (int16_t)raw_12;  /* quarter-degrees = raw_12 * 1   */
        return;
    }

    /* Valid reading.  raw_12 is already in quarter-degrees (0.25 C per LSB).*/
    out->raw_qdeg = (int16_t)raw_12;
    out->status   = SENSOR_OK;
}

/* =========================================================================
 * Sample all three channels
 * ======================================================================= */

void max6675_sample_all(max6675_result_t results[3],
                        const channel_reading_t prev[3],
                        float delta_s)
{
    int64_t now_us = esp_timer_get_time();

    for (int i = 0; i < 3; i++) {
        channel_t        *ch  = &s_channels[i];
        max6675_result_t *res = &results[i];

        /* --- Conversion timing check ---
         * After CS rises, the MAX6675 needs MAX6675_MIN_CONV_MS before the
         * next read is valid.  We check using timestamps, not delays.
         * On the very first invocation, last_cs_rise_us is 0; the elapsed
         * time will appear enormous, so the check passes correctly.          */
        int64_t elapsed_us = now_us - ch->last_cs_rise_us;
        int64_t min_us     = (int64_t)MAX6675_MIN_CONV_MS * 1000LL;

        if (ch->last_cs_rise_us != 0 && elapsed_us < min_us) {
            /* Conversion not yet complete.  Return STALE; do not clock the bus.*/
            memset(res, 0, sizeof(*res));
            res->reading.status   = SENSOR_STALE;
            res->reading.raw_qdeg = TEMP_INVALID_QDEG;
            res->reading.filt_qdeg = TEMP_INVALID_QDEG;
            res->cs_rise_time_us  = ch->last_cs_rise_us;
            continue;
        }

        /* --- Read the raw word --- */
        uint16_t word = max6675_read_raw_word(ch->cs_pin);

        /* Record when CS rose (= when the NEW conversion started).         */
        ch->last_cs_rise_us = esp_timer_get_time();
        res->cs_rise_time_us = ch->last_cs_rise_us;

        /* --- First read after power-on is discarded --- */
        if (!ch->first_read_done) {
            ch->first_read_done = true;
            memset(res, 0, sizeof(*res));
            res->reading.status    = SENSOR_NOT_READY;
            res->reading.raw_qdeg  = TEMP_INVALID_QDEG;
            res->reading.filt_qdeg = TEMP_INVALID_QDEG;
            res->reading.raw_word  = word;
            ESP_LOGI(TAG, "ch%d: first read discarded (NOT_READY)", i);
            continue;
        }

        /* --- Decode --- */
        decode_word(word, &res->reading);

        /* --- Rate-of-change check ---
         * We keep both raw and filtered values.  The "filtered" value is
         * the previous valid value when the ROC flag fires; this provides
         * the chart with a continuity line rather than a spike.
         * We never overwrite raw_qdeg.                                      */
        if (res->reading.status == SENSOR_OK &&
            prev[i].status == SENSOR_OK &&
            delta_s > 0.0f)
        {
            float prev_c   = (float)prev[i].raw_qdeg / 4.0f;
            float curr_c   = (float)res->reading.raw_qdeg / 4.0f;
            float roc_c_s  = (curr_c - prev_c) / delta_s;
            float abs_roc  = roc_c_s < 0.0f ? -roc_c_s : roc_c_s;

            /* Store rate regardless of flag (informational).                */
            float roc_qdeg_s = roc_c_s * 4.0f;
            if (roc_qdeg_s > INT16_MAX) roc_qdeg_s = INT16_MAX;
            if (roc_qdeg_s < INT16_MIN) roc_qdeg_s = INT16_MIN;
            res->reading.roc_qdeg_per_s = (int16_t)roc_qdeg_s;

            if (abs_roc > (float)TEMP_ROC_FLAG_THRESHOLD_C_PER_S) {
                res->reading.roc_flagged = true;
                /* Filtered value = previous valid value (hold).             */
                res->reading.filt_qdeg = prev[i].filt_qdeg;
                data_model_increment_filt_event_count();
                ESP_LOGW(TAG, "ch%d ROC flag: %.1f C/s (raw=%.2f prev=%.2f)",
                         i, roc_c_s, curr_c, prev_c);
            } else {
                res->reading.roc_flagged = false;
                res->reading.filt_qdeg   = res->reading.raw_qdeg;
            }
        } else {
            /* No previous valid reading; filtered = raw.                   */
            res->reading.filt_qdeg   = res->reading.raw_qdeg;
            res->reading.roc_flagged = false;
        }

        ESP_LOGD(TAG, "ch%d: raw=0x%04X status=%s raw_qdeg=%d filt_qdeg=%d roc=%d/s flagged=%d",
                 i, word,
                 sensor_status_str(res->reading.status),
                 res->reading.raw_qdeg,
                 res->reading.filt_qdeg,
                 res->reading.roc_qdeg_per_s,
                 (int)res->reading.roc_flagged);
    }
}
