/*
 * DashboardFragment.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Real-time monitoring dashboard displaying:
 *  - Per-channel sensor status (OK, OPEN, FAULT, SATURATED, STALE)
 *  - Data quality warning banner (GNSS time invalid, session DEGRADED)
 *  - Connection health indicators (last packet age, missing samples)
 *  - Firmware state-driven alerts (no client-side 60°C temperature triggers)
 *  - Hardware-accelerated temperature curve canvas
 *
 * File: app/src/main/java/com/krishe/carbon/ui/dashboard/DashboardFragment.kt
 */

package com.krishe.carbon.ui.dashboard

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.krishe.carbon.MainActivity
import com.krishe.carbon.R
import com.krishe.carbon.data.RecordingManager
import com.krishe.carbon.data.TelemetryData
import com.krishe.carbon.databinding.FragmentDashboardBinding
import java.text.SimpleDateFormat
import java.util.*

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!

    private val mainActivity: MainActivity
        get() = requireActivity() as MainActivity

    private val clockHandler = Handler(Looper.getMainLooper())

    private val istTimeFormat = SimpleDateFormat("hh:mm:ss a", Locale.ENGLISH).apply {
        timeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }

    private val istDateFormat = SimpleDateFormat("EEEE, dd MMMM yyyy '• IST (UTC+05:30)'", Locale.ENGLISH).apply {
        timeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }

    private val istGpsFormat = SimpleDateFormat("hh:mm:ss a", Locale.ENGLISH).apply {
        timeZone = TimeZone.getTimeZone("Asia/Kolkata")
    }

    private var lastObservedState: String = "IDLE"
    private var lastPacketTimeMs: Long = 0L

    private val clockRunnable = object : Runnable {
        override fun run() {
            if (_binding != null) {
                val now = Date()
                binding.istTimeValue.text = istTimeFormat.format(now)
                binding.istDateValue.text = istDateFormat.format(now)

                // Update packet age
                if (lastPacketTimeMs > 0) {
                    val ageSec = (System.currentTimeMillis() - lastPacketTimeMs) / 1000
                    if (ageSec > 5) {
                        binding.chartStatsLabel.text = "STALE DATA (${ageSec}s ago)"
                        binding.chartStatsLabel.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_err))
                    } else {
                        val isF = mainActivity.settings.tempUnit == "F"
                        binding.chartStatsLabel.text = if (isF) "1 Hz Stream • °F" else "1 Hz Stream • °C"
                        binding.chartStatsLabel.setTextColor(ContextCompat.getColor(requireContext(), R.color.md_on_surface_variant))
                    }
                }
            }
            clockHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Quick jump back to Scanner/Devices
        binding.btnQuickScanner.setOnClickListener {
            val nav = androidx.navigation.fragment.NavHostFragment.findNavController(this)
            if (!nav.popBackStack(R.id.scannerFragment, false)) {
                nav.navigate(R.id.scannerFragment)
            }
        }

        // Live chart probe display toggles
        binding.chipTop.setOnCheckedChangeListener { _, isChecked ->
            binding.tempChart.showTop = isChecked
        }
        binding.chipMid.setOnCheckedChangeListener { _, isChecked ->
            binding.tempChart.showMid = isChecked
        }
        binding.chipBot.setOnCheckedChangeListener { _, isChecked ->
            binding.tempChart.showBot = isChecked
        }

        // Observe live telemetry
        mainActivity.telemetryLive.observe(viewLifecycleOwner) { data ->
            updateDashboard(data)
        }

        // Observe gap detection and flash recovery progress
        RecordingManager.gapDetected.observe(viewLifecycleOwner) { missingCount ->
            if (missingCount != null && missingCount > 0) {
                if (RecordingManager.isBackfilling.value != true) {
                    binding.chartStatsLabel.text = "GAP: $missingCount missing samples detected"
                    binding.chartStatsLabel.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_warn))
                }
            } else if (RecordingManager.isBackfilling.value != true) {
                binding.chartStatsLabel.text = "1 Hz Stream"
                binding.chartStatsLabel.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_ok))
            }
        }

        RecordingManager.backfillStatus.observe(viewLifecycleOwner) { status ->
            if (status.isNotBlank()) {
                binding.chartStatsLabel.text = status
                val isDone = status.startsWith("Recovered")
                binding.chartStatsLabel.setTextColor(
                    ContextCompat.getColor(
                        requireContext(),
                        if (isDone) R.color.accent_ok else R.color.accent_warn
                    )
                )
            }
        }
    }

    private fun updateDashboard(data: TelemetryData) {
        if (_binding == null) return
        val ctx = context ?: return
        lastPacketTimeMs = System.currentTimeMillis()

        val colorOk = ContextCompat.getColor(ctx, R.color.accent_ok)
        val colorErr = ContextCompat.getColor(ctx, R.color.accent_err)
        val colorWarn = ContextCompat.getColor(ctx, R.color.accent_warn)

        val isF = mainActivity.settings.tempUnit == "F"
        val topOff = mainActivity.settings.topOffset
        val midOff = mainActivity.settings.midOffset
        val botOff = mainActivity.settings.botOffset

        // Temperatures in Celsius (raw + offset) or null
        val topCalibrated = data.topCelsius()?.let { (it + topOff).toFloat() }
        val midCalibrated = data.midCelsius()?.let { (it + midOff).toFloat() }
        val botCalibrated = data.botCelsius()?.let { (it + botOff).toFloat() }

        // Feed sample to chart view (nulls render as broken lines, not 0)
        binding.tempChart.addSample(
            top = if (data.topStatus == "OK") topCalibrated else null,
            mid = if (data.midStatus == "OK") midCalibrated else null,
            bot = if (data.botStatus == "OK") botCalibrated else null,
            fahrenheit = isF
        )

        // ── Realtime IST Clock / GNSS atomic sync indicator ──
        if (data.timeSource == "GNSS_UTC" && data.utcEpochMs > 0) {
            binding.istSyncSource.text = "GNSS ATOMIC SYNC"
            binding.istSyncSource.setTextColor(colorOk)
            val gpsDate = Date(data.utcEpochMs)
            binding.gnssTimeIst.text = "${istGpsFormat.format(gpsDate)} IST"
        } else if (data.timeSource == "RECONSTRUCTED") {
            binding.istSyncSource.text = "RECONSTRUCTED TIME"
            binding.istSyncSource.setTextColor(colorWarn)
            binding.gnssTimeIst.text = "Reconstructed"
        } else {
            binding.istSyncSource.text = "NO TIME FIX"
            binding.istSyncSource.setTextColor(colorErr)
            binding.gnssTimeIst.text = "Searching..."
        }

        fun fmt(c: Float) = if (isF) String.format(Locale.US, "%.1f °F", (c * 9f / 5f) + 32f) else String.format(Locale.US, "%.1f °C", c)

        // ── Per-Channel Status Handling (OK, OPEN, FAULT, SATURATED, STALE) ──
        renderProbeStatus(
            status = data.topStatus,
            calibratedVal = topCalibrated,
            offset = topOff,
            valueView = binding.topValue,
            statusView = binding.topStatus,
            colorOk = colorOk,
            colorErr = colorErr,
            colorWarn = colorWarn,
            fmt = ::fmt
        )

        renderProbeStatus(
            status = data.midStatus,
            calibratedVal = midCalibrated,
            offset = midOff,
            valueView = binding.midValue,
            statusView = binding.midStatus,
            colorOk = colorOk,
            colorErr = colorErr,
            colorWarn = colorWarn,
            fmt = ::fmt
        )

        renderProbeStatus(
            status = data.botStatus,
            calibratedVal = botCalibrated,
            offset = botOff,
            valueView = binding.botValue,
            statusView = binding.botStatus,
            colorOk = colorOk,
            colorErr = colorErr,
            colorWarn = colorWarn,
            fmt = ::fmt
        )

        // ── Kiln State & Firmware State Alert Trigger ──
        binding.kilnStateChip.text = data.state
        val chipBgColor = when (data.state) {
            "ACTIVE" -> R.color.accent_err
            "PREHEATING" -> R.color.accent_warn
            "COOLDOWN" -> R.color.md_primary_container
            "COMPLETE" -> R.color.accent_ok
            else -> R.color.md_surface_variant
        }
        binding.kilnStateChip.setChipBackgroundColorResource(chipBgColor)

        // State change alerts (strictly driven by firmware state machine, NOT a separate 60°C check)
        if (data.state != lastObservedState) {
            handleStateChangeAlert(data.state)
            lastObservedState = data.state
        }

        // ── GNSS Coordinates & Quality ──
        if (data.latUdeg != null && data.lonUdeg != null) {
            binding.gnssFix.text = getString(R.string.gps_fixed)
            binding.gnssFix.setTextColor(colorOk)
            binding.gnssLat.text = String.format(Locale.US, "%.6f", data.latDecimal())
            binding.gnssLon.text = String.format(Locale.US, "%.6f", data.lonDecimal())
        } else {
            binding.gnssFix.text = getString(R.string.gps_searching)
            binding.gnssFix.setTextColor(colorWarn)
            binding.gnssLat.text = "—"
            binding.gnssLon.text = "—"
        }
        binding.gnssSat.text = "${data.satellites} sats"

        // ── System Uptime ──
        val uptimeSecs = data.uptime
        val hours = uptimeSecs / 3600
        val mins = (uptimeSecs % 3600) / 60
        val secs = uptimeSecs % 60
        binding.uptimeValue.text = if (hours > 0) {
            String.format(Locale.US, "%dh %02dm %02ds", hours, mins, secs)
        } else if (mins > 0) {
            String.format(Locale.US, "%dm %02ds", mins, secs)
        } else {
            "${secs}s"
        }
    }

    private fun renderProbeStatus(
        status: String,
        calibratedVal: Float?,
        offset: Float,
        valueView: android.widget.TextView,
        statusView: android.widget.TextView,
        colorOk: Int,
        colorErr: Int,
        colorWarn: Int,
        fmt: (Float) -> String
    ) {
        when (status) {
            "OK" -> {
                if (calibratedVal != null) {
                    valueView.text = fmt(calibratedVal)
                    statusView.text = if (offset != 0f) String.format(Locale.US, "CAL (%+.1f°)", offset) else "OK"
                    statusView.setTextColor(colorOk)
                } else {
                    valueView.text = "—"
                    statusView.text = "FAULT"
                    statusView.setTextColor(colorErr)
                }
            }
            "OPEN" -> {
                valueView.text = "OPEN"
                statusView.text = "DISCONNECTED"
                statusView.setTextColor(colorErr)
            }
            "FAULT", "BUS_FAULT" -> {
                valueView.text = "—"
                statusView.text = "FAULT"
                statusView.setTextColor(colorErr)
            }
            "SATURATED" -> {
                valueView.text = "OVER"
                statusView.text = "SATURATED"
                statusView.setTextColor(colorWarn)
            }
            "STALE" -> {
                valueView.text = calibratedVal?.let(fmt) ?: "—"
                statusView.text = "STALE"
                statusView.setTextColor(colorWarn)
            }
            else -> {
                valueView.text = "—"
                statusView.text = status
                statusView.setTextColor(colorWarn)
            }
        }
    }

    private fun handleStateChangeAlert(newState: String) {
        val settings = mainActivity.settings
        if (!settings.vibrationEnabled) return

        val shouldAlert = (newState == "ACTIVE" && settings.alertOnActiveState) ||
                (newState == "COOLDOWN" && settings.alertOnCooldownState)

        if (shouldAlert) {
            vibrateAlert()
        }
    }

    private fun vibrateAlert() {
        try {
            val ctx = requireContext()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vibratorManager = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vibratorManager?.defaultVibrator?.vibrate(
                    VibrationEffect.createWaveform(longArrayOf(0, 300, 200, 300), -1)
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                @Suppress("DEPRECATION")
                vibrator?.vibrate(longArrayOf(0, 300, 200, 300), -1)
            }
        } catch (e: Exception) {
            // Ignore vibration permission failures
        }
    }

    override fun onResume() {
        super.onResume()
        clockHandler.removeCallbacks(clockRunnable)
        clockHandler.post(clockRunnable)
        mainActivity.telemetryLive.value?.let {
            updateDashboard(it)
        }
    }

    override fun onPause() {
        super.onPause()
        clockHandler.removeCallbacks(clockRunnable)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        clockHandler.removeCallbacks(clockRunnable)
        _binding = null
    }
}
