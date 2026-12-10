/*
 * RecordingManager.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Session recording manager enforcing data integrity:
 *  - Sessions keyed by (deviceId, batchId)
 *  - Database samples unique on (deviceId, batchId, seq)
 *  - Sequence number gap detection with missing sample count
 *  - Raw temperature values preserved un-altered in quarter-degrees
 *  - Offsets stored alongside samples for display/export correction only
 *
 * File: app/src/main/java/com/krishe/carbon/data/RecordingManager.kt
 */

package com.krishe.carbon.data

import android.content.Context
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.*
import kotlin.math.roundToInt

object RecordingManager {

    private const val TAG = "RecordingManager"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _isRecording = MutableLiveData(false)
    val isRecording: LiveData<Boolean> = _isRecording

    private val _liveSampleCount = MutableLiveData(0)
    val liveSampleCount: LiveData<Int> = _liveSampleCount

    private val _gapDetected = MutableLiveData<Int?>(null) // null = no gap, Int = missing sample count
    val gapDetected: LiveData<Int?> = _gapDetected

    private val _totalMissingSamples = MutableLiveData(0)
    val totalMissingSamples: LiveData<Int> = _totalMissingSamples

    private val _backfillStatus = MutableLiveData<String>("")
    val backfillStatus: LiveData<String> = _backfillStatus

    private val _isBackfilling = MutableLiveData(false)
    val isBackfilling: LiveData<Boolean> = _isBackfilling

    @Volatile
    private var pendingBackfillTargetSeq: Long? = null
    @Volatile
    private var backfillExpectedCount: Int = 0
    @Volatile
    private var backfillReceivedCount: Int = 0

    @Volatile
    var currentSessionId: Long? = null
        private set

    @Volatile
    var currentDeviceId: String = ""
        private set

    @Volatile
    var currentBatchId: String = "NONE"
        private set

    fun init(context: Context) {
        val prefs = context.getSharedPreferences("krishe_recording_prefs", Context.MODE_PRIVATE)
        val wasRecording = prefs.getBoolean("is_recording_active", false)
        val settings = KrisheSettings(context)
        if (wasRecording || settings.autoRecordOnConnect) {
            _isRecording.postValue(true)
        }
    }

    fun startRecording(context: Context, deviceId: String = "", batchId: String = "NONE") {
        val prefs = context.getSharedPreferences("krishe_recording_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("is_recording_active", true).apply()

        scope.launch {
            val dao = SessionDatabase.getInstance(context).sessionDao()
            val existing = if (deviceId.isNotBlank() && batchId != "NONE") {
                dao.getSessionByBatch(deviceId, batchId)
            } else null

            val sessionId = if (existing != null) {
                existing.id
            } else {
                val newSession = Session(
                    deviceId = deviceId,
                    batchId = batchId,
                    startTime = System.currentTimeMillis()
                )
                dao.insertSession(newSession)
            }

            currentSessionId = sessionId
            currentDeviceId = deviceId
            currentBatchId = batchId
            _liveSampleCount.postValue(dao.getSampleCount(sessionId))
            _isRecording.postValue(true)
            _gapDetected.postValue(null)
            _totalMissingSamples.postValue(0)
            Log.i(TAG, "Recording started for session $sessionId ($deviceId / $batchId)")
        }
    }

    fun stopRecording(context: Context) {
        val prefs = context.getSharedPreferences("krishe_recording_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("is_recording_active", false).apply()

        val id = currentSessionId
        scope.launch {
            if (id != null) {
                val dao = SessionDatabase.getInstance(context).sessionDao()
                val session = dao.getSession(id)
                if (session != null) {
                    val count = dao.getSampleCount(id)
                    dao.updateSession(
                        session.copy(
                            endTime = System.currentTimeMillis(),
                            sampleCount = count
                        )
                    )
                }
            }
            currentSessionId = null
            _isRecording.postValue(false)
            _isBackfilling.postValue(false)
            _backfillStatus.postValue("")
            Log.i(TAG, "Recording stopped")
        }
    }

    fun recordSample(context: Context, data: TelemetryData) {
        val settings = KrisheSettings(context)
        val isHeating = data.state == "PREHEATING" || data.state == "ACTIVE" ||
                (data.topCelsius()?.let { it >= 50.0 } == true) ||
                (data.midCelsius()?.let { it >= 50.0 } == true) ||
                (data.botCelsius()?.let { it >= 50.0 } == true)

        val recordingActive = _isRecording.value == true ||
                settings.autoRecordOnConnect ||
                (isHeating && settings.autoRecordOnHeating)

        if (!recordingActive) return

        if (_isRecording.value != true) {
            _isRecording.postValue(true)
        }

        scope.launch {
            val dao = SessionDatabase.getInstance(context).sessionDao()

            // Resolve session by (deviceId, batchId)
            val dId = if (data.deviceId.isNotBlank()) data.deviceId else currentDeviceId
            val bId = if (data.batchId.isNotBlank() && data.batchId != "NONE") data.batchId else currentBatchId

            var sId = currentSessionId
            if (sId == null || dId != currentDeviceId || (bId != currentBatchId && bId != "NONE")) {
                val existing = dao.getSessionByBatch(dId, bId)
                sId = if (existing != null) {
                    existing.id
                } else {
                    dao.insertSession(
                        Session(
                            deviceId = dId,
                            batchId = bId,
                            startTime = System.currentTimeMillis(),
                            firmwareVersion = data.firmware
                        )
                    )
                }
                currentSessionId = sId
                currentDeviceId = dId
                currentBatchId = bId
            }

            // Sequence Gap Detection
            var isGap = false
            var missingCount = 0
            if (data.seq > 0) {
                val lastSeq = dao.getLastSeqForBatch(dId, bId)
                if (lastSeq != null && data.seq > lastSeq + 1) {
                    missingCount = (data.seq - lastSeq - 1).toInt()
                    isGap = true
                    Log.w(TAG, "Gap detected in telemetry! Prev seq: $lastSeq, New seq: ${data.seq}. Missing $missingCount samples.")
                    _gapDetected.postValue(missingCount)
                    _totalMissingSamples.postValue((_totalMissingSamples.value ?: 0) + missingCount)

                    // Automatically request backfill from device flash
                    val fromSeq = lastSeq + 1
                    val toSeq = data.seq - 1
                    requestBackfill(fromSeq, toSeq, data.seq)
                }
            }

            // Read current calibration offsets from settings (limit [-10.0, +10.0] enforced)
            val topOffsetQdeg = (settings.topOffset * 4.0f).roundToInt()
            val midOffsetQdeg = (settings.midOffset * 4.0f).roundToInt()
            val botOffsetQdeg = (settings.botOffset * 4.0f).roundToInt()

            val sample = TelemetrySample(
                sessionId = sId,
                deviceId = dId,
                batchId = bId,
                seq = data.seq,
                deviceUtcMs = if (data.utcEpochMs > 0) data.utcEpochMs else null,
                timeSource = data.timeSource,
                phoneRxTimeMs = data.phoneRxTimeMs,
                state = data.state,
                topRawQdeg = data.topRawQdeg,
                midRawQdeg = data.midRawQdeg,
                botRawQdeg = data.botRawQdeg,
                topOffsetQdeg = topOffsetQdeg,
                midOffsetQdeg = midOffsetQdeg,
                botOffsetQdeg = botOffsetQdeg,
                topStatus = data.topStatus,
                midStatus = data.midStatus,
                botStatus = data.botStatus,
                topFiltered = data.topFiltered,
                midFiltered = data.midFiltered,
                botFiltered = data.botFiltered,
                latUdeg = data.latUdeg,
                lonUdeg = data.lonUdeg,
                satellites = data.satellites,
                dropCount = data.dropCount,
                sessionDegraded = data.sessionDegraded,
                uptime = data.uptime,
                isGap = isGap,
                missingSampleCount = missingCount
            )

            val insertedId = dao.insertSample(sample)
            if (insertedId > 0) {
                val count = dao.getSampleCount(sId)
                _liveSampleCount.postValue(count)
            }
        }
    }

    fun requestBackfill(fromSeq: Long, toSeq: Long, resumeSeq: Long) {
        pendingBackfillTargetSeq = resumeSeq
        backfillExpectedCount = (toSeq - fromSeq + 1).toInt()
        backfillReceivedCount = 0
        _isBackfilling.postValue(true)
        _backfillStatus.postValue("Flash recovery: 0/$backfillExpectedCount retrieved")

        try {
            val cmd = "{\"cmd\":\"backfill\",\"from\":$fromSeq,\"to\":$toSeq}"
            com.krishe.carbon.KrisheApplication.instance.bleManager.sendCommand(cmd)
            Log.i(TAG, "Triggered flash backfill for range [$fromSeq, $toSeq] ($backfillExpectedCount samples)")
        } catch (e: Exception) {
            Log.e(TAG, "Error sending backfill command: ${e.message}")
        }
    }

    fun recordHistorySample(context: Context, data: TelemetryData) {
        scope.launch {
            val dao = SessionDatabase.getInstance(context).sessionDao()
            val dId = if (data.deviceId.isNotBlank()) data.deviceId else currentDeviceId
            val bId = if (data.batchId.isNotBlank() && data.batchId != "NONE") data.batchId else currentBatchId

            var sId = currentSessionId
            if (sId == null) {
                val existing = dao.getSessionByBatch(dId, bId)
                if (existing != null) {
                    sId = existing.id
                    currentSessionId = sId
                    currentDeviceId = dId
                    currentBatchId = bId
                } else {
                    return@launch
                }
            }

            val settings = KrisheSettings(context)
            val topOffsetQdeg = (settings.topOffset * 4.0f).roundToInt()
            val midOffsetQdeg = (settings.midOffset * 4.0f).roundToInt()
            val botOffsetQdeg = (settings.botOffset * 4.0f).roundToInt()

            val sample = TelemetrySample(
                sessionId = sId,
                deviceId = dId,
                batchId = bId,
                seq = data.seq,
                deviceUtcMs = if (data.utcEpochMs > 0) data.utcEpochMs else null,
                timeSource = data.timeSource,
                phoneRxTimeMs = data.phoneRxTimeMs,
                state = data.state,
                topRawQdeg = data.topRawQdeg,
                midRawQdeg = data.midRawQdeg,
                botRawQdeg = data.botRawQdeg,
                topOffsetQdeg = topOffsetQdeg,
                midOffsetQdeg = midOffsetQdeg,
                botOffsetQdeg = botOffsetQdeg,
                topStatus = data.topStatus,
                midStatus = data.midStatus,
                botStatus = data.botStatus,
                topFiltered = data.topFiltered,
                midFiltered = data.midFiltered,
                botFiltered = data.botFiltered,
                latUdeg = data.latUdeg,
                lonUdeg = data.lonUdeg,
                satellites = data.satellites,
                dropCount = data.dropCount,
                sessionDegraded = data.sessionDegraded,
                uptime = data.uptime,
                isGap = false,
                missingSampleCount = 0
            )

            val insertedId = dao.insertSample(sample)
            if (insertedId > 0) {
                backfillReceivedCount++
                val count = dao.getSampleCount(sId)
                _liveSampleCount.postValue(count)
                _backfillStatus.postValue("Flash recovery: $backfillReceivedCount/$backfillExpectedCount retrieved")

                val target = pendingBackfillTargetSeq
                if (backfillReceivedCount >= backfillExpectedCount || (target != null && data.seq >= (target - 1))) {
                    target?.let { tSeq ->
                        dao.clearGapFlag(dId, bId, tSeq)
                    }
                    _isBackfilling.postValue(false)
                    _gapDetected.postValue(null)
                    _backfillStatus.postValue("Recovered $backfillReceivedCount records from flash")
                    Log.i(TAG, "Flash backfill complete: $backfillReceivedCount records saved to database.")
                }
            }
        }
    }
}
