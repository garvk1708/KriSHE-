/*
 * device_log.h  --  KriSHE Carbon firmware v2.0.0
 *
 * On-device circular log in the "datalog" flash partition.
 * Sector-aligned append with CRC32 per record and a 8-byte hash chain.
 *
 * File: src/device_log.h
 */

#pragma once

#include <stdint.h>
#include <stdbool.h>
#include "data_model.h"

/* Initialise the log subsystem.  Reads head/tail offsets from NVS.         */
esp_err_t device_log_init(void);

/* Append a telemetry sample to the log.  Thread-safe.
 * Overwrites the oldest record when the partition is full (circular).
 * Returns ESP_OK on success.                                               */
esp_err_t device_log_append(const telemetry_sample_t *sample);

/* Read records with sequence numbers in [seq_from, seq_to] inclusive.
 * Calls the provided callback once per decoded record.
 * Returns the number of records yielded.                                   */
typedef void (*device_log_record_cb_t)(const telemetry_sample_t *sample, void *ctx);
uint32_t device_log_read_range(uint32_t seq_from, uint32_t seq_to,
                               device_log_record_cb_t cb, void *ctx);

/* Return the sequence number range currently stored in the log.            */
void device_log_get_range(uint32_t *oldest_seq, uint32_t *newest_seq);

/* Diagnostic: log current head/tail/capacity to console.                  */
void device_log_print_stats(void);
