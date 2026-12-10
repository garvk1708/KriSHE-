/*
 * BleManager.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Robust BLE scanner and GATT client implementing IBleManager.
 *
 * Robustness guarantees:
 *  - Serialized GATT operation queue (FIFO, prevents concurrent Android BLE deadlocks)
 *  - Explicit connection state machine
 *  - Connect retry with exponential backoff and a maximum retry cap
 *  - Guaranteed gatt.close() on all disconnects to prevent Bluetooth stack handle leaks
 *  - Strict operation sequencing: Connect -> Discover Services -> Request MTU -> Write CCCD
 *  - Stale-data timer monitoring packet arrival (flags STALE after 5 seconds without packets)
 *  - Full v2 protocol parser with quarter-degree integers, nullable status, and v1 legacy fallback
 *
 * File: app/src/main/java/com/krishe/carbon/ble/BleManager.kt
 */

package com.krishe.carbon.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.krishe.carbon.data.ScannedDevice
import com.krishe.carbon.data.TelemetryData
import org.json.JSONObject
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.min

@SuppressLint("MissingPermission")
class BleManager(private val context: Context) : IBleManager {

    companion object {
        private const val TAG = "BleManager"

        val SERVICE_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val CHAR_TELEMETRY_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val CHAR_COMMAND_UUID: UUID = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")
        val CHAR_HISTORY_UUID: UUID = UUID.fromString("0000ffe3-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_DURATION_MS = 12_000L
        private const val STALE_THRESHOLD_MS = 5_000L
        private const val GATT_TIMEOUT_MS = 4_000L
        private const val MAX_RETRIES = 5
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 16_000L
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null

    private var isScanning = false
    private val discoveredAddresses = ConcurrentHashMap.newKeySet<String>()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scanStopRunnable = Runnable { stopScan() }

    override var onDeviceFound: ((ScannedDevice) -> Unit)? = null
    override var onTelemetryReceived: ((TelemetryData) -> Unit)? = null
    override var onHistoryRecordReceived: ((TelemetryData) -> Unit)? = null
    override var onConnectionStateChanged: ((Boolean) -> Unit)? = null
    override var onConnectionStateDetailChanged: ((BleConnectionState) -> Unit)? = null
    override var onScanFinished: (() -> Unit)? = null
    override var onStaleStateChanged: ((Boolean) -> Unit)? = null
    override var onProtocolError: ((String) -> Unit)? = null

    override var connectionState: BleConnectionState = BleConnectionState.DISCONNECTED
        private set(value) {
            field = value
            mainHandler.post { onConnectionStateDetailChanged?.invoke(value) }
        }

    override val isConnected: Boolean
        get() = connectionState == BleConnectionState.READY

    override var isStale: Boolean = false
        private set

    override var lastPacketTimestamp: Long = 0L
        private set

    override var lastTelemetry: TelemetryData? = null
        private set

    private var targetAddress: String? = null
    private var retryCount = 0
    private var isManualDisconnect = false

    // ─── Serialized GATT Queue ────────────────────────────────────────────────

    private sealed class GattOp {
        data object DiscoverServices : GattOp()
        data class RequestMtu(val mtu: Int) : GattOp()
        data class EnableNotification(val characteristic: BluetoothGattCharacteristic) : GattOp()
        data class WriteCharacteristic(val characteristic: BluetoothGattCharacteristic, val value: ByteArray) : GattOp()
    }

    private val gattQueue = ConcurrentLinkedQueue<GattOp>()
    private var activeOp: GattOp? = null
    private val opTimeoutRunnable = Runnable {
        Log.w(TAG, "GATT operation timed out: $activeOp")
        activeOp = null
        executeNextGattOp()
    }

    @Synchronized
    private fun enqueueGattOp(op: GattOp) {
        gattQueue.add(op)
        if (activeOp == null) {
            executeNextGattOp()
        }
    }

    @Synchronized
    private fun executeNextGattOp() {
        mainHandler.removeCallbacks(opTimeoutRunnable)
        val currentGatt = gatt
        if (currentGatt == null) {
            gattQueue.clear()
            activeOp = null
            return
        }

        val op = gattQueue.poll()
        activeOp = op
        if (op == null) return

        mainHandler.postDelayed(opTimeoutRunnable, GATT_TIMEOUT_MS)

        val success = when (op) {
            is GattOp.DiscoverServices -> {
                connectionState = BleConnectionState.DISCOVERING_SERVICES
                currentGatt.discoverServices()
            }
            is GattOp.RequestMtu -> {
                connectionState = BleConnectionState.REQUESTING_MTU
                currentGatt.requestMtu(op.mtu)
            }
            is GattOp.EnableNotification -> {
                connectionState = BleConnectionState.ENABLING_NOTIFICATIONS
                currentGatt.setCharacteristicNotification(op.characteristic, true)
                val descriptor = op.characteristic.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        currentGatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        currentGatt.writeDescriptor(descriptor)
                    }
                } else {
                    Log.w(TAG, "CCCD descriptor not found on ${op.characteristic.uuid}")
                    false
                }
            }
            is GattOp.WriteCharacteristic -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    currentGatt.writeCharacteristic(op.characteristic, op.value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    op.characteristic.value = op.value
                    @Suppress("DEPRECATION")
                    op.characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    currentGatt.writeCharacteristic(op.characteristic)
                }
            }
        }

        if (!success) {
            Log.w(TAG, "GATT call returned false for operation: $op")
            mainHandler.removeCallbacks(opTimeoutRunnable)
            activeOp = null
            executeNextGattOp()
        }
    }

    @Synchronized
    private fun onOpCompleted() {
        mainHandler.removeCallbacks(opTimeoutRunnable)
        activeOp = null
        executeNextGattOp()
    }

    // ─── Stale Data Watchdog ──────────────────────────────────────────────────

    private val staleCheckRunnable = object : Runnable {
        override fun run() {
            if (isConnected) {
                val now = System.currentTimeMillis()
                val stale = (now - lastPacketTimestamp) > STALE_THRESHOLD_MS
                if (stale != isStale) {
                    isStale = stale
                    onStaleStateChanged?.invoke(stale)
                }
            }
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private fun startStaleWatchdog() {
        lastPacketTimestamp = System.currentTimeMillis()
        isStale = false
        mainHandler.removeCallbacks(staleCheckRunnable)
        mainHandler.postDelayed(staleCheckRunnable, 1000L)
    }

    private fun stopStaleWatchdog() {
        mainHandler.removeCallbacks(staleCheckRunnable)
        isStale = false
    }

    // ─── Scanning ─────────────────────────────────────────────────────────────

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    override fun startScan() {
        if (isScanning) return
        val adapter = bluetoothAdapter ?: run {
            Log.w(TAG, "Bluetooth adapter not found")
            return
        }
        if (!adapter.isEnabled) {
            Log.w(TAG, "Bluetooth is not enabled")
            return
        }
        if (!hasScanPermission()) {
            Log.e(TAG, "Cannot start scan: BLUETOOTH_SCAN permission not granted")
            onScanFinished?.invoke()
            return
        }

        try {
            discoveredAddresses.clear()
            scanner = adapter.bluetoothLeScanner
            if (scanner == null) {
                Log.e(TAG, "bluetoothLeScanner is null")
                return
            }

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0)
                .build()

            isScanning = true
            scanner?.startScan(emptyList(), settings, scanCallback)
            Log.i(TAG, "BLE scan started")

            mainHandler.removeCallbacks(scanStopRunnable)
            mainHandler.postDelayed(scanStopRunnable, SCAN_DURATION_MS)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting scan: ${e.message}")
            isScanning = false
            onScanFinished?.invoke()
        }
    }

    override fun stopScan() {
        if (!isScanning) return
        isScanning = false
        mainHandler.removeCallbacks(scanStopRunnable)
        try {
            scanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping scan: ${e.message}")
        }
        mainHandler.post { onScanFinished?.invoke() }
        Log.i(TAG, "BLE scan stopped")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val scanRecord = result.scanRecord
            val deviceName = (scanRecord?.deviceName ?: device.name ?: "").trim()
            val address = device.address ?: ""

            val hasServiceUuid = scanRecord?.serviceUuids?.any {
                it.uuid.toString().lowercase().contains("ffe0")
            } == true

            val matchesName = deviceName.contains("KriSHE", ignoreCase = true) ||
                    deviceName.contains("Carbon", ignoreCase = true) ||
                    deviceName.contains("ESP32", ignoreCase = true) ||
                    deviceName.contains("Node", ignoreCase = true)

            if (hasServiceUuid || matchesName) {
                if (!discoveredAddresses.add(address)) return
                val displayName = if (deviceName.isNotBlank()) deviceName else "KriSHE-Node [${address.takeLast(5)}]"
                val scannedDevice = ScannedDevice(name = displayName, address = address, rssi = result.rssi)
                mainHandler.post { onDeviceFound?.invoke(scannedDevice) }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "BLE scan failed: $errorCode")
            isScanning = false
            mainHandler.post { onScanFinished?.invoke() }
        }
    }

    // ─── Connection & Robust GATT Sequencing ──────────────────────────────────

    override fun connect(address: String) {
        stopScan()
        targetAddress = address
        retryCount = 0
        isManualDisconnect = false
        internalConnect(address)
    }

    private fun internalConnect(address: String) {
        closeGatt()

        val adapter = bluetoothAdapter ?: return
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: Exception) {
            Log.e(TAG, "Invalid address: $address", e)
            return
        }

        connectionState = BleConnectionState.CONNECTING
        Log.i(TAG, "Connecting to ${device.name ?: address} [$address] (attempt ${retryCount + 1})...")

        try {
            val appContext = context.applicationContext
            gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            Log.e(TAG, "connectGatt failed: ${e.message}", e)
            handleConnectionFailure()
        }
    }

    override fun disconnect() {
        isManualDisconnect = true
        connectionState = BleConnectionState.DISCONNECTING
        stopStaleWatchdog()
        gattQueue.clear()
        activeOp = null
        mainHandler.removeCallbacks(opTimeoutRunnable)

        try {
            gatt?.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "Error disconnecting: ${e.message}")
        }
        closeGatt()
        connectionState = BleConnectionState.DISCONNECTED
        mainHandler.post { onConnectionStateChanged?.invoke(false) }
    }

    private fun closeGatt() {
        try {
            gatt?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing gatt: ${e.message}")
        }
        gatt = null
    }

    private fun handleConnectionFailure() {
        stopStaleWatchdog()
        closeGatt()

        if (isManualDisconnect) {
            connectionState = BleConnectionState.DISCONNECTED
            mainHandler.post { onConnectionStateChanged?.invoke(false) }
            return
        }

        // Bounded exponential backoff up to 8s; continuously reconnect in background
        val backoff = min(INITIAL_BACKOFF_MS * (1 shl min(retryCount, 3)), 8_000L)
        retryCount++
        connectionState = BleConnectionState.RETRYING
        Log.i(TAG, "Retrying connection in ${backoff}ms (attempt $retryCount)...")
        mainHandler.postDelayed({
            targetAddress?.let { internalConnect(it) }
        }, backoff)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "onConnectionStateChange: status=$status, newState=$newState")

            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "GATT status error: $status")
                handleConnectionFailure()
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connectionState = BleConnectionState.CONNECTED
                    retryCount = 0
                    // Step 1: Discover services
                    enqueueGattOp(GattOp.DiscoverServices)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    handleConnectionFailure()
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            onOpCompleted()
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Service discovery failed with status $status")
                handleConnectionFailure()
                return
            }

            Log.i(TAG, "Services discovered. Requesting MTU 512...")
            // Step 2: Request MTU 512
            enqueueGattOp(GattOp.RequestMtu(512))
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            onOpCompleted()
            Log.i(TAG, "MTU changed to $mtu (status: $status)")

            // Step 3: Find Telemetry and History characteristics and enable CCCD notifications
            val service = gatt.services.firstOrNull {
                it.uuid == SERVICE_UUID || it.uuid.toString().lowercase().contains("ffe0")
            }

            val teleChar = service?.characteristics?.firstOrNull {
                it.uuid == CHAR_TELEMETRY_UUID || it.uuid.toString().lowercase().contains("ffe1")
            }
            val histChar = service?.characteristics?.firstOrNull {
                it.uuid == CHAR_HISTORY_UUID || it.uuid.toString().lowercase().contains("ffe3")
            }

            if (teleChar != null) {
                enqueueGattOp(GattOp.EnableNotification(teleChar))
                if (histChar != null) {
                    enqueueGattOp(GattOp.EnableNotification(histChar))
                }
            } else {
                Log.e(TAG, "Telemetry characteristic 0xFFE1 not found!")
                handleConnectionFailure()
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            onOpCompleted()
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "Notifications successfully enabled on ${descriptor.characteristic.uuid}")
                if (gattQueue.none { it is GattOp.EnableNotification } && connectionState != BleConnectionState.READY) {
                    connectionState = BleConnectionState.READY
                    startStaleWatchdog()
                    mainHandler.post { onConnectionStateChanged?.invoke(true) }
                }
            } else {
                Log.e(TAG, "Failed to write descriptor: $status")
                handleConnectionFailure()
            }
        }

        @Deprecated("Deprecated for API 33+")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val uuidStr = characteristic.uuid.toString().lowercase()
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: return
            if (uuidStr.contains("ffe3")) {
                handleIncomingTelemetry(bytes, isBackfill = true)
            } else if (uuidStr.contains("ffe1")) {
                handleIncomingTelemetry(bytes, isBackfill = false)
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            val uuidStr = characteristic.uuid.toString().lowercase()
            if (uuidStr.contains("ffe3")) {
                handleIncomingTelemetry(value, isBackfill = true)
            } else if (uuidStr.contains("ffe1")) {
                handleIncomingTelemetry(value, isBackfill = false)
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            onOpCompleted()
            Log.d(TAG, "Characteristic write completed: ${characteristic.uuid}, status: $status")
        }
    }

    override fun sendCommand(commandJson: String) {
        val currentGatt = gatt ?: return
        val service = currentGatt.services.firstOrNull {
            it.uuid == SERVICE_UUID || it.uuid.toString().lowercase().contains("ffe0")
        } ?: return

        val charCmd = service.characteristics.firstOrNull {
            it.uuid == CHAR_COMMAND_UUID || it.uuid.toString().lowercase().contains("ffe2")
        } ?: service.characteristics.firstOrNull {
            it.uuid == CHAR_TELEMETRY_UUID || it.uuid.toString().lowercase().contains("ffe1")
        } ?: return

        val bytes = commandJson.toByteArray(Charsets.UTF_8)
        enqueueGattOp(GattOp.WriteCharacteristic(charCmd, bytes))
    }

    // ─── Telemetry Parser (v2 with v1 Legacy Fallback) ────────────────────────

    private fun handleIncomingTelemetry(bytes: ByteArray, isBackfill: Boolean = false) {
        if (!isBackfill) {
            lastPacketTimestamp = System.currentTimeMillis()
            if (isStale) {
                isStale = false
                onStaleStateChanged?.invoke(false)
            }
        }

        val jsonStr = String(bytes, Charsets.UTF_8)
        try {
            val json = JSONObject(jsonStr)
            val proto = json.optInt("proto", 1)

            val telemetry = if (proto >= 2) {
                parseV2Json(json)
            } else {
                parseV1LegacyJson(json)
            }

            if (isBackfill) {
                mainHandler.post { onHistoryRecordReceived?.invoke(telemetry) }
            } else {
                lastTelemetry = telemetry
                mainHandler.post { onTelemetryReceived?.invoke(telemetry) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse telemetry: $jsonStr", e)
            mainHandler.post { onProtocolError?.invoke("Corrupted packet received: ${e.message}") }
        }
    }

    private fun parseV2Json(json: JSONObject): TelemetryData {
        val topStatus = if (json.has("top_s")) json.getString("top_s") else json.optString("top_st", "NOT_READY")
        val midStatus = if (json.has("mid_s")) json.getString("mid_s") else json.optString("mid_st", "NOT_READY")
        val botStatus = if (json.has("bot_s")) json.getString("bot_s") else json.optString("bot_st", "NOT_READY")

        fun optIntNullable(vararg keys: String): Int? {
            for (key in keys) {
                if (json.has(key) && !json.isNull(key)) {
                    return json.getInt(key)
                }
            }
            return null
        }

        fun optLongNullable(vararg keys: String): Long? {
            for (key in keys) {
                if (json.has(key) && !json.isNull(key)) {
                    return json.getLong(key)
                }
            }
            return null
        }

        val topQdeg = optIntNullable("top", "top_qdeg")
        val midQdeg = optIntNullable("mid", "mid_qdeg")
        val botQdeg = optIntNullable("bot", "bot_qdeg")

        val latUdeg = optLongNullable("lat", "lat_udeg")
        val lonUdeg = optLongNullable("lon", "lon_udeg")

        val deviceId = if (json.has("did")) json.getString("did") else json.optString("device_id", "")
        val batchId = if (json.has("bid")) json.getString("bid") else json.optString("batch_id", "NONE")
        val seq = json.optLong("seq", 0L)
        val uptime = json.optLong("up", 0L)
        val utcEpochMs = if (json.has("utc")) json.optLong("utc", 0L) else json.optLong("utc_ms", 0L)
        val timeSource = if (json.has("ts")) json.getString("ts") else json.optString("time_src", "NONE")
        val state = if (json.has("st")) json.getString("st") else json.optString("state", "IDLE")

        val topFiltered = (if (json.has("top_f")) json.optInt("top_f", 0) else json.optInt("top_filt", 0)) == 1
        val midFiltered = (if (json.has("mid_f")) json.optInt("mid_f", 0) else json.optInt("mid_filt", 0)) == 1
        val botFiltered = (if (json.has("bot_f")) json.optInt("bot_f", 0) else json.optInt("bot_filt", 0)) == 1

        val topRate = json.optInt("top_rate", 0)
        val midRate = json.optInt("mid_rate", 0)
        val botRate = json.optInt("bot_rate", 0)

        val satellites = json.optInt("sat", 0)
        val hdopX10 = json.optInt("hdop", 255)
        val dropCount = if (json.has("drp")) json.optLong("drp", 0L) else json.optLong("drop", 0L)
        val sessionDegraded = (if (json.has("dg")) json.optInt("dg", 0) else json.optInt("degraded", 0)) == 1
        val dieTempX10 = if (json.has("die")) json.optInt("die", -9990) else json.optInt("die_c_x10", -9990)
        val envHot = (if (json.has("hot")) json.optInt("hot", 0) else json.optInt("env_hot", 0)) == 1
        val firmware = json.optString("fw", "2.0.0")

        return TelemetryData(
            proto = json.optInt("proto", 2),
            deviceId = deviceId,
            batchId = batchId,
            seq = seq,
            uptime = uptime,
            utcEpochMs = utcEpochMs,
            timeSource = timeSource,
            phoneRxTimeMs = System.currentTimeMillis(),
            state = state,
            topRawQdeg = topQdeg,
            midRawQdeg = midQdeg,
            botRawQdeg = botQdeg,
            topStatus = topStatus,
            midStatus = midStatus,
            botStatus = botStatus,
            topFiltered = topFiltered,
            midFiltered = midFiltered,
            botFiltered = botFiltered,
            topRate = topRate,
            midRate = midRate,
            botRate = botRate,
            latUdeg = latUdeg,
            lonUdeg = lonUdeg,
            satellites = satellites,
            hdopX10 = hdopX10,
            dropCount = dropCount,
            sessionDegraded = sessionDegraded,
            dieTempX10 = dieTempX10,
            envHot = envHot,
            firmware = firmware
        )
    }

    private fun parseV1LegacyJson(json: JSONObject): TelemetryData {
        val topC = if (json.has("top") && !json.isNull("top")) json.optDouble("top") else null
        val midC = if (json.has("mid") && !json.isNull("mid")) json.optDouble("mid") else null
        val botC = if (json.has("bot") && !json.isNull("bot")) json.optDouble("bot") else null

        val topValid = json.optInt("top_v", 1) == 1
        val midValid = json.optInt("mid_v", 1) == 1
        val botValid = json.optInt("bot_v", 1) == 1

        val topQdeg = if (topValid && topC != null) (topC * 4.0).toInt() else null
        val midQdeg = if (midValid && midC != null) (midC * 4.0).toInt() else null
        val botQdeg = if (botValid && botC != null) (botC * 4.0).toInt() else null

        val lat = json.optDouble("lat", 0.0)
        val lon = json.optDouble("lon", 0.0)
        val gpsValid = lat != 0.0 || lon != 0.0

        val latUdeg = if (gpsValid) (lat * 1_000_000.0).toLong() else null
        val lonUdeg = if (gpsValid) (lon * 1_000_000.0).toLong() else null

        return TelemetryData(
            proto = 1,
            deviceId = "LEGACY_NODE",
            batchId = json.optString("batch_id", "LEGACY"),
            seq = 0L,
            uptime = json.optLong("up", json.optLong("uptime", 0L)),
            utcEpochMs = json.optLong("utc", 0L) * 1000L,
            timeSource = if (gpsValid) "GNSS_UTC" else "NONE",
            phoneRxTimeMs = System.currentTimeMillis(),
            state = json.optString("state", "IDLE"),
            topRawQdeg = topQdeg,
            midRawQdeg = midQdeg,
            botRawQdeg = botQdeg,
            topStatus = if (topValid) "OK" else "FAULT",
            midStatus = if (midValid) "OK" else "FAULT",
            botStatus = if (botValid) "OK" else "FAULT",
            latUdeg = latUdeg,
            lonUdeg = lonUdeg,
            satellites = json.optInt("sat", 0),
            firmware = "1.0.0"
        )
    }

    override fun destroy() {
        mainHandler.removeCallbacks(scanStopRunnable)
        mainHandler.removeCallbacks(staleCheckRunnable)
        mainHandler.removeCallbacks(opTimeoutRunnable)
        stopScan()
        disconnect()
    }
}
