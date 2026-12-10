/*
 * KrisheApplication.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Application-level lifecycle container ensuring BLE and Wi-Fi connections,
 * background services, and telemetry sessions persist uninterrupted across
 * Activity restarts, background transitions, and task switching.
 *
 * File: app/src/main/java/com/krishe/carbon/KrisheApplication.kt
 */

package com.krishe.carbon

import android.app.Application
import com.krishe.carbon.ble.BleManager
import com.krishe.carbon.ble.IBleManager
import com.krishe.carbon.data.KrisheSettings
import com.krishe.carbon.data.RecordingManager
import com.krishe.carbon.wifi.KrisheWifiManager

class KrisheApplication : Application() {

    lateinit var settings: KrisheSettings
        private set

    lateinit var bleManager: IBleManager
        private set

    lateinit var wifiManager: KrisheWifiManager
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        settings = KrisheSettings(this)
        RecordingManager.init(this)

        bleManager = BleManager(this)
        wifiManager = KrisheWifiManager(this)
    }

    companion object {
        lateinit var instance: KrisheApplication
            private set
    }
}
