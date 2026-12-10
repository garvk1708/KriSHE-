/*
 * SettingsFragment.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * App configuration, calibration offset controls, audit log viewer,
 * and guarded database wipe with typed confirmation and pre-wipe backup export.
 *
 * File: app/src/main/java/com/krishe/carbon/ui/settings/SettingsFragment.kt
 */

package com.krishe.carbon.ui.settings

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.krishe.carbon.MainActivity
import com.krishe.carbon.R
import com.krishe.carbon.data.KrisheSettings
import com.krishe.carbon.data.SessionDatabase
import com.krishe.carbon.databinding.FragmentSettingsBinding
import com.krishe.carbon.util.CsvExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

    private val mainActivity: MainActivity
        get() = requireActivity() as MainActivity

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        loadSettings()
        updateConnectionStateUi()
        updateStorageStats()

        mainActivity.connectionState.observe(viewLifecycleOwner) {
            updateConnectionStateUi()
        }
        mainActivity.connectionMode.observe(viewLifecycleOwner) {
            updateConnectionStateUi()
        }

        binding.settingsModeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                mainActivity.settings.connectionMode = if (checkedId == R.id.btnModeBle) "BLE" else "WIFI"
            }
        }

        binding.tempUnitToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val unit = if (checkedId == R.id.btnUnitF) "F" else "C"
                mainActivity.settings.tempUnit = unit
                Toast.makeText(requireContext(), "Display unit set to ${if (unit == "F") "Fahrenheit (°F)" else "Celsius (°C)"}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.pollIntervalToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val interval = when (checkedId) {
                    R.id.btnPoll500 -> 500L
                    R.id.btnPoll2000 -> 2000L
                    else -> 1000L
                }
                mainActivity.settings.pollIntervalMs = interval
            }
        }

        binding.btnApplyOffsets.setOnClickListener {
            applyOffsets()
        }

        binding.btnDisconnectActive.setOnClickListener {
            mainActivity.disconnectAll()
            Toast.makeText(requireContext(), "Disconnected from device", Toast.LENGTH_SHORT).show()
        }

        // Guarded Database Wipe:
        // 1. Prompts for typed confirmation phrase "WIPE DATA"
        // 2. Automatically exports all sessions to CSV first
        // 3. Aborts immediately without deleting anything if export fails
        binding.btnClearDatabase.setOnClickListener {
            showGuardedWipeDialog()
        }

        binding.btnTestPing.setOnClickListener {
            testApiConnection()
        }

        binding.btnSaveSettings.setOnClickListener {
            saveSettings()
        }

        binding.btnResetDefaults.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Reset Settings")
                .setMessage("Restore all preferences and calibration offsets to default values?")
                .setPositiveButton("Reset") { _, _ ->
                    mainActivity.settings.resetToDefaults()
                    loadSettings()
                    Toast.makeText(requireContext(), "Settings restored to defaults", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun showGuardedWipeDialog() {
        val input = EditText(requireContext()).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "Type WIPE DATA to confirm"
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Wipe Telemetry Database")
            .setMessage("All sessions will be automatically backed up to Downloads before deletion. Type 'WIPE DATA' to proceed:")
            .setView(input)
            .setPositiveButton("Export & Wipe") { _, _ ->
                val phrase = input.text.toString().trim()
                if (phrase == "WIPE DATA") {
                    executeBackupAndWipe()
                } else {
                    Toast.makeText(requireContext(), "Confirmation phrase incorrect. Wipe aborted.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun executeBackupAndWipe() {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = SessionDatabase.getInstance(requireContext())
            val dao = db.sessionDao()
            val totalSessions = dao.getTotalSessionCount()

            if (totalSessions > 0) {
                // Perform backup export first
                val sessions = dao.getAllSessionsList()
                var backupSuccess = true

                for (s in sessions) {
                    val samples = dao.getSamplesForSession(s.id)
                    if (samples.isNotEmpty()) {
                        val exported = CsvExporter.export(requireContext(), s, samples)
                        if (exported == null) {
                            backupSuccess = false
                            break
                        }
                    }
                }

                if (!backupSuccess) {
                    withContext(Dispatchers.Main) {
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle("Wipe Aborted")
                            .setMessage("Failed to create pre-wipe CSV backup in Downloads. Database was NOT modified.")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                    return@launch
                }
            }

            // Wipe database after verified export
            dao.deleteAllSamples()
            dao.deleteAllSessions()

            withContext(Dispatchers.Main) {
                updateStorageStats()
                Toast.makeText(requireContext(), "Backup exported. Database wiped clean.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateConnectionStateUi() {
        if (_binding == null) return
        val connected = mainActivity.connectionState.value == true
        val mode = mainActivity.connectionMode.value ?: ""

        if (connected) {
            binding.settingsConnStatus.text = "CONNECTED ($mode)"
            binding.settingsConnStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_ok))
            binding.btnDisconnectActive.isEnabled = true
        } else {
            binding.settingsConnStatus.text = "DISCONNECTED"
            binding.settingsConnStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_warn))
            binding.btnDisconnectActive.isEnabled = false
        }
    }

    private fun updateStorageStats() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = SessionDatabase.getInstance(requireContext())
                val count = db.sessionDao().getTotalSessionCount()
                withContext(Dispatchers.Main) {
                    if (_binding != null) {
                        binding.storageSummaryText.text = "$count sessions stored in persistent SQLite database"
                    }
                }
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun loadSettings() {
        val s = mainActivity.settings

        if (s.connectionMode == "BLE") {
            binding.btnModeBle.isChecked = true
        } else {
            binding.btnModeWifi.isChecked = true
        }

        binding.etApiUrl.setText(s.apiUrl)
        binding.etSsid.setText(s.apSsid)
        binding.etPass.setText(s.apPass)

        when (s.pollIntervalMs) {
            500L -> binding.btnPoll500.isChecked = true
            2000L -> binding.btnPoll2000.isChecked = true
            else -> binding.btnPoll1000.isChecked = true
        }

        if (s.tempUnit == "F") {
            binding.btnUnitF.isChecked = true
        } else {
            binding.btnUnitC.isChecked = true
        }

        binding.etOffsetTop.setText(String.format(Locale.US, "%.1f", s.topOffset))
        binding.etOffsetMid.setText(String.format(Locale.US, "%.1f", s.midOffset))
        binding.etOffsetBot.setText(String.format(Locale.US, "%.1f", s.botOffset))

        binding.switchAutoRecordHeating.isChecked = s.autoRecordOnHeating
        binding.switchAutoRecordConnect.isChecked = s.autoRecordOnConnect
        binding.switchActiveAlert.isChecked = s.alertOnActiveState
        binding.switchCooldownAlert.isChecked = s.alertOnCooldownState
        binding.switchVibration.isChecked = s.vibrationEnabled
        binding.etHighTempAlert.setText(String.format(Locale.US, "%.1f", s.highTempAlertThreshold))
    }

    private fun applyOffsets() {
        val s = mainActivity.settings
        val top = binding.etOffsetTop.text?.toString()?.toFloatOrNull() ?: 0f
        val mid = binding.etOffsetMid.text?.toString()?.toFloatOrNull() ?: 0f
        val bot = binding.etOffsetBot.text?.toString()?.toFloatOrNull() ?: 0f

        // Offsets clamped to [-10.0, +10.0] automatically in setter
        s.topOffset = top
        s.midOffset = mid
        s.botOffset = bot

        // Sync back clamped values to fields
        binding.etOffsetTop.setText(String.format(Locale.US, "%.1f", s.topOffset))
        binding.etOffsetMid.setText(String.format(Locale.US, "%.1f", s.midOffset))
        binding.etOffsetBot.setText(String.format(Locale.US, "%.1f", s.botOffset))

        Toast.makeText(
            requireContext(),
            "Offsets applied: Top=${s.topOffset}°C, Mid=${s.midOffset}°C, Bot=${s.botOffset}°C",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun saveSettings() {
        val s = mainActivity.settings

        s.connectionMode = if (binding.btnModeBle.isChecked) "BLE" else "WIFI"
        s.apiUrl = binding.etApiUrl.text?.toString()?.trim() ?: s.apiUrl
        s.apSsid = binding.etSsid.text?.toString()?.trim() ?: s.apSsid
        s.apPass = binding.etPass.text?.toString() ?: s.apPass

        s.pollIntervalMs = when {
            binding.btnPoll500.isChecked -> 500L
            binding.btnPoll2000.isChecked -> 2000L
            else -> 1000L
        }

        s.tempUnit = if (binding.btnUnitF.isChecked) "F" else "C"

        applyOffsets()

        s.autoRecordOnHeating = binding.switchAutoRecordHeating.isChecked
        s.autoRecordOnConnect = binding.switchAutoRecordConnect.isChecked
        s.alertOnActiveState = binding.switchActiveAlert.isChecked
        s.alertOnCooldownState = binding.switchCooldownAlert.isChecked
        s.vibrationEnabled = binding.switchVibration.isChecked
        s.highTempAlertThreshold = binding.etHighTempAlert.text?.toString()?.toFloatOrNull() ?: 350f

        Toast.makeText(requireContext(), "All settings saved successfully", Toast.LENGTH_SHORT).show()
    }

    private fun testApiConnection() {
        val testUrl = binding.etApiUrl.text?.toString()?.trim() ?: return
        binding.btnTestPing.isEnabled = false
        binding.btnTestPing.text = "Pinging..."

        lifecycleScope.launch(Dispatchers.IO) {
            val startMs = System.currentTimeMillis()
            var success = false
            var message = ""
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(3, TimeUnit.SECONDS)
                    .build()

                val request = Request.Builder().url(testUrl).get().build()
                val response = client.newCall(request).execute()
                val latency = System.currentTimeMillis() - startMs
                if (response.isSuccessful) {
                    success = true
                    val body = response.body?.string() ?: ""
                    message = "Success (HTTP ${response.code})\nLatency: ${latency}ms\nResponse size: ${body.length} bytes\nEndpoint: $testUrl"
                } else {
                    message = "Server returned HTTP ${response.code}\nEndpoint: $testUrl"
                }
            } catch (e: Exception) {
                message = "Connection failed:\n${e.localizedMessage ?: e.message}\nMake sure phone is connected to ${mainActivity.settings.apSsid} Wi-Fi."
            }

            withContext(Dispatchers.Main) {
                if (_binding != null) {
                    binding.btnTestPing.isEnabled = true
                    binding.btnTestPing.text = "Ping Status API"

                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(if (success) "Connection Test: OK" else "Connection Test: Failed")
                        .setMessage(message)
                        .setPositiveButton("Close", null)
                        .show()
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
