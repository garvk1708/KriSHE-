/*
 * IBleManager.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Common interface for BLE hardware manager and offline replay manager.
 * Allows decoupling BLE hardware operations from UI and test harnesses.
 *
 * File: app/src/main/java/com/krishe/carbon/ble/IBleManager.kt
 */

package com.krishe.carbon.ble

import com.krishe.carbon.data.ScannedDevice
import com.krishe.carbon.data.TelemetryData

enum class BleConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCOVERING_SERVICES,
    REQUESTING_MTU,
    ENABLING_NOTIFICATIONS,
    READY,
    RETRYING,
    DISCONNECTING
}

interface IBleManager {
    var onDeviceFound: ((ScannedDevice) -> Unit)?
    var onTelemetryReceived: ((TelemetryData) -> Unit)?
    var onHistoryRecordReceived: ((TelemetryData) -> Unit)?
    var onConnectionStateChanged: ((Boolean) -> Unit)?
    var onConnectionStateDetailChanged: ((BleConnectionState) -> Unit)?
    var onScanFinished: (() -> Unit)?
    var onStaleStateChanged: ((Boolean) -> Unit)?
    var onProtocolError: ((String) -> Unit)?

    val isConnected: Boolean
    val isStale: Boolean
    val connectionState: BleConnectionState
    val lastPacketTimestamp: Long
    val lastTelemetry: TelemetryData?

    fun startScan()
    fun stopScan()
    fun connect(address: String)
    fun disconnect()
    fun sendCommand(commandJson: String)
    fun destroy()
}
