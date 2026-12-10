/*
 * MainActivity.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Core coordinator managing BLE/Wi-Fi managers, foreground service lifecycle,
 * runtime permissions (API 26 through Android 14+), battery optimization prompt,
 * and navigation dispatch.
 *
 * File: app/src/main/java/com/krishe/carbon/MainActivity.kt
 */

package com.krishe.carbon

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.navigation.fragment.NavHostFragment
import com.krishe.carbon.ble.BleManager
import com.krishe.carbon.ble.IBleManager
import com.krishe.carbon.data.KrisheSettings
import com.krishe.carbon.data.RecordingManager
import com.krishe.carbon.data.TelemetryData
import com.krishe.carbon.databinding.ActivityMainBinding
import com.krishe.carbon.wifi.KrisheWifiManager
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // Shared managers — decoupled via IBleManager interface
    lateinit var bleManager: IBleManager
        private set
    lateinit var wifiManager: KrisheWifiManager
        private set

    // Shared live telemetry & status
    val telemetryLive = MutableLiveData<TelemetryData>()
    val connectionState = MutableLiveData(false)
    val connectionMode = MutableLiveData("") // "BLE" or "Wi-Fi" or ""
    val isStaleLive = MutableLiveData(false)

    lateinit var settings: KrisheSettings
        private set

    var navigateToDashboardOnConnect = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val app = application as KrisheApplication
        settings = app.settings
        bleManager = app.bleManager
        wifiManager = app.wifiManager

        setupBleCallbacks()
        setupWifiCallbacks()

        setupNavigation()
        setupConnectionUi()
        setupBackPressHandling()
        requestPermissions()
        startClock()
    }

    override fun onResume() {
        super.onResume()
        // Resync live connection status in UI when returning from other apps
        val isBle = bleManager.isConnected
        val isWifi = wifiManager.isConnected
        connectionState.value = isBle || isWifi
        connectionMode.value = if (isBle) "BLE" else if (isWifi) "Wi-Fi" else ""

        // Replay latest telemetry immediately so dashboard isn't blank
        bleManager.lastTelemetry?.let { data ->
            telemetryLive.value = data
        }
    }

    private var hasPromptedHeating = false
    private var heatingPromptDialog: androidx.appcompat.app.AlertDialog? = null

    private fun setupBleCallbacks() {
        bleManager.onTelemetryReceived = { data ->
            // Direct background recording independent of Activity lifecycle
            RecordingManager.recordSample(applicationContext, data)
            TelemetryService.updateNotification(data, RecordingManager.liveSampleCount.value ?: 0)
            runOnUiThread {
                telemetryLive.value = data
                checkHeatingDetection(data)
            }
        }
        bleManager.onHistoryRecordReceived = { data ->
            // Record historical backfill sample recovered from on-device flash
            RecordingManager.recordHistorySample(applicationContext, data)
        }
        bleManager.onConnectionStateChanged = { connected ->
            runOnUiThread {
                connectionState.value = connected
                connectionMode.value = if (connected) "BLE" else ""
                checkAutoNavigateToDashboard(connected)
                if (connected) {
                    TelemetryService.start(this)
                    TelemetryService.promptBatteryOptimization(this)
                } else {
                    TelemetryService.stop(this)
                }
            }
        }
        bleManager.onStaleStateChanged = { stale ->
            runOnUiThread { isStaleLive.value = stale }
        }
        bleManager.onProtocolError = { errorMsg ->
            runOnUiThread {
                com.google.android.material.snackbar.Snackbar.make(
                    binding.root,
                    errorMsg,
                    com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupWifiCallbacks() {
        wifiManager.onTelemetryReceived = { data ->
            // Direct background recording independent of Activity lifecycle
            RecordingManager.recordSample(applicationContext, data)
            TelemetryService.updateNotification(data, RecordingManager.liveSampleCount.value ?: 0)
            runOnUiThread {
                telemetryLive.value = data
                checkHeatingDetection(data)
            }
        }
        wifiManager.onConnectionStateChanged = { connected ->
            runOnUiThread {
                connectionState.value = connected
                connectionMode.value = if (connected) "Wi-Fi" else ""
                checkAutoNavigateToDashboard(connected)
                if (connected) {
                    TelemetryService.start(this)
                } else {
                    TelemetryService.stop(this)
                }
            }
        }
    }

    private fun checkHeatingDetection(data: TelemetryData) {
        val isHeating = data.state == "PREHEATING" || data.state == "ACTIVE" ||
                (data.topCelsius()?.let { it >= 50.0 } == true) ||
                (data.midCelsius()?.let { it >= 50.0 } == true) ||
                (data.botCelsius()?.let { it >= 50.0 } == true)

        if (!isHeating) {
            if (data.state == "IDLE" || data.state == "RESTING" || data.state == "COMPLETE") {
                hasPromptedHeating = false
            }
            return
        }

        // Already recording? No need to prompt
        if (RecordingManager.isRecording.value == true) {
            return
        }

        // If user enabled automatic logging on heating, auto-start and inform
        if (settings.autoRecordOnHeating) {
            RecordingManager.startRecording(this, data.deviceId, data.batchId)
            com.google.android.material.snackbar.Snackbar.make(
                binding.root,
                "🔥 Heating detected: Automatic logging started",
                com.google.android.material.snackbar.Snackbar.LENGTH_SHORT
            ).show()
            return
        }

        // Prompt user once per heating cycle
        if (hasPromptedHeating || isFinishing || isDestroyed) return
        hasPromptedHeating = true

        val topStr = data.topCelsius()?.let { "%.1f°C".format(it) } ?: "—"
        val midStr = data.midCelsius()?.let { "%.1f°C".format(it) } ?: "—"

        heatingPromptDialog?.dismiss()
        heatingPromptDialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("🔥 Heating Detected")
            .setMessage("The kiln has started heating (${data.state} • Top: $topStr, Mid: $midStr).\n\nWould you like to start logging this burn session?")
            .setPositiveButton("Start Logging") { _, _ ->
                RecordingManager.startRecording(this, data.deviceId, data.batchId)
                com.google.android.material.snackbar.Snackbar.make(
                    binding.root,
                    "Logging started for ${data.deviceId}",
                    com.google.android.material.snackbar.Snackbar.LENGTH_SHORT
                ).show()
            }
            .setNeutralButton("Always Auto-Log") { _, _ ->
                settings.autoRecordOnHeating = true
                RecordingManager.startRecording(this, data.deviceId, data.batchId)
                com.google.android.material.snackbar.Snackbar.make(
                    binding.root,
                    "Automatic logging enabled for all heating cycles",
                    com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("Not Now", null)
            .show()
    }

    private fun setupNavigation() {
        val navHostFragment = supportFragmentManager
            .findFragmentById(R.id.navHostFragment) as NavHostFragment
        val navController = navHostFragment.navController

        binding.bottomNav.setOnItemSelectedListener { item ->
            if (navController.currentDestination?.id != item.itemId) {
                val popped = navController.popBackStack(item.itemId, false)
                if (!popped) {
                    val navOptions = androidx.navigation.NavOptions.Builder()
                        .setLaunchSingleTop(true)
                        .setPopUpTo(navController.graph.startDestinationId, false)
                        .build()
                    navController.navigate(item.itemId, null, navOptions)
                }
            }
            true
        }

        navController.addOnDestinationChangedListener { _, destination, _ ->
            val menuItem = binding.bottomNav.menu.findItem(destination.id)
            if (menuItem != null && !menuItem.isChecked) {
                menuItem.isChecked = true
            }
        }

        binding.connectionBar.setOnClickListener {
            if (navController.currentDestination?.id != R.id.scannerFragment) {
                if (!navController.popBackStack(R.id.scannerFragment, false)) {
                    navController.navigate(R.id.scannerFragment)
                }
            }
        }
    }

    private fun setupConnectionUi() {
        connectionState.observe(this) { connected ->
            if (connected) {
                binding.connectionDot.setBackgroundResource(R.drawable.ic_dot_connected)
                binding.connectionText.text = getString(R.string.connected)
            } else {
                binding.connectionDot.setBackgroundResource(R.drawable.ic_dot_disconnected)
                binding.connectionText.text = getString(R.string.disconnected)
            }
        }

        connectionMode.observe(this) { mode ->
            binding.connectionMode.text = mode
        }
    }

    private val clockHandler = Handler(Looper.getMainLooper())
    private val istFormat = SimpleDateFormat("hh:mm:ss a 'IST'", Locale.ENGLISH).apply {
        timeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }
    private val clockRunnable = object : Runnable {
        override fun run() {
            binding.clockIst.text = istFormat.format(Date())
            clockHandler.postDelayed(this, 1000L)
        }
    }

    private fun startClock() {
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
    }

    private fun requestPermissions() {
        val needed = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            promptEnableBluetooth()
        }
    }

    private fun promptEnableBluetooth() {
        val btManager = getSystemService(android.content.Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val btAdapter = btManager?.adapter
        if (btAdapter != null && !btAdapter.isEnabled) {
            val enableBtIntent = android.content.Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)
            btEnableLauncher.launch(enableBtIntent)
        }
    }

    private val btEnableLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) {
            com.google.android.material.snackbar.Snackbar.make(
                binding.root,
                "Bluetooth is required to connect to the node.",
                com.google.android.material.snackbar.Snackbar.LENGTH_LONG
            ).show()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (!allGranted) {
            com.google.android.material.snackbar.Snackbar.make(
                binding.root,
                "Permissions denied. BLE scanning may fail.",
                com.google.android.material.snackbar.Snackbar.LENGTH_LONG
            ).show()
        } else {
            promptEnableBluetooth()
        }
    }

    private fun checkAutoNavigateToDashboard(connected: Boolean) {
        if (connected && navigateToDashboardOnConnect) {
            navigateToDashboardOnConnect = false
            runOnUiThread {
                try {
                    val navHostFragment = supportFragmentManager
                        .findFragmentById(R.id.navHostFragment) as? NavHostFragment
                    val navController = navHostFragment?.navController
                    if (navController?.currentDestination?.id == R.id.scannerFragment) {
                        navController.navigate(R.id.dashboardFragment)
                    }
                } catch (e: Exception) {
                    // Ignore
                }
            }
        }
    }

    private fun setupBackPressHandling() {
        val navHostFragment = supportFragmentManager
            .findFragmentById(R.id.navHostFragment) as? NavHostFragment
        val navController = navHostFragment?.navController

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (navController != null && navController.currentDestination?.id != R.id.dashboardFragment) {
                    if (!navController.popBackStack(R.id.dashboardFragment, false)) {
                        navController.navigate(R.id.dashboardFragment)
                    }
                } else {
                    // When on Dashboard, transition to background without killing the Activity or connections
                    moveTaskToBack(true)
                }
            }
        })
    }

    fun disconnectAll() {
        bleManager.disconnect()
        wifiManager.disconnect()
        connectionState.value = false
        connectionMode.value = ""
        navigateToDashboardOnConnect = false
        TelemetryService.stop(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        clockHandler.removeCallbacks(clockRunnable)
        heatingPromptDialog?.dismiss()
        heatingPromptDialog = null
        // Connections are Application-scoped so telemetry and background recording continue uninterrupted
    }
}
