/*
 * KrisheSettings.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * User settings, network configurations, and calibration offset management.
 * Enforces the [-10.0°C, +10.0°C] calibration offset limits in a single place
 * and maintains an append-only audit trail of offset changes.
 *
 * File: app/src/main/java/com/krishe/carbon/data/KrisheSettings.kt
 */

package com.krishe.carbon.data

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.*

class KrisheSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("krishe_carbon_settings", Context.MODE_PRIVATE)

    companion object {
        const val KEY_CONNECTION_MODE = "connection_mode" // "BLE" or "WIFI"
        const val KEY_API_URL = "api_url"
        const val KEY_AP_SSID = "ap_ssid"
        const val KEY_AP_PASS = "ap_pass"
        const val KEY_POLL_INTERVAL_MS = "poll_interval_ms"
        const val KEY_TEMP_UNIT = "temp_unit" // "C" or "F" (display only)
        const val KEY_AUTO_RECORD_ON_CONNECT = "auto_record_on_connect"
        const val KEY_AUTO_RECORD_ON_HEATING = "auto_record_on_heating"
        const val KEY_ALERT_ACTIVE_STATE = "alert_active_state"
        const val KEY_ALERT_COOLDOWN_STATE = "alert_cooldown_state"
        const val KEY_VIBRATION_ENABLED = "vibration_enabled"
        const val KEY_HIGH_TEMP_ALERT = "high_temp_alert"
        const val KEY_TOP_OFFSET = "top_offset"
        const val KEY_MID_OFFSET = "mid_offset"
        const val KEY_BOT_OFFSET = "bot_offset"
        const val KEY_OFFSET_AUDIT_LOG = "offset_audit_log"

        const val DEFAULT_API_URL = "http://192.168.4.1/api/status"
        const val DEFAULT_AP_SSID = "KriSHE_Carbon_AP"
        const val DEFAULT_AP_PASS = "krishecarbon"
        const val DEFAULT_POLL_INTERVAL_MS = 1000L
        const val DEFAULT_TEMP_UNIT = "C"
        const val DEFAULT_AUTO_RECORD = false
        const val DEFAULT_AUTO_RECORD_ON_HEATING = false

        const val MIN_OFFSET_C = -10.0f
        const val MAX_OFFSET_C = 10.0f

        /** Enforces the +/- 10.0°C calibration offset limit in a single place */
        fun clampOffset(value: Float): Float {
            return value.coerceIn(MIN_OFFSET_C, MAX_OFFSET_C)
        }
    }

    var autoRecordOnConnect: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECORD_ON_CONNECT, DEFAULT_AUTO_RECORD)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RECORD_ON_CONNECT, value).apply()

    var autoRecordOnHeating: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RECORD_ON_HEATING, DEFAULT_AUTO_RECORD_ON_HEATING)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RECORD_ON_HEATING, value).apply()

    var connectionMode: String
        get() = prefs.getString(KEY_CONNECTION_MODE, "BLE") ?: "BLE"
        set(value) = prefs.edit().putString(KEY_CONNECTION_MODE, value).apply()

    var apiUrl: String
        get() = prefs.getString(KEY_API_URL, DEFAULT_API_URL) ?: DEFAULT_API_URL
        set(value) = prefs.edit().putString(KEY_API_URL, value.trim()).apply()

    var apSsid: String
        get() = prefs.getString(KEY_AP_SSID, DEFAULT_AP_SSID) ?: DEFAULT_AP_SSID
        set(value) = prefs.edit().putString(KEY_AP_SSID, value.trim()).apply()

    var apPass: String
        get() = prefs.getString(KEY_AP_PASS, DEFAULT_AP_PASS) ?: DEFAULT_AP_PASS
        set(value) = prefs.edit().putString(KEY_AP_PASS, value).apply()

    var pollIntervalMs: Long
        get() = prefs.getLong(KEY_POLL_INTERVAL_MS, DEFAULT_POLL_INTERVAL_MS)
        set(value) = prefs.edit().putLong(KEY_POLL_INTERVAL_MS, value).apply()

    var tempUnit: String
        get() = prefs.getString(KEY_TEMP_UNIT, DEFAULT_TEMP_UNIT) ?: DEFAULT_TEMP_UNIT
        set(value) = prefs.edit().putString(KEY_TEMP_UNIT, value).apply()

    var alertOnActiveState: Boolean
        get() = prefs.getBoolean(KEY_ALERT_ACTIVE_STATE, true)
        set(value) = prefs.edit().putBoolean(KEY_ALERT_ACTIVE_STATE, value).apply()

    var alertOnCooldownState: Boolean
        get() = prefs.getBoolean(KEY_ALERT_COOLDOWN_STATE, true)
        set(value) = prefs.edit().putBoolean(KEY_ALERT_COOLDOWN_STATE, value).apply()

    var vibrationEnabled: Boolean
        get() = prefs.getBoolean(KEY_VIBRATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_VIBRATION_ENABLED, value).apply()

    var highTempAlertThreshold: Float
        get() = prefs.getFloat(KEY_HIGH_TEMP_ALERT, 350.0f)
        set(value) = prefs.edit().putFloat(KEY_HIGH_TEMP_ALERT, value).apply()

    // ─── Offsets with Clamping and Audit Trail ─────────────────────────────────

    var topOffset: Float
        get() = prefs.getFloat(KEY_TOP_OFFSET, 0.0f)
        set(value) {
            val clamped = clampOffset(value)
            val prev = topOffset
            if (clamped != prev) {
                recordOffsetAudit("TOP", prev, clamped)
                prefs.edit().putFloat(KEY_TOP_OFFSET, clamped).apply()
            }
        }

    var midOffset: Float
        get() = prefs.getFloat(KEY_MID_OFFSET, 0.0f)
        set(value) {
            val clamped = clampOffset(value)
            val prev = midOffset
            if (clamped != prev) {
                recordOffsetAudit("MID", prev, clamped)
                prefs.edit().putFloat(KEY_MID_OFFSET, clamped).apply()
            }
        }

    var botOffset: Float
        get() = prefs.getFloat(KEY_BOT_OFFSET, 0.0f)
        set(value) {
            val clamped = clampOffset(value)
            val prev = botOffset
            if (clamped != prev) {
                recordOffsetAudit("BOT", prev, clamped)
                prefs.edit().putFloat(KEY_BOT_OFFSET, clamped).apply()
            }
        }

    val offsetAuditLog: String
        get() = prefs.getString(KEY_OFFSET_AUDIT_LOG, "") ?: ""

    private fun recordOffsetAudit(probe: String, oldVal: Float, newVal: Float) {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val entry = "[${dateFormat.format(Date())}] $probe: ${"%.2f".format(oldVal)}°C -> ${"%.2f".format(newVal)}°C\n"
        val existing = offsetAuditLog
        // Keep up to 50 latest entries
        val updated = (existing + entry).lines().takeLast(50).joinToString("\n")
        prefs.edit().putString(KEY_OFFSET_AUDIT_LOG, updated).apply()
    }

    fun resetToDefaults() {
        prefs.edit().clear().apply()
    }
}
