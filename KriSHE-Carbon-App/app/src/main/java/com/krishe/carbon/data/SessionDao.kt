/*
 * SessionDao.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Room DAO for sessions and samples.  Schema version 3.
 *
 * File: app/src/main/java/com/krishe/carbon/data/SessionDao.kt
 */

package com.krishe.carbon.data

import androidx.lifecycle.LiveData
import androidx.room.*

@Dao
interface SessionDao {

    // ── Sessions ──────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSession(session: Session): Long

    @Update
    suspend fun updateSession(session: Session)

    @Query("SELECT * FROM sessions ORDER BY startTime DESC")
    fun getAllSessions(): LiveData<List<Session>>

    @Query("SELECT * FROM sessions ORDER BY startTime DESC")
    suspend fun getAllSessionsList(): List<Session>

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun getSession(sessionId: Long): Session?

    @Query("SELECT * FROM sessions WHERE deviceId = :deviceId AND batchId = :batchId LIMIT 1")
    suspend fun getSessionByBatch(deviceId: String, batchId: String): Session?

    @Query("DELETE FROM sessions")
    suspend fun deleteAllSessions()

    // ── Samples ───────────────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSample(sample: TelemetrySample): Long

    @Query(
        """SELECT * FROM samples
           WHERE sessionId = :sessionId
           ORDER BY seq ASC"""
    )
    suspend fun getSamplesForSession(sessionId: Long): List<TelemetrySample>

    @Query(
        """SELECT COUNT(*) FROM samples WHERE sessionId = :sessionId"""
    )
    suspend fun getSampleCount(sessionId: Long): Int

    @Query(
        """SELECT MAX(seq) FROM samples
           WHERE deviceId = :deviceId AND batchId = :batchId"""
    )
    suspend fun getLastSeqForBatch(deviceId: String, batchId: String): Long?

    @Query(
        """UPDATE samples SET isGap = 0, missingSampleCount = 0
           WHERE deviceId = :deviceId AND batchId = :batchId AND seq = :seq"""
    )
    suspend fun clearGapFlag(deviceId: String, batchId: String, seq: Long)

    @Query("DELETE FROM samples")
    suspend fun deleteAllSamples()

    @Query("SELECT COUNT(*) FROM samples")
    suspend fun getTotalSampleCount(): Int

    @Query("SELECT COUNT(*) FROM sessions")
    suspend fun getTotalSessionCount(): Int
}
