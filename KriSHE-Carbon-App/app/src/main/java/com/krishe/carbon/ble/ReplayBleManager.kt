/*
 * ReplayBleManager.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Test and audit implementation of IBleManager.
 * Replays ONLY real recorded payloads captured from actual physical hardware.
 * Strict rule: No synthetic or generated data. If no recording is supplied,
 * reports BLOCKED: NEEDS REAL RECORDING.
 *
 * File: app/src/main/java/com/krishe/carbon/ble/ReplayBleManager.kt
 */

package com.krishe.carbon.ble

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.krishe.carbon.data.ScannedDevice
import com.krishe.carbon.data.TelemetryData
import org.json.JSONObject

class ReplayBleManager(
    private val recordedPayloads: List<String> = emptyList(),
    private val playbackIntervalMs: Long = 1000L
) : IBleManager {

    companion object {
        private const val TAG = "ReplayBleManager"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var playbackIndex = 0
    private var isPlaying = false

    override var onDeviceFound: ((ScannedDevice) -> Unit)? = null
    override var onTelemetryReceived: ((TelemetryData) -> Unit)? = null
    override var onHistoryRecordReceived: ((TelemetryData) -> Unit)? = null
    override var onConnectionStateChanged: ((Boolean) -> Unit)? = null
    override var onConnectionStateDetailChanged: ((BleConnectionState) -> Unit)? = null
    override var onScanFinished: (() -> Unit)? = null
    override var onStaleStateChanged: ((Boolean) -> Unit)? = null
    override var onProtocolError: ((String) -> Unit)? = null

    override var connectionState: BleConnectionState = BleConnectionState.DISCONNECTED
        private set

    override val isConnected: Boolean
        get() = connectionState == BleConnectionState.READY

    override val isStale: Boolean
        get() = false

    override var lastPacketTimestamp: Long = 0L
        private set

    override var lastTelemetry: TelemetryData? = null
        private set

    private val replayRunnable = object : Runnable {
        override fun run() {
            if (!isPlaying || recordedPayloads.isEmpty()) return

            if (playbackIndex >= recordedPayloads.size) {
                Log.i(TAG, "Replay playback complete (${recordedPayloads.size} frames)")
                disconnect()
                return
            }

            val payloadStr = recordedPayloads[playbackIndex]
            playbackIndex++

            try {
                val json = JSONObject(payloadStr)
                val topQdeg = if (json.has("top_qdeg") && !json.isNull("top_qdeg")) json.getInt("top_qdeg") else null
                val midQdeg = if (json.has("mid_qdeg") && !json.isNull("mid_qdeg")) json.getInt("mid_qdeg") else null
                val botQdeg = if (json.has("bot_qdeg") && !json.isNull("bot_qdeg")) json.getInt("bot_qdeg") else null

                val latUdeg = if (json.has("lat_udeg") && !json.isNull("lat_udeg")) json.getLong("lat_udeg") else null
                val lonUdeg = if (json.has("lon_udeg") && !json.isNull("lon_udeg")) json.getLong("lon_udeg") else null

                val data = TelemetryData(
                    proto = json.optInt("proto", 2),
                    deviceId = json.optString("device_id", "REPLAY_NODE"),
                    batchId = json.optString("batch_id", "REPLAY"),
                    seq = json.optLong("seq", playbackIndex.toLong()),
                    uptime = json.optLong("up", 0L),
                    utcEpochMs = json.optLong("utc_ms", 0L),
                    timeSource = json.optString("time_src", "RECONSTRUCTED"),
                    phoneRxTimeMs = System.currentTimeMillis(),
                    state = json.optString("state", "ACTIVE"),
                    topRawQdeg = topQdeg,
                    midRawQdeg = midQdeg,
                    botRawQdeg = botQdeg,
                    topStatus = json.optString("top_st", "OK"),
                    midStatus = json.optString("mid_st", "OK"),
                    botStatus = json.optString("bot_st", "OK"),
                    topFiltered = json.optInt("top_filt", 0) == 1,
                    midFiltered = json.optInt("mid_filt", 0) == 1,
                    botFiltered = json.optInt("bot_filt", 0) == 1,
                    topRate = json.optInt("top_rate", 0),
                    midRate = json.optInt("mid_rate", 0),
                    botRate = json.optInt("bot_rate", 0),
                    latUdeg = latUdeg,
                    lonUdeg = lonUdeg,
                    satellites = json.optInt("sat", 0),
                    dropCount = json.optLong("drop", 0L),
                    sessionDegraded = json.optInt("degraded", 0) == 1,
                    firmware = json.optString("fw", "2.0.0")
                )

                lastPacketTimestamp = System.currentTimeMillis()
                lastTelemetry = data
                onTelemetryReceived?.invoke(data)
            } catch (e: Exception) {
                Log.e(TAG, "Error in replay frame #$playbackIndex: ${e.message}")
            }

            handler.postDelayed(this, playbackIntervalMs)
        }
    }

    override fun startScan() {
        if (recordedPayloads.isEmpty()) {
            Log.w(TAG, "BLOCKED: NEEDS REAL RECORDING - No recorded payloads loaded for replay.")
            onScanFinished?.invoke()
            return
        }

        onDeviceFound?.invoke(
            ScannedDevice(
                name = "KriSHE-Replay-Node",
                address = "AA:BB:CC:DD:EE:FF",
                rssi = -42
            )
        )
        onScanFinished?.invoke()
    }

    override fun stopScan() {
        onScanFinished?.invoke()
    }

    override fun connect(address: String) {
        if (recordedPayloads.isEmpty()) {
            Log.e(TAG, "BLOCKED: NEEDS REAL RECORDING. ReplayBleManager cannot connect without real captured packets.")
            onProtocolError?.invoke("BLOCKED: NEEDS REAL RECORDING - Attach real serial log or BLE recording")
            return
        }

        connectionState = BleConnectionState.READY
        isPlaying = true
        playbackIndex = 0
        onConnectionStateChanged?.invoke(true)
        onConnectionStateDetailChanged?.invoke(BleConnectionState.READY)

        handler.post(replayRunnable)
    }

    override fun disconnect() {
        isPlaying = false
        handler.removeCallbacks(replayRunnable)
        connectionState = BleConnectionState.DISCONNECTED
        onConnectionStateChanged?.invoke(false)
        onConnectionStateDetailChanged?.invoke(BleConnectionState.DISCONNECTED)
    }

    override fun sendCommand(commandJson: String) {
        Log.i(TAG, "Replay node received command (no-op): $commandJson")
    }

    override fun destroy() {
        disconnect()
    }
}
