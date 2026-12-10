/*
 * gnss.c  --  KriSHE Carbon firmware v2.0.0
 *
 * GNSS NMEA parser.  Parses $GNRMC and $GNZDA for UTC date, $GNGGA for
 * location.  Uses a UTC-safe epoch conversion (not mktime which uses local
 * time and cannot be configured to UTC portably on ESP-IDF without setenv).
 *
 * File: src/gnss.c
 */

#include "gnss.h"
#include "config.h"

#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <ctype.h>

#include "driver/uart.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "esp_timer.h"

static const char *TAG = "gnss";

/* =========================================================================
 * Internal state
 * ======================================================================= */

static gnss_snapshot_t  s_snap;
static SemaphoreHandle_t s_mutex;

/* Line accumulation buffer: longest NMEA sentence is 82 chars + CR + LF.  */
#define NMEA_BUF_SIZE 128
static char  s_line_buf[NMEA_BUF_SIZE];
static int   s_line_len = 0;

/* First valid fix tracking for back-fill reconstruction.                   */
static bool  s_first_fix_done = false;
static int64_t s_first_fix_epoch_ms = 0;  /* UTC epoch at first fix         */
static int64_t s_first_fix_uptime_us = 0; /* esp_timer_get_time() at fix    */

/* =========================================================================
 * UTC-safe days-per-month (handles leap years)
 * ======================================================================= */

static bool is_leap_year(int y)
{
    return (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0);
}

static const int s_days_in_month[12] = {
    31,28,31,30,31,30,31,31,30,31,30,31
};

static int days_in_month(int m, int y)
{
    if (m == 2 && is_leap_year(y)) return 29;
    return s_days_in_month[m - 1];
}

/* Days from 1970-01-01 to year y, month m, day d (all in UTC, all valid).  */
static int64_t utc_to_days(int y, int m, int d)
{
    /* Count full years from 1970.                                           */
    int64_t days = 0;
    for (int yr = 1970; yr < y; yr++) {
        days += is_leap_year(yr) ? 366 : 365;
    }
    /* Count full months in the current year.                                */
    for (int mo = 1; mo < m; mo++) {
        days += days_in_month(mo, y);
    }
    days += (d - 1);
    return days;
}

/*
 * Convert UTC calendar time to Unix epoch milliseconds.
 * Does NOT call mktime (which converts local time, not UTC).
 */
static int64_t utc_to_epoch_ms(int y, int m, int d, int h, int min, int s, int cs)
{
    /* Reject obviously invalid fields.                                      */
    if (y < 2000 || y > 2099) return 0;
    if (m < 1 || m > 12)      return 0;
    if (d < 1 || d > 31)      return 0;
    if (h < 0 || h > 23)      return 0;
    if (min < 0 || min > 59)  return 0;
    if (s < 0 || s > 60)      return 0; /* 60 = leap second */
    if (cs < 0 || cs > 99)    cs = 0;

    int64_t days  = utc_to_days(y, m, d);
    int64_t epoch = days * 86400LL;
    epoch += (int64_t)h   * 3600LL;
    epoch += (int64_t)min * 60LL;
    epoch += (int64_t)s;
    return epoch * 1000LL + (int64_t)cs * 10LL;
}

/* =========================================================================
 * Checksum verifier
 * ======================================================================= */

bool gnss_verify_checksum(const char *sentence)
{
    if (!sentence || sentence[0] != '$') return false;

    /* Find the '*'.                                                         */
    const char *star = strchr(sentence, '*');
    if (!star || strlen(star) < 3) return false;

    /* XOR of all bytes between '$' and '*' exclusive.                      */
    uint8_t xor = 0;
    for (const char *p = sentence + 1; p < star; p++) {
        xor ^= (uint8_t)(*p);
    }

    /* Parse the two hex digits after '*'.                                   */
    char hex[3] = { star[1], star[2], '\0' };
    char *end;
    long transmitted = strtol(hex, &end, 16);
    if (end != hex + 2) return false; /* not exactly 2 hex digits           */

    return (uint8_t)transmitted == xor;
}

/* =========================================================================
 * Field helper: return a pointer to the nth comma-delimited field.
 * Returns NULL if the field index is out of range.
 * The returned pointer is inside the line buffer and valid until the next
 * call to gnss_update().
 * ======================================================================= */

static const char *get_field(const char *sentence, int n)
{
    const char *p = sentence;
    for (int i = 0; i < n; i++) {
        p = strchr(p, ',');
        if (!p) return NULL;
        p++;  /* skip the comma */
    }
    return p;
}

/* Parse HHMMSS.SS time string into h, m, s, cs.
 * Returns false if the string is empty or malformed.                        */
static bool parse_time_field(const char *f, int *h, int *m, int *s, int *cs)
{
    if (!f || f[0] == ',' || f[0] == '\0') return false;
    if (strlen(f) < 6) return false;

    char buf[3] = {0};

    buf[0] = f[0]; buf[1] = f[1];
    *h = (int)strtol(buf, NULL, 10);

    buf[0] = f[2]; buf[1] = f[3];
    *m = (int)strtol(buf, NULL, 10);

    buf[0] = f[4]; buf[1] = f[5];
    *s = (int)strtol(buf, NULL, 10);

    *cs = 0;
    if (f[6] == '.') {
        /* Up to two digits of fractional seconds.                           */
        char fbuf[3] = {'0','0','\0'};
        if (f[7]) fbuf[0] = f[7];
        if (f[8]) fbuf[1] = f[8];
        *cs = (int)strtol(fbuf, NULL, 10);
    }
    return true;
}

/* Parse DDMMYY date string into d, m, y.                                   */
static bool parse_date_field(const char *f, int *d, int *m, int *y)
{
    if (!f || f[0] == ',' || f[0] == '\0') return false;
    if (strlen(f) < 6) return false;

    char buf[3] = {0};

    buf[0] = f[0]; buf[1] = f[1];
    *d = (int)strtol(buf, NULL, 10);

    buf[0] = f[2]; buf[1] = f[3];
    *m = (int)strtol(buf, NULL, 10);

    buf[0] = f[4]; buf[1] = f[5];
    int yy = (int)strtol(buf, NULL, 10);
    *y = 2000 + yy;  /* 2-digit year pivot: all dates are 2000..2099         */
    return true;
}

/* Parse DDMM.MMMM latitude/longitude into micro-degrees.
 * direction is 'N'/'S' for lat, 'E'/'W' for lon.                           */
static int32_t parse_coord_udeg(const char *f, char direction)
{
    if (!f || f[0] == '\0' || f[0] == ',') return 0;

    /* Find the decimal point to split degrees and minutes.                 */
    const char *dot = strchr(f, '.');
    if (!dot) return 0;

    /* Degrees: all digits before (dot - 2).                                */
    int deg_len = (int)(dot - f) - 2;
    if (deg_len < 1) return 0;

    char deg_buf[6] = {0};
    if (deg_len >= (int)sizeof(deg_buf)) return 0;
    memcpy(deg_buf, f, (size_t)deg_len);
    int deg = (int)strtol(deg_buf, NULL, 10);

    /* Minutes: 2 integer digits + fractional.                              */
    double min_int = strtod(f + deg_len, NULL);
    double decimal_deg = (double)deg + min_int / 60.0;

    if (direction == 'S' || direction == 'W') {
        decimal_deg = -decimal_deg;
    }

    return (int32_t)(decimal_deg * 1.0e6);  /* micro-degrees, integer       */
}

/* =========================================================================
 * Sentence parsers
 * ======================================================================= */

/*
 * $GNRMC,HHMMSS.SS,A,DDMM.MMMM,N,DDDMM.MMMM,E,spd,cog,DDMMYY,...*HH
 * Field indices (0-based, after sentence ID):
 *   1: UTC time
 *   2: Status A=valid V=void
 *   3: Latitude
 *   4: N/S
 *   5: Longitude
 *   6: E/W
 *   9: Date DDMMYY
 */
static void parse_rmc(const char *sentence)
{
    const char *f;
    int h=0, m=0, s=0, cs=0, d=0, mon=0, y=0;

    f = get_field(sentence, 1);
    if (!parse_time_field(f, &h, &m, &s, &cs)) return;

    f = get_field(sentence, 2);
    if (!f || f[0] != 'A') return;  /* void fix */

    f = get_field(sentence, 9);
    if (!parse_date_field(f, &d, &mon, &y)) return;

    int64_t epoch_ms = utc_to_epoch_ms(y, mon, d, h, m, s, cs);
    if (epoch_ms == 0) return;

    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) != pdTRUE) return;

    s_snap.valid_time    = true;
    s_snap.year          = y;
    s_snap.month         = mon;
    s_snap.day           = d;
    s_snap.hour          = h;
    s_snap.minute        = m;
    s_snap.second        = s;
    s_snap.centisecond   = cs;
    s_snap.utc_epoch_ms  = epoch_ms;

    /* Record first fix for back-fill.                                       */
    if (!s_first_fix_done) {
        s_first_fix_done      = true;
        s_first_fix_epoch_ms  = epoch_ms;
        s_first_fix_uptime_us = esp_timer_get_time();
        ESP_LOGI(TAG, "first valid UTC fix: %04d-%02d-%02d %02d:%02d:%02d (epoch_ms=%" PRId64 ")",
                 y, mon, d, h, m, s, epoch_ms);
    }

    xSemaphoreGive(s_mutex);
}

/*
 * $GNZDA,HHMMSS.SS,DD,MM,YYYY,ltzh,ltzn*HH
 * Provides full 4-digit year; preferred over RMC when available.
 *   1: UTC time
 *   2: day
 *   3: month
 *   4: year (4-digit)
 */
static void parse_zda(const char *sentence)
{
    int h=0, m=0, s=0, cs=0, d=0, mon=0, y=0;

    const char *f = get_field(sentence, 1);
    if (!parse_time_field(f, &h, &m, &s, &cs)) return;

    f = get_field(sentence, 2);
    if (!f || f[0] == '\0' || f[0] == ',') return;
    d = (int)strtol(f, NULL, 10);

    f = get_field(sentence, 3);
    if (!f || f[0] == '\0' || f[0] == ',') return;
    mon = (int)strtol(f, NULL, 10);

    f = get_field(sentence, 4);
    if (!f || f[0] == '\0' || f[0] == ',') return;
    y = (int)strtol(f, NULL, 10);

    if (y < 2000) return;  /* pre-millennium dates are a parse error         */

    int64_t epoch_ms = utc_to_epoch_ms(y, mon, d, h, m, s, cs);
    if (epoch_ms == 0) return;

    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) != pdTRUE) return;

    s_snap.valid_time   = true;
    s_snap.year         = y;
    s_snap.month        = mon;
    s_snap.day          = d;
    s_snap.hour         = h;
    s_snap.minute       = m;
    s_snap.second       = s;
    s_snap.centisecond  = cs;
    s_snap.utc_epoch_ms = epoch_ms;

    if (!s_first_fix_done) {
        s_first_fix_done      = true;
        s_first_fix_epoch_ms  = epoch_ms;
        s_first_fix_uptime_us = esp_timer_get_time();
    }

    xSemaphoreGive(s_mutex);
}

/*
 * $GNGGA,HHMMSS.SS,lat,N,lon,E,fix,sat,hdop,alt,M,sep,M,,*HH
 *   1: UTC time (no date; we use RMC/ZDA for date)
 *   2: Latitude
 *   3: N/S
 *   4: Longitude
 *   5: E/W
 *   6: Fix quality (0=invalid, 1=GPS, 2=DGPS)
 *   7: Satellites
 *   8: HDOP
 */
static void parse_gga(const char *sentence)
{
    const char *f;

    f = get_field(sentence, 6);
    if (!f) return;
    int fix = (int)strtol(f, NULL, 10);
    if (fix < 1) return;  /* no fix */

    f = get_field(sentence, 2);
    const char *ns_f = get_field(sentence, 3);
    char ns = (ns_f && ns_f[0] == 'S') ? 'S' : 'N';
    int32_t lat_udeg = parse_coord_udeg(f, ns);

    f = get_field(sentence, 4);
    const char *ew_f = get_field(sentence, 5);
    char ew = (ew_f && ew_f[0] == 'W') ? 'W' : 'E';
    int32_t lon_udeg = parse_coord_udeg(f, ew);

    f = get_field(sentence, 7);
    uint8_t sats = f ? (uint8_t)strtol(f, NULL, 10) : 0;

    f = get_field(sentence, 8);
    uint8_t hdop_x10 = 255;  /* unknown */
    if (f && f[0] != ',' && f[0] != '\0') {
        double hdop = strtod(f, NULL);
        if (hdop < 25.5) hdop_x10 = (uint8_t)(hdop * 10.0);
    }

    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) != pdTRUE) return;

    /* Lock the first valid fix; never overwrite with zeros.
     * Drift check: if a subsequent fix disagrees by > 10 km, log a warning
     * but do NOT discard it -- hardware drift check cannot detect spoofing.
     * Spoofing cannot be detected by these checks (documented in README).   */
    if (s_snap.location.valid) {
        int32_t dlat = lat_udeg - s_snap.location.lat_udeg;
        int32_t dlon = lon_udeg - s_snap.location.lon_udeg;
        /* 10 km ~ 90000 micro-degrees of lat at equator.                   */
        if ((dlat > 90000 || dlat < -90000) ||
            (dlon > 90000 || dlon < -90000)) {
            ESP_LOGW(TAG, "GGA: large position drift dlat=%ld dlon=%ld udeg",
                     (long)dlat, (long)dlon);
        }
    }

    s_snap.location.lat_udeg   = lat_udeg;
    s_snap.location.lon_udeg   = lon_udeg;
    s_snap.location.satellites = sats;
    s_snap.location.hdop_x10   = hdop_x10;
    s_snap.location.valid       = true;
    s_snap.sentences_parsed++;

    xSemaphoreGive(s_mutex);
}

/* =========================================================================
 * Parse a complete NMEA sentence
 * ======================================================================= */

static void parse_sentence(const char *line)
{
    if (!gnss_verify_checksum(line)) {
        if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
            s_snap.checksum_failures++;
            xSemaphoreGive(s_mutex);
        }
        ESP_LOGD(TAG, "checksum fail: %s", line);
        return;
    }

    /* Match sentence type.  We only check the first 6 characters after '$'.*/
    if (strncmp(line, "$GNRMC", 6) == 0 || strncmp(line, "$GPRMC", 6) == 0) {
        parse_rmc(line);
    } else if (strncmp(line, "$GNZDA", 6) == 0 || strncmp(line, "$GPZDA", 6) == 0) {
        parse_zda(line);
    } else if (strncmp(line, "$GNGGA", 6) == 0 || strncmp(line, "$GPGGA", 6) == 0) {
        parse_gga(line);
    }
    /* All other sentence types (GSA, GSV, VTG ...) are ignored silently.   */
}

/* =========================================================================
 * Public API
 * ======================================================================= */

void gnss_init(void)
{
    s_mutex = xSemaphoreCreateMutex();
    configASSERT(s_mutex != NULL);
    memset(&s_snap, 0, sizeof(s_snap));

    uart_config_t uart_cfg = {
        .baud_rate  = GNSS_UART_BAUD,
        .data_bits  = UART_DATA_8_BITS,
        .parity     = UART_PARITY_DISABLE,
        .stop_bits  = UART_STOP_BITS_1,
        .flow_ctrl  = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    ESP_ERROR_CHECK(uart_param_config(GNSS_UART_NUM, &uart_cfg));
    ESP_ERROR_CHECK(uart_set_pin(GNSS_UART_NUM, PIN_GNSS_TX, PIN_GNSS_RX,
                                 UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));
    ESP_ERROR_CHECK(uart_driver_install(GNSS_UART_NUM, GNSS_UART_BUF_SIZE * 2,
                                        0, 0, NULL, 0));
    ESP_LOGI(TAG, "GNSS UART%d initialised (%d baud)", GNSS_UART_NUM, GNSS_UART_BAUD);
}

bool gnss_update(void)
{
    uint8_t byte;
    bool processed = false;

    /* Drain as many bytes as are available in one call.                     */
    while (uart_read_bytes(GNSS_UART_NUM, &byte, 1, 0) == 1) {
        if (byte == '\n') {
            /* End of sentence: strip trailing CR if present.               */
            if (s_line_len > 0 && s_line_buf[s_line_len - 1] == '\r') {
                s_line_len--;
            }
            s_line_buf[s_line_len] = '\0';

            if (s_line_len > 0 && s_line_buf[0] == '$') {
                parse_sentence(s_line_buf);
                processed = true;
            }
            s_line_len = 0;
        } else {
            if (s_line_len < NMEA_BUF_SIZE - 1) {
                s_line_buf[s_line_len++] = (char)byte;
            } else {
                /* Line too long: discard and start over.                   */
                ESP_LOGW(TAG, "NMEA line overflow, discarding");
                s_line_len = 0;
            }
        }
    }
    return processed;
}

void gnss_get_snapshot(gnss_snapshot_t *out)
{
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(TASK_MAX_WAIT_MS)) == pdTRUE) {
        memcpy(out, &s_snap, sizeof(gnss_snapshot_t));
        xSemaphoreGive(s_mutex);
    }
}

/*
 * Reconstruct UTC for samples taken before the first GNSS fix.
 * Given the current uptime and the epoch at the first fix, work backwards.
 * Returns 0 if no fix has been received yet.
 */
int64_t gnss_reconstruct_epoch_ms(int64_t sample_uptime_us)
{
    if (!s_first_fix_done) return 0;
    /* elapsed_us = time between sample and first fix                        */
    int64_t delta_us = s_first_fix_uptime_us - sample_uptime_us;
    return s_first_fix_epoch_ms - (delta_us / 1000LL);
}
