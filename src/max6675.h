/*
 * max6675.h  --  KriSHE Carbon firmware v2.0.0
 *
 * MAX6675 bit-banged SPI driver.  Handles per-channel validity, conversion
 * timing, raw-capture mode, and rate-of-change flagging.
 *
 * File: src/max6675.h
 */

#pragma once

#include <stdint.h>
#include <stdbool.h>
#include "data_model.h"

/* Result of reading one channel.                                            */
typedef struct {
    channel_reading_t reading;  /* decoded result with status                */
    int64_t           cs_rise_time_us; /* esp_timer_get_time() when CS went HIGH */
} max6675_result_t;

/* Initialise GPIO pins.  Call once before any read.                        */
void max6675_init(void);

/*
 * Read all three channels in sequence and return results through the
 * provided array (index 0 = TOP, 1 = MID, 2 = BOT).
 *
 * Respects the 250 ms minimum conversion period per channel using
 * timestamps stored from the previous CS-rise.  Returns false for any
 * channel that is not yet ready.
 *
 * The very first read after power-on sets the NOT_READY status and
 * starts the first conversion; subsequent reads are valid.
 *
 * prev_readings: array[3] of previous channel_reading_t for ROC calculation.
 * delta_s: time in seconds since the previous sample (used for ROC).
 */
void max6675_sample_all(max6675_result_t results[3],
                        const channel_reading_t prev[3],
                        float delta_s);

/*
 * Raw-capture mode: read one raw 16-bit word from a channel without any
 * decoding.  Used by the raw-capture task to log SPI words with timestamps
 * for offline replay.  Does NOT enforce the 250 ms timing rule; caller is
 * responsible.
 */
uint16_t max6675_read_raw_word(int cs_pin);

/*
 * Logic-analyser verification note (section 5, req 1):
 *
 * The MAX6675 shifts data out on the FALLING edge of SCK (Mode 0, CPOL=0,
 * CPHA=0: data is valid on the rising edge and changes on the falling edge).
 * The firmware drives SCK LOW, pulls CS LOW, waits tCSS, then for each bit:
 *   1. Drives SCK HIGH -- data on SO is now valid -- reads SO.
 *   2. Drives SCK LOW  -- MAX6675 shifts the next bit onto SO.
 *
 * To confirm with a logic analyser:
 *   - Trigger on CS falling edge.
 *   - Verify SO transitions occur on SCK falling edges.
 *   - Sample SO on SCK rising edges.
 *   - Confirm the 16-bit frame matches D15=0, D14..D3=temp, D2=open, D1=0.
 */
