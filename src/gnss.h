/*
 * gnss.h  --  KriSHE Carbon firmware v2.0.0
 *
 * GNSS NMEA parser for the 7Semi L89HA module.
 * Parses $GNRMC and $GNZDA for full UTC date+time, $GNGGA for location.
 * Performs XOR checksum validation before any field parsing.
 *
 * File: src/gnss.h
 */

#pragma once

#include <stdint.h>
#include <stdbool.h>
#include "data_model.h"

/* Parsed GNSS time+location snapshot.  All fields are set by gnss_update()
 * and read by the state task.  Access is protected by gnss_get_snapshot().  */
typedef struct {
    /* UTC date and time.  valid_time is true only when a good RMC or ZDA
     * sentence with a valid date has been parsed.                           */
    bool     valid_time;
    int      year;           /* full year, e.g. 2026                          */
    int      month;          /* 1..12                                         */
    int      day;            /* 1..31                                         */
    int      hour;
    int      minute;
    int      second;
    int      centisecond;    /* from GGA/RMC fractional field                 */

    /* Derived UTC epoch in milliseconds.  0 when valid_time is false.       */
    int64_t  utc_epoch_ms;

    /* Location from GGA.  Valid only when fix_quality >= 1.                 */
    gnss_location_t location;

    /* Raw NMEA line count for diagnostics.                                  */
    uint32_t sentences_parsed;
    uint32_t checksum_failures;
} gnss_snapshot_t;

/*
 * Initialise UART2 for the L89HA (9600 8N1).
 * Must be called before gnss_update().
 */
void gnss_init(void);

/*
 * Read bytes from UART2, accumulate complete sentences, and parse them.
 * Call this in a tight loop inside gnss_task.
 * Returns true if at least one sentence was processed.
 */
bool gnss_update(void);

/*
 * Copy the current parsed snapshot under internal mutex.
 * Safe to call from any task.
 */
void gnss_get_snapshot(gnss_snapshot_t *out);

/*
 * Verify the NMEA XOR checksum of a complete sentence (including the
 * leading '$' and trailing "*HH").
 * Returns true if the checksum matches.
 * Exposed for unit testing with VECTOR sentences.
 */
bool gnss_verify_checksum(const char *sentence);

/*
 * Reconstruct UTC for samples taken before the first GNSS fix.
 */
int64_t gnss_reconstruct_epoch_ms(int64_t sample_uptime_us);

/*
 * NOTE on GNSS configuration commands:
 * The 7Semi L89HA manual is NOT attached.  No proprietary configuration
 * commands are sent in this version.
 * TODO: Once the L89HA manual is obtained, add $PMTK commands to:
 *   - Enable simultaneous GGA + RMC + ZDA output at 1 Hz.
 *   - Disable unused sentence types to reduce UART traffic.
 * Until then, the firmware accepts whatever the module outputs by default.
 */
