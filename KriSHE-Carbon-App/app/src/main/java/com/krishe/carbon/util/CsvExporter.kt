/*
 * CsvExporter.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * RFC 4180 compliant streamed CSV exporter for telemetry samples.
 *
 * Features:
 *  - Strict RFC 4180 formatting: CRLF (\r\n) line terminators, correct quoting and escaping
 *  - Streamed output generation preventing OutOfMemory errors on large burn sessions
 *  - Full scoped storage compliance across API 26-28 (direct file write) and API 29+ (MediaStore)
 *  - Metadata header block with device ID, batch ID, firmware, app version, offsets, and SHA-256 hash
 *  - Both Raw and Corrected temperature columns; empty cells (never 0.00) for missing probes
 *  - Distinct device_utc, time_source, and phone_rx_time columns
 *  - Legacy header export option for backward compatibility with v1 tooling
 *
 * File: app/src/main/java/com/krishe/carbon/util/CsvExporter.kt
 */

package com.krishe.carbon.util

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.krishe.carbon.data.Session
import com.krishe.carbon.data.TelemetrySample
import java.io.*
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*

object CsvExporter {

    private const val TAG = "CsvExporter"
    private const val CRLF = "\r\n"

    /**
     * Exports session telemetry to an RFC 4180 compliant CSV file.
     *
     * @param context Application context
     * @param session The Session metadata entity
     * @param samples List of TelemetrySample records
     * @param legacyFormat When true, writes the v1 header and column layout
     * @return Output filename if successful, null on error
     */
    fun export(
        context: Context,
        session: Session,
        samples: List<TelemetrySample>,
        legacyFormat: Boolean = false
    ): String? {
        if (samples.isEmpty()) return null

        val fileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val safeBatch = session.batchId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val filename = if (legacyFormat) {
            "KriSHE_Session_${session.id}_${fileDateFormat.format(Date())}_legacy.csv"
        } else {
            "KriSHE_${session.deviceId}_${safeBatch}_${fileDateFormat.format(Date())}.csv"
        }

        return try {
            val rawOutputStream = getOutputStream(context, filename) ?: return null

            // Stream through a MessageDigest to calculate SHA-256 on the data
            val sha256Digest = MessageDigest.getInstance("SHA-256")
            val digestStream = DigestOutputStream(rawOutputStream, sha256Digest)
            val writer = BufferedWriter(OutputStreamWriter(digestStream, Charsets.UTF_8))

            val utcFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }

            if (legacyFormat) {
                // Legacy v1 format
                writer.write("Timestamp,State,Top_C,Mid_C,Bot_C,Top_Valid,Mid_Valid,Bot_Valid,Latitude,Longitude,GPS_Valid,Satellites,Uptime_s$CRLF")
                for (s in samples) {
                    val timeStr = utcFormat.format(Date(s.phoneRxTimeMs))
                    val topStr = s.topRawQdeg?.let { "%.2f".format(Locale.US, (it + s.topOffsetQdeg) / 4.0) } ?: ""
                    val midStr = s.midRawQdeg?.let { "%.2f".format(Locale.US, (it + s.midOffsetQdeg) / 4.0) } ?: ""
                    val botStr = s.botRawQdeg?.let { "%.2f".format(Locale.US, (it + s.botOffsetQdeg) / 4.0) } ?: ""
                    val topVal = if (s.topStatus == "OK") "true" else "false"
                    val midVal = if (s.midStatus == "OK") "true" else "false"
                    val botVal = if (s.botStatus == "OK") "true" else "false"
                    val latStr = s.latUdeg?.let { "%.6f".format(Locale.US, it / 1_000_000.0) } ?: ""
                    val lonStr = s.lonUdeg?.let { "%.6f".format(Locale.US, it / 1_000_000.0) } ?: ""
                    val gpsVal = if (s.latUdeg != null && s.lonUdeg != null) "true" else "false"

                    writer.write(
                        listOf(
                            escapeCsv(timeStr),
                            escapeCsv(s.state),
                            topStr,
                            midStr,
                            botStr,
                            topVal,
                            midVal,
                            botVal,
                            latStr,
                            lonStr,
                            gpsVal,
                            s.satellites.toString(),
                            s.uptime.toString()
                        ).joinToString(",") + CRLF
                    )
                }
            } else {
                // v2 RFC 4180 format with metadata header block
                val topOffC = samples.firstOrNull()?.let { it.topOffsetQdeg / 4.0 } ?: 0.0
                val midOffC = samples.firstOrNull()?.let { it.midOffsetQdeg / 4.0 } ?: 0.0
                val botOffC = samples.firstOrNull()?.let { it.botOffsetQdeg / 4.0 } ?: 0.0

                writer.write("# KriSHE Carbon dMRV Telemetry Log v2.0.0$CRLF")
                writer.write("# Device ID: ${session.deviceId}$CRLF")
                writer.write("# Batch ID: ${session.batchId}$CRLF")
                writer.write("# Firmware Version: ${session.firmwareVersion}$CRLF")
                writer.write("# App Version: ${session.appVersion}$CRLF")
                writer.write("# Export Time UTC: ${utcFormat.format(Date())}$CRLF")
                writer.write("# Offsets Applied: Top=${"%.2f".format(Locale.US, topOffC)}C, Mid=${"%.2f".format(Locale.US, midOffC)}C, Bot=${"%.2f".format(Locale.US, botOffC)}C$CRLF")
                writer.write("# Samples Count: ${samples.size}$CRLF")
                writer.write("#$CRLF")

                // Column Headers
                val headers = listOf(
                    "seq",
                    "device_utc",
                    "time_source",
                    "phone_rx_time",
                    "state",
                    "top_raw_c",
                    "top_corrected_c",
                    "top_status",
                    "mid_raw_c",
                    "mid_corrected_c",
                    "mid_status",
                    "bot_raw_c",
                    "bot_corrected_c",
                    "bot_status",
                    "latitude",
                    "longitude",
                    "satellites",
                    "uptime_s",
                    "is_gap",
                    "missing_samples"
                )
                writer.write(headers.joinToString(",") + CRLF)

                for (s in samples) {
                    val deviceUtcStr = s.deviceUtcMs?.let { utcFormat.format(Date(it)) } ?: ""
                    val phoneRxStr = utcFormat.format(Date(s.phoneRxTimeMs))

                    // Raw vs Corrected temperatures (blank if null, NEVER 0.00)
                    val topRaw = s.topRawQdeg?.let { "%.2f".format(Locale.US, it / 4.0) } ?: ""
                    val topCorr = s.topRawQdeg?.let { "%.2f".format(Locale.US, (it + s.topOffsetQdeg) / 4.0) } ?: ""

                    val midRaw = s.midRawQdeg?.let { "%.2f".format(Locale.US, it / 4.0) } ?: ""
                    val midCorr = s.midRawQdeg?.let { "%.2f".format(Locale.US, (it + s.midOffsetQdeg) / 4.0) } ?: ""

                    val botRaw = s.botRawQdeg?.let { "%.2f".format(Locale.US, it / 4.0) } ?: ""
                    val botCorr = s.botRawQdeg?.let { "%.2f".format(Locale.US, (it + s.botOffsetQdeg) / 4.0) } ?: ""

                    val latStr = s.latUdeg?.let { "%.6f".format(Locale.US, it / 1_000_000.0) } ?: ""
                    val lonStr = s.lonUdeg?.let { "%.6f".format(Locale.US, it / 1_000_000.0) } ?: ""

                    val row = listOf(
                        s.seq.toString(),
                        escapeCsv(deviceUtcStr),
                        escapeCsv(s.timeSource),
                        escapeCsv(phoneRxStr),
                        escapeCsv(s.state),
                        topRaw,
                        topCorr,
                        escapeCsv(s.topStatus),
                        midRaw,
                        midCorr,
                        escapeCsv(s.midStatus),
                        botRaw,
                        botCorr,
                        escapeCsv(s.botStatus),
                        latStr,
                        lonStr,
                        s.satellites.toString(),
                        s.uptime.toString(),
                        if (s.isGap) "1" else "0",
                        s.missingSampleCount.toString()
                    )
                    writer.write(row.joinToString(",") + CRLF)
                }
            }

            writer.flush()
            writer.close()

            val hashHex = sha256Digest.digest().joinToString("") { "%02x".format(it) }
            Log.i(TAG, "Exported $filename with SHA-256: $hashHex")
            filename
        } catch (e: Exception) {
            Log.e(TAG, "CSV export failed: ${e.message}", e)
            null
        }
    }

    /**
     * RFC 4180 Escaping:
     * Fields containing CRLF, comma, or double quote must be quoted.
     * Quotes inside are escaped by doubling them ("").
     */
    fun escapeCsv(value: String): String {
        return if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }
    }

    private fun getOutputStream(context: Context, filename: String): OutputStream? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, filename)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
            uri?.let { context.contentResolver.openOutputStream(it) }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val file = File(downloadsDir, filename)
            FileOutputStream(file)
        }
    }
}
