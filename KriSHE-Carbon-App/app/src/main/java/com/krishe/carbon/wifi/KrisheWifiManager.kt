/*
 * KrisheWifiManager.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Manages Wi-Fi connection to ESP32 SoftAP and polls telemetry via HTTP /api/status.
 * Compatible with both v2 JSON schema and v1 legacy fallback.
 *
 * File: app/src/main/java/com/krishe/carbon/wifi/KrisheWifiManager.kt
 */

package com.krishe.carbon.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import com.krishe.carbon.data.TelemetryData
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class KrisheWifiManager(private val context: Context) {

    companion object {
        private const val TAG = "KrisheWifiManager"
    }

    private val settings = com.krishe.carbon.data.KrisheSettings(context)
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var boundNetwork: Network? = null
    private var pollingJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var hasReportedConnected = false

    private val pollingScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    var onTelemetryReceived: ((TelemetryData) -> Unit)? = null
    var onConnectionStateChanged: ((Boolean) -> Unit)? = null

    val isConnected: Boolean
        get() = boundNetwork != null || hasReportedConnected

    fun connect() {
        val ssid = settings.apSsid
        val pass = settings.apPass
        Log.i(TAG, "Initiating Wi-Fi connection to $ssid...")
        startPolling(null)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            connectWithSpecifier(ssid, pass)
        }
    }

    private fun connectWithSpecifier(ssid: String, pass: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return

        try {
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(pass)
                .build()

            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .setNetworkSpecifier(specifier)
                .build()

            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "NetworkCallback: Connected to ${settings.apSsid}")
                    boundNetwork = network
                    try {
                        connectivityManager.bindProcessToNetwork(network)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to bind process to network: ${e.message}")
                    }
                    hasReportedConnected = true
                    onConnectionStateChanged?.invoke(true)
                    startPolling(network)
                }

                override fun onLost(network: Network) {
                    Log.w(TAG, "NetworkCallback: Lost connection to ${settings.apSsid}")
                    boundNetwork = null
                    try {
                        connectivityManager.bindProcessToNetwork(null)
                    } catch (e: Exception) {
                        Log.w(TAG, "Error unbinding network: ${e.message}")
                    }
                    hasReportedConnected = false
                    onConnectionStateChanged?.invoke(false)
                    stopPolling()
                }

                override fun onUnavailable() {
                    Log.w(TAG, "NetworkCallback: Wi-Fi AP ${settings.apSsid} unavailable via specifier")
                }
            }

            connectivityManager.requestNetwork(request, networkCallback!!)
        } catch (e: Exception) {
            Log.e(TAG, "Error in connectWithSpecifier: ${e.message}")
        }
    }

    fun disconnect() {
        stopPolling()
        networkCallback?.let {
            try {
                connectivityManager.unregisterNetworkCallback(it)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering network callback: ${e.message}")
            }
        }
        networkCallback = null
        try {
            connectivityManager.bindProcessToNetwork(null)
        } catch (e: Exception) {
            Log.w(TAG, "Error resetting bound network: ${e.message}")
        }
        boundNetwork = null
        hasReportedConnected = false
        onConnectionStateChanged?.invoke(false)
        Log.i(TAG, "Disconnected from Wi-Fi AP")
    }

    private fun startPolling(network: Network?) {
        stopPolling()
        pollingJob = pollingScope.launch {
            while (isActive) {
                try {
                    val client = if (network != null) {
                        httpClient.newBuilder()
                            .socketFactory(network.socketFactory)
                            .build()
                    } else {
                        httpClient
                    }

                    val request = Request.Builder()
                        .url(settings.apiUrl)
                        .get()
                        .build()

                    val response = client.newCall(request).execute()
                    if (response.isSuccessful) {
                        val body = response.body?.string() ?: continue
                        val data = parseApiResponse(body)

                        if (!hasReportedConnected) {
                            hasReportedConnected = true
                            withContext(Dispatchers.Main) {
                                onConnectionStateChanged?.invoke(true)
                            }
                        }

                        withContext(Dispatchers.Main) {
                            onTelemetryReceived?.invoke(data)
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "HTTP poll failed (${settings.apiUrl} unreachable): ${e.message}")
                }
                delay(settings.pollIntervalMs)
            }
        }
    }

    private fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    private fun parseApiResponse(jsonStr: String): TelemetryData {
        val json = JSONObject(jsonStr)

        // Support both structured v2 and v1 root schemas
        val dev = json.optJSONObject("device")
        val kiln = json.optJSONObject("kiln")
        val temp = json.optJSONObject("temperature")
        val gnss = json.optJSONObject("gnss") ?: json.optJSONObject("gps")

        val state = kiln?.optString("state") ?: json.optString("state", "IDLE")
        val deviceId = dev?.optString("id") ?: json.optString("device_id", "WIFI_NODE")
        val batchId = kiln?.optString("batch_id") ?: json.optString("batch_id", "NONE")
        val uptime = dev?.optLong("uptime_s") ?: json.optLong("uptime", json.optLong("up", 0L))
        val firmware = dev?.optString("firmware") ?: json.optString("fw", "2.0.0")

        // Temperatures in quarter-degrees (or computed from C)
        val topQdeg = when {
            temp?.has("top_qdeg") == true && !temp.isNull("top_qdeg") -> temp.getInt("top_qdeg")
            json.has("top_qdeg") && !json.isNull("top_qdeg") -> json.getInt("top_qdeg")
            temp?.has("top_c") == true && !temp.isNull("top_c") -> (temp.getDouble("top_c") * 4.0).toInt()
            json.has("top") && !json.isNull("top") -> (json.getDouble("top") * 4.0).toInt()
            else -> null
        }

        val midQdeg = when {
            temp?.has("mid_qdeg") == true && !temp.isNull("mid_qdeg") -> temp.getInt("mid_qdeg")
            json.has("mid_qdeg") && !json.isNull("mid_qdeg") -> json.getInt("mid_qdeg")
            temp?.has("middle_c") == true && !temp.isNull("middle_c") -> (temp.getDouble("middle_c") * 4.0).toInt()
            json.has("mid") && !json.isNull("mid") -> (json.getDouble("mid") * 4.0).toInt()
            else -> null
        }

        val botQdeg = when {
            temp?.has("bot_qdeg") == true && !temp.isNull("bot_qdeg") -> temp.getInt("bot_qdeg")
            json.has("bot_qdeg") && !json.isNull("bot_qdeg") -> json.getInt("bot_qdeg")
            temp?.has("bottom_c") == true && !temp.isNull("bottom_c") -> (temp.getDouble("bottom_c") * 4.0).toInt()
            json.has("bot") && !json.isNull("bot") -> (json.getDouble("bot") * 4.0).toInt()
            else -> null
        }

        val topStatus = temp?.optString("top_status") ?: json.optString("top_st", if (topQdeg != null) "OK" else "FAULT")
        val midStatus = temp?.optString("mid_status") ?: json.optString("mid_st", if (midQdeg != null) "OK" else "FAULT")
        val botStatus = temp?.optString("bot_status") ?: json.optString("bot_st", if (botQdeg != null) "OK" else "FAULT")

        // GNSS
        val latUdeg = when {
            gnss?.has("lat_udeg") == true && !gnss.isNull("lat_udeg") -> gnss.getLong("lat_udeg")
            json.has("lat_udeg") && !json.isNull("lat_udeg") -> json.getLong("lat_udeg")
            gnss?.has("latitude") == true && !gnss.isNull("latitude") -> (gnss.getDouble("latitude") * 1_000_000.0).toLong()
            json.has("lat") && !json.isNull("lat") -> (json.getDouble("lat") * 1_000_000.0).toLong()
            else -> null
        }

        val lonUdeg = when {
            gnss?.has("lon_udeg") == true && !gnss.isNull("lon_udeg") -> gnss.getLong("lon_udeg")
            json.has("lon_udeg") && !json.isNull("lon_udeg") -> json.getLong("lon_udeg")
            gnss?.has("longitude") == true && !gnss.isNull("longitude") -> (gnss.getDouble("longitude") * 1_000_000.0).toLong()
            json.has("lon") && !json.isNull("lon") -> (json.getDouble("lon") * 1_000_000.0).toLong()
            else -> null
        }

        val satellites = gnss?.optInt("satellites", json.optInt("sat", 0)) ?: 0
        val utcEpochMs = gnss?.optLong("utc_epoch_ms", json.optLong("utc_ms", 0L)) ?: 0L

        return TelemetryData(
            proto = 2,
            deviceId = deviceId,
            batchId = if (batchId == "null") "NONE" else batchId,
            seq = json.optLong("seq", 0L),
            uptime = uptime,
            utcEpochMs = utcEpochMs,
            timeSource = if (latUdeg != null && utcEpochMs > 0) "GNSS_UTC" else "NONE",
            phoneRxTimeMs = System.currentTimeMillis(),
            state = state,
            topRawQdeg = topQdeg,
            midRawQdeg = midQdeg,
            botRawQdeg = botQdeg,
            topStatus = topStatus,
            midStatus = midStatus,
            botStatus = botStatus,
            latUdeg = latUdeg,
            lonUdeg = lonUdeg,
            satellites = satellites,
            firmware = firmware
        )
    }

    fun destroy() {
        disconnect()
        pollingScope.cancel()
    }
}
