/*
 * TelemetryService.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Foreground service (type connectedDevice) owning ongoing telemetry collection,
 * notification display, and database write operations during multi-hour burns.
 *
 * File: app/src/main/java/com/krishe/carbon/TelemetryService.kt
 */

package com.krishe.carbon

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.krishe.carbon.data.TelemetryData

class TelemetryService : Service() {

    companion object {
        const val CHANNEL_ID = "krishe_telemetry_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.krishe.carbon.action.START_SERVICE"
        const val ACTION_STOP = "com.krishe.carbon.action.STOP_SERVICE"

        @Volatile
        private var instance: TelemetryService? = null

        fun start(context: Context) {
            val intent = Intent(context, TelemetryService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, TelemetryService::class.java).apply {
                action = ACTION_STOP
            }
            context.stopService(intent)
        }

        fun updateNotification(data: TelemetryData, sampleCount: Int) {
            instance?.updateTelemetryNotification(data, sampleCount)
        }

        /**
         * Checks and prompts the user to disable battery optimizations for uninterrupted
         * multi-hour telemetry recording.
         */
        @SuppressLint("BatteryLife")
        fun promptBatteryOptimization(activity: Activity) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val powerManager = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val packageName = activity.packageName
                if (powerManager != null && !powerManager.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    try {
                        activity.startActivity(intent)
                    } catch (e: Exception) {
                        activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    }
                }
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotificationUpdateTime = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification("KriSHE Carbon Active", "Connecting to node...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun updateTelemetryNotification(data: TelemetryData, sampleCount: Int) {
        val now = System.currentTimeMillis()
        if (now - lastNotificationUpdateTime < 800) return
        lastNotificationUpdateTime = now

        val topStr = data.topCelsius()?.let { "%.1f°C".format(it) } ?: "—"
        val midStr = data.midCelsius()?.let { "%.1f°C".format(it) } ?: "—"
        val botStr = data.botCelsius()?.let { "%.1f°C".format(it) } ?: "—"

        val title = "KriSHE Kiln: ${data.state} (Samples: $sampleCount)"
        val content = "T: $topStr | M: $midStr | B: $botStr • Seq: ${data.seq}"

        val notification = buildNotification(title, content)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Kiln Telemetry Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors live temperature telemetry during carbonization runs"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KriSHE:TelemetryWakeLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            android.util.Log.i("TelemetryService", "Partial WakeLock acquired for background logging")
        } catch (e: Exception) {
            android.util.Log.e("TelemetryService", "Failed to acquire WakeLock: ${e.message}", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            // Ignore
        }
    }
}
