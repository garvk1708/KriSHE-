/*
 * TelemetryJsonTest.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Unit tests for BLE/Wi-Fi telemetry JSON parsing.
 * Uses fixed VECTOR values defined by Protocol v2 specification.
 *
 * File: app/src/test/java/com/krishe/carbon/TelemetryJsonTest.kt
 */

package com.krishe.carbon

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TelemetryJsonTest {

    /**
     * VECTOR: Standard Protocol v2 telemetry packet with valid readings.
     * Temperatures: Top=1000 qdeg (250.00°C), Mid=800 qdeg (200.00°C), Bot=600 qdeg (150.00°C).
     * Coordinates: 12.971600°N, 77.594600°E (12971600, 77594600 udeg).
     */
    @Test
    fun testV2JsonParsing_ValidPayload_VECTOR() {
        val jsonStr = """
            {
                "proto": 2,
                "device_id": "KRISHE-NODE-01",
                "batch_id": "BATCH-2026-001",
                "seq": 42,
                "up": 3600,
                "utc_ms": 1776510000000,
                "time_src": "GNSS_UTC",
                "state": "ACTIVE",
                "top_qdeg": 1000,
                "mid_qdeg": 800,
                "bot_qdeg": 600,
                "top_st": "OK",
                "mid_st": "OK",
                "bot_st": "OK",
                "top_filt": 0,
                "mid_filt": 0,
                "bot_filt": 0,
                "top_rate": 2,
                "mid_rate": 1,
                "bot_rate": 0,
                "lat_udeg": 12971600,
                "lon_udeg": 77594600,
                "sat": 9,
                "hdop": 12,
                "drop": 0,
                "degraded": 0,
                "fw": "2.0.0"
            }
        """.trimIndent()

        val json = JSONObject(jsonStr)
        assertEquals(2, json.getInt("proto"))
        assertEquals("KRISHE-NODE-01", json.getString("device_id"))
        assertEquals("BATCH-2026-001", json.getString("batch_id"))
        assertEquals(42L, json.getLong("seq"))
        assertEquals("ACTIVE", json.getString("state"))

        // Temperatures in quarter-degrees
        assertEquals(1000, json.getInt("top_qdeg"))
        assertEquals(250.0, json.getInt("top_qdeg") / 4.0, 0.001)
        assertEquals(200.0, json.getInt("mid_qdeg") / 4.0, 0.001)
        assertEquals(150.0, json.getInt("bot_qdeg") / 4.0, 0.001)

        // Coordinates in micro-degrees
        assertEquals(12971600L, json.getLong("lat_udeg"))
        assertEquals(77594600L, json.getLong("lon_udeg"))
        assertEquals(12.9716, json.getLong("lat_udeg") / 1_000_000.0, 0.000001)
        assertEquals(77.5946, json.getLong("lon_udeg") / 1_000_000.0, 0.000001)
    }

    /**
     * VECTOR: Protocol v2 packet with an OPEN / FAULT thermocouple.
     * Null quarter-degrees must be safely parsed as null without crashing or defaulting to 0.
     */
    @Test
    fun testV2JsonParsing_OpenProbeNullHandling_VECTOR() {
        val jsonStr = """
            {
                "proto": 2,
                "device_id": "KRISHE-NODE-01",
                "batch_id": "BATCH-2026-001",
                "seq": 43,
                "up": 3601,
                "utc_ms": 0,
                "time_src": "NONE",
                "state": "ACTIVE",
                "top_qdeg": null,
                "mid_qdeg": 804,
                "bot_qdeg": null,
                "top_st": "OPEN",
                "mid_st": "OK",
                "bot_st": "FAULT",
                "lat_udeg": null,
                "lon_udeg": null,
                "sat": 0,
                "degraded": 1,
                "fw": "2.0.0"
            }
        """.trimIndent()

        val json = JSONObject(jsonStr)
        assertTrue(json.isNull("top_qdeg"))
        assertFalse(json.isNull("mid_qdeg"))
        assertTrue(json.isNull("bot_qdeg"))
        assertEquals("OPEN", json.getString("top_st"))
        assertEquals("FAULT", json.getString("bot_st"))
        assertEquals(1, json.getInt("degraded"))
    }

    /**
     * VECTOR: Compact Protocol v2 format directly emitted by the ESP32-S3 firmware.
     */
    @Test
    fun testV2JsonParsing_CompactFirmwareFormat_VECTOR() {
        val jsonStr = """
            {"proto":2,"did":"5473B0","bid":"5473B0-671271D8-0001","seq":42,"up":120,"utc":1776510000000,"ts":"GNSS_UTC","st":"ACTIVE","top":1000,"top_s":"OK","top_f":0,"mid":800,"mid_s":"OK","mid_f":0,"bot":null,"bot_s":"OPEN","bot_f":0,"drp":0,"dg":0,"lat":12971600,"lon":77594600,"sat":8,"die":325,"hot":0}
        """.trimIndent()

        val json = JSONObject(jsonStr)
        assertEquals(2, json.getInt("proto"))
        assertEquals("5473B0", json.getString("did"))
        assertEquals("5473B0-671271D8-0001", json.getString("bid"))
        assertEquals(42L, json.getLong("seq"))
        assertEquals("ACTIVE", json.getString("st"))
        assertEquals(1000, json.getInt("top"))
        assertEquals(800, json.getInt("mid"))
        assertTrue(json.isNull("bot"))
        assertEquals("OK", json.getString("top_s"))
        assertEquals("OPEN", json.getString("bot_s"))
        assertEquals(12971600L, json.getLong("lat"))
        assertEquals(77594600L, json.getLong("lon"))
        assertEquals(325, json.getInt("die"))
    }
}

