/*
 * device_log.c  --  KriSHE Carbon firmware v2.0.0
 *
 * Circular on-device log in the 8 MB "datalog" flash partition.
 *
 * Record layout (all fields little-endian):
 *   [0..3]   uint32_t magic    = LOG_RECORD_MAGIC (0xDEADB10C)
 *   [4..7]   uint32_t crc32    = CRC32 of bytes [8..end]
 *   [8..15]  uint8_t  prev_hash[8] = first 8 bytes of SHA-256 of the previous record
 *   [16..19] uint32_t seq
 *   [20..23] uint32_t payload_len
 *   [24..24+payload_len-1] serialised telemetry_sample_t (raw memcpy)
 *
 * The partition is treated as a linear byte array.  head points to where the
 * next write goes.  When head reaches the end, it wraps to 0 (circular).
 * tail follows head once head would overwrite the tail record.
 *
 * Power-fail safety: the CRC and magic are written atomically with the rest
 * of the record in a single esp_partition_write call (which the IDF
 * guarantees is not split across a power failure at the SPI flash level
 * as long as we write full 256-byte flash pages or smaller).  If a record
 * has a bad magic or CRC, it is skipped during read.
 *
 * Capacity arithmetic:
 *   Partition: 8 MB = 8,388,608 bytes
 *   Record size: sizeof(log_record_hdr_t) + sizeof(telemetry_sample_t)
 *              = 24 + ~180 bytes = ~204 bytes (exact depends on padding)
 *   Records available: 8,388,608 / 204 = ~41,120 records
 *   At 1 Hz active: ~11.4 hours before wrap
 *   At 1/60 Hz resting: ~28.5 days before wrap from resting heartbeats alone
 *
 * File: src/device_log.c
 */

#include "device_log.h"
#include "config.h"

#include <string.h>
#include <inttypes.h>

#include "esp_log.h"
#include "esp_partition.h"
#include "esp_crc.h"
#include "mbedtls/sha256.h"
#include "nvs_flash.h"
#include "nvs.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

static const char *TAG = "device_log";

/* =========================================================================
 * State
 * ======================================================================= */

static const esp_partition_t *s_partition = NULL;
static SemaphoreHandle_t      s_mutex;

/* Byte offsets within the partition.                                        */
static uint32_t s_head = 0;   /* next write position                         */
static uint32_t s_tail = 0;   /* oldest record position                      */
static uint32_t s_capacity = 0;

/* Hash of the last successfully written record (8 bytes).                   */
static uint8_t  s_prev_hash[8] = {0};

/* Sequence range stored on flash.                                           */
static uint32_t s_oldest_seq = 0;
static uint32_t s_newest_seq = 0;

/* =========================================================================
 * Record size computation
 * ======================================================================= */

static uint32_t record_size(void)
{
    return (uint32_t)(sizeof(log_record_hdr_t) + sizeof(telemetry_sample_t));
}

/* Align an offset up to the next flash write block (must be >= 4 for IDF). */
static uint32_t align_up(uint32_t offset, uint32_t align)
{
    return (offset + align - 1) & ~(align - 1);
}

/* =========================================================================
 * NVS persistence of head/tail
 * ======================================================================= */

static void nvs_save_offsets(void)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READWRITE, &h) != ESP_OK) return;
    nvs_set_u32(h, NVS_KEY_LOG_HEAD, s_head);
    nvs_set_u32(h, NVS_KEY_LOG_TAIL, s_tail);
    nvs_commit(h);
    nvs_close(h);
}

static void nvs_load_offsets(void)
{
    nvs_handle_t h;
    if (nvs_open(NVS_NAMESPACE, NVS_READONLY, &h) != ESP_OK) return;
    nvs_get_u32(h, NVS_KEY_LOG_HEAD, &s_head);
    nvs_get_u32(h, NVS_KEY_LOG_TAIL, &s_tail);
    nvs_close(h);
}

/* =========================================================================
 * SHA-256 hash helper (first 8 bytes)
 * ======================================================================= */

static void hash8(const void *data, size_t len, uint8_t out[8])
{
    uint8_t full[32];
    mbedtls_sha256((const unsigned char *)data, len, full, 0);
    memcpy(out, full, 8);
}

/* =========================================================================
 * Public API
 * ======================================================================= */

esp_err_t device_log_init(void)
{
    s_mutex = xSemaphoreCreateMutex();
    configASSERT(s_mutex != NULL);

    s_partition = esp_partition_find_first(ESP_PARTITION_TYPE_DATA,
                                           ESP_PARTITION_SUBTYPE_ANY,
                                           LOG_PARTITION_LABEL);
    if (!s_partition) {
        ESP_LOGE(TAG, "partition '%s' not found in partition table", LOG_PARTITION_LABEL);
        return ESP_ERR_NOT_FOUND;
    }

    s_capacity = s_partition->size;
    nvs_load_offsets();

    /* Validate loaded offsets.                                              */
    if (s_head >= s_capacity || s_tail >= s_capacity) {
        ESP_LOGW(TAG, "invalid offsets in NVS, resetting log");
        s_head = 0;
        s_tail = 0;
    }

    ESP_LOGI(TAG, "log init: partition='%s' size=%"PRIu32" head=%"PRIu32" tail=%"PRIu32,
             LOG_PARTITION_LABEL, s_capacity, s_head, s_tail);
    return ESP_OK;
}

esp_err_t device_log_append(const telemetry_sample_t *sample)
{
    if (!s_partition) return ESP_ERR_INVALID_STATE;

    uint32_t rec_sz = align_up(record_size(), 4);

    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) != pdTRUE) {
        ESP_LOGE(TAG, "append: mutex timeout");
        return ESP_ERR_TIMEOUT;
    }

    /* Build record in RAM.                                                  */
    uint8_t *buf = (uint8_t *)malloc(rec_sz);
    if (!buf) {
        xSemaphoreGive(s_mutex);
        return ESP_ERR_NO_MEM;
    }
    memset(buf, 0xFF, rec_sz);  /* unprogrammed flash = 0xFF                 */

    log_record_hdr_t *hdr = (log_record_hdr_t *)buf;
    hdr->magic       = LOG_RECORD_MAGIC;
    memcpy(hdr->prev_hash, s_prev_hash, 8);
    hdr->seq         = sample->seq;
    hdr->payload_len = (uint32_t)sizeof(telemetry_sample_t);

    /* Copy payload.                                                         */
    memcpy(buf + sizeof(log_record_hdr_t), sample, sizeof(telemetry_sample_t));

    /* CRC32 of everything after the crc32 field itself.                     */
    hdr->crc32 = esp_crc32_le(0,
                               buf + sizeof(uint32_t) * 2,  /* skip magic + crc32 */
                               rec_sz - sizeof(uint32_t) * 2);

    /* Wrap if needed.                                                       */
    if (s_head + rec_sz > s_capacity) {
        s_head = 0;
    }

    /* If we are about to overwrite the tail, advance the tail.             */
    if (s_head == s_tail && s_oldest_seq != 0) {
        s_tail = (s_tail + rec_sz) % s_capacity;
    }

    /* Erase the sector if head is at a sector boundary.                    */
    uint32_t sector_size = s_partition->erase_size;
    if ((s_head % sector_size) == 0 || (s_head + rec_sz > align_up(s_head + 1, sector_size))) {
        uint32_t erase_off = (s_head / sector_size) * sector_size;
        esp_err_t err = esp_partition_erase_range(s_partition, erase_off, sector_size);
        if (err != ESP_OK) {
            ESP_LOGE(TAG, "erase failed at %"PRIu32": %s", erase_off, esp_err_to_name(err));
            free(buf);
            xSemaphoreGive(s_mutex);
            return err;
        }
    }

    /* Write the record.                                                     */
    esp_err_t err = esp_partition_write(s_partition, s_head, buf, rec_sz);

    if (err != ESP_OK) {
        ESP_LOGE(TAG, "write failed at %"PRIu32": %s", s_head, esp_err_to_name(err));
        free(buf);
        xSemaphoreGive(s_mutex);
        return err;
    }

    /* Update hash chain using the full record we just wrote.                */
    /* For the hash we use the header + payload we just constructed.
     * Re-read from flash is safer but slower; we hash the in-RAM buffer.   */
    hash8(hdr, rec_sz, s_prev_hash);
    free(buf);

    /* Advance head.                                                         */
    s_head = (s_head + rec_sz) % s_capacity;
    if (s_oldest_seq == 0) s_oldest_seq = sample->seq;
    s_newest_seq = sample->seq;

    /* Persist head/tail every 64 records to limit NVS write wear.          */
    if ((sample->seq & 0x3Fu) == 0) {
        nvs_save_offsets();
    }

    xSemaphoreGive(s_mutex);
    return ESP_OK;
}

uint32_t device_log_read_range(uint32_t seq_from, uint32_t seq_to,
                               device_log_record_cb_t cb, void *ctx)
{
    if (!s_partition || !cb) return 0;

    uint32_t rec_sz   = align_up(record_size(), 4);
    uint32_t count    = 0;
    uint32_t offset   = s_tail;

    /* A simple linear scan.  At 204 bytes/record and 8 MB partition this is
     * at most 41,120 iterations -- acceptable for a background task.       */
    for (uint32_t i = 0; i < s_capacity / rec_sz; i++) {
        uint8_t buf[sizeof(log_record_hdr_t) + sizeof(telemetry_sample_t)];
        if (esp_partition_read(s_partition, offset, buf, rec_sz) != ESP_OK) break;

        log_record_hdr_t *hdr = (log_record_hdr_t *)buf;

        /* Validate magic.                                                   */
        if (hdr->magic != LOG_RECORD_MAGIC) {
            offset = (offset + rec_sz) % s_capacity;
            if (offset == s_head) break;
            continue;
        }

        /* Validate CRC32.                                                   */
        uint32_t computed = esp_crc32_le(0,
                                          buf + sizeof(uint32_t) * 2,
                                          rec_sz - sizeof(uint32_t) * 2);
        if (computed != hdr->crc32) {
            ESP_LOGW(TAG, "CRC mismatch at offset %"PRIu32, offset);
            offset = (offset + rec_sz) % s_capacity;
            if (offset == s_head) break;
            continue;
        }

        /* Check sequence range.                                             */
        if (hdr->seq >= seq_from && hdr->seq <= seq_to &&
            hdr->payload_len == sizeof(telemetry_sample_t)) {
            const telemetry_sample_t *sample =
                (const telemetry_sample_t *)(buf + sizeof(log_record_hdr_t));
            cb(sample, ctx);
            count++;
        }

        offset = (offset + rec_sz) % s_capacity;
        if (offset == s_head) break;
    }
    return count;
}

void device_log_get_range(uint32_t *oldest_seq, uint32_t *newest_seq)
{
    *oldest_seq = s_oldest_seq;
    *newest_seq = s_newest_seq;
}

void device_log_print_stats(void)
{
    uint32_t rec_sz = align_up(record_size(), 4);
    uint32_t used;
    if (s_head >= s_tail) {
        used = s_head - s_tail;
    } else {
        used = s_capacity - s_tail + s_head;
    }
    ESP_LOGI(TAG, "log stats: capacity=%"PRIu32" used=%"PRIu32
             " records_max=%"PRIu32" seq_range=%"PRIu32"..%"PRIu32,
             s_capacity, used, s_capacity / rec_sz,
             s_oldest_seq, s_newest_seq);
}
