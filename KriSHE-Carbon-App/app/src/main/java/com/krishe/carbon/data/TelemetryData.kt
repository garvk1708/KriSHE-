/*
 * TelemetryData.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Data classes for the BLE telemetry payload (v2 protocol) and Room entities
 * (schema version 3).
 *
 * Changes from v1:
 *  - TelemetryData: added proto, seq, deviceId, batchId, timeSource, all
 *    channel statuses, rawQdeg nullable fields, dropCount, sessionDegraded,
 *    latUdeg/lonUdeg as Long (micro-degrees, not Double), hdop, die temp.
 *  - TelemetrySample (Room entity): schema v3 with device_id, batch_id, seq,
 *    time_source, raw_qdeg nullable columns, offset_applied columns, gap flag.
 *  - Session: adds deviceId, batchId, degraded columns.
 *
 * Temperatures are stored in the database as received (raw quarter-degrees,
 * nullable).  Offsets are stored separately.  Display and CSV export apply
 * the offset at that point only.
 *
 * File: app/src/main/java/com/krishe/carbon/data/TelemetryData.kt
 */

package com.krishe.carbon.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// ─── Live telemetry parsed from BLE notification ──────────────────────────

data class TelemetryData(
    // Protocol and identity
    val proto: Int = 1,              // 1 for v1 devices, 2 for v2+
    val deviceId: String = "",
    val batchId: String = "NONE",

    // Sequence and time
    val seq: Long = 0L,
    val uptime: Long = 0L,
    val utcEpochMs: Long = 0L,       // 0 = unknown
    val timeSource: String = "NONE", // NONE | GNSS_UTC | RECONSTRUCTED
    val phoneRxTimeMs: Long = System.currentTimeMillis(), // always phone wall clock

    // State
    val state: String = "IDLE",

    // Temperatures as nullable quarter-degrees (raw_qdeg / 4 = °C).
    // null means the channel is invalid (OPEN, BUS_FAULT, etc.).
    val topRawQdeg: Int? = null,
    val midRawQdeg: Int? = null,
    val botRawQdeg: Int? = null,

    // Per-channel status strings
    val topStatus: String = "NOT_READY",
    val midStatus: String = "NOT_READY",
    val botStatus: String = "NOT_READY",

    // Rate-of-change filter applied flags
    val topFiltered: Boolean = false,
    val midFiltered: Boolean = false,
    val botFiltered: Boolean = false,

    // Rates of change (quarter-degrees per second)
    val topRate: Int = 0,
    val midRate: Int = 0,
    val botRate: Int = 0,

    // Location: micro-degrees (null if no fix)
    val latUdeg: Long? = null,
    val lonUdeg: Long? = null,
    val satellites: Int = 0,
    val hdopX10: Int = 255,

    // Diagnostics
    val dropCount: Long = 0L,
    val sessionDegraded: Boolean = false,
    val dieTempX10: Int = -9990,     // die temp * 10; -9990 = unavailable
    val envHot: Boolean = false,

    // v1 legacy fields (populated only when proto == 1)
    val topTemp: Float? = null,      // only used in legacy mode
    val midTemp: Float? = null,
    val botTemp: Float? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,

    // Firmware version string (from caps command or JSON field)
    val firmware: String = "unknown",
) {
    /** Convenience: temperature in Celsius as Double, or null. */
    fun topCelsius(): Double? = topRawQdeg?.let { it / 4.0 }
    fun midCelsius(): Double? = midRawQdeg?.let { it / 4.0 }
    fun botCelsius(): Double? = botRawQdeg?.let { it / 4.0 }

    /** Latitude as decimal degrees, or null. */
    fun latDecimal(): Double? = latUdeg?.let { it / 1_000_000.0 }
    fun lonDecimal(): Double? = lonUdeg?.let { it / 1_000_000.0 }

    /** True if data is from a v2+ device. */
    val isV2: Boolean get() = proto >= 2
}

// ─── Discovered BLE device ────────────────────────────────────────────────

data class ScannedDevice(
    val name: String,
    val address: String,
    val rssi: Int,
)

// ─── Room entities (schema version 3) ─────────────────────────────────────

/**
 * A recording session keyed by (deviceId, batchId).
 * The app creates one row per unique batchId received from the device.
 */
@Entity(
    tableName = "sessions",
    indices = [Index(value = ["deviceId", "batchId"], unique = true)]
)
data class Session(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val deviceId: String = "",
    val batchId: String = "NONE",
    val startTime: Long = System.currentTimeMillis(),
    val endTime: Long? = null,
    val sampleCount: Int = 0,
    val degraded: Boolean = false,
    val degradedReason: String = "",
    val firmwareVersion: String = "unknown",
    val appVersion: String = "",
)

/**
 * One telemetry sample.  Temperatures are nullable quarter-degrees.
 * The offset that was in effect at recording time is stored separately so
 * the raw value is always preserved.  The offset is applied only at display
 * and export.
 */
@Entity(
    tableName = "samples",
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["deviceId", "batchId", "seq"], unique = true),
    ]
)
data class TelemetrySample(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,

    // Identity
    val deviceId: String,
    val batchId: String,
    val seq: Long,                  // device sequence number (for gap detection)

    // Time
    val deviceUtcMs: Long?,         // UTC from device; null if NONE
    val timeSource: String,         // NONE | GNSS_UTC | RECONSTRUCTED
    val phoneRxTimeMs: Long,        // phone wall clock at receipt (always set)

    // State
    val state: String,

    // Temperatures: nullable quarter-degrees (raw, as received)
    val topRawQdeg: Int?,
    val midRawQdeg: Int?,
    val botRawQdeg: Int?,

    // Offsets in effect at recording time (applied only at display/export)
    val topOffsetQdeg: Int,         // = round(offset_C * 4)
    val midOffsetQdeg: Int,
    val botOffsetQdeg: Int,

    // Per-channel status
    val topStatus: String,
    val midStatus: String,
    val botStatus: String,

    // ROC filter flags
    val topFiltered: Boolean,
    val midFiltered: Boolean,
    val botFiltered: Boolean,

    // Location (micro-degrees; null if no fix)
    val latUdeg: Long?,
    val lonUdeg: Long?,
    val satellites: Int,

    // Diagnostics
    val dropCount: Long,
    val sessionDegraded: Boolean,
    val uptime: Long,

    // Gap detection: true when seq is not contiguous with the previous sample
    val isGap: Boolean = false,
    val missingSampleCount: Int = 0,  // estimated number of missing samples
)
