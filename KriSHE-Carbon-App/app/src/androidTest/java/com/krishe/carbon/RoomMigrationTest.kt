/*
 * RoomMigrationTest.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Android instrumentation test verifying that Room migration from Schema 2 to 3
 * preserves existing sessions and converts old sample rows without data loss.
 *
 * File: app/src/androidTest/java/com/krishe/carbon/RoomMigrationTest.kt
 */

package com.krishe.carbon

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.krishe.carbon.data.SessionDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomMigrationTest {

    private val TEST_DB = "migration-test-db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SessionDatabase::class.java.canonicalName,
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    fun migrate2To3_PreservesExistingSessionData() {
        // Step 1: Create DB at version 2 and insert sample data using SQL
        var db = helper.createDatabase(TEST_DB, 2)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                startTime INTEGER NOT NULL,
                endTime INTEGER,
                sampleCount INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS samples (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                sessionId INTEGER NOT NULL,
                timestamp INTEGER NOT NULL,
                state TEXT NOT NULL,
                topTemp REAL NOT NULL,
                midTemp REAL NOT NULL,
                botTemp REAL NOT NULL,
                topValid INTEGER NOT NULL,
                midValid INTEGER NOT NULL,
                botValid INTEGER NOT NULL,
                topOpen INTEGER NOT NULL,
                midOpen INTEGER NOT NULL,
                botOpen INTEGER NOT NULL,
                topRate REAL NOT NULL,
                midRate REAL NOT NULL,
                botRate REAL NOT NULL,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                gpsValid INTEGER NOT NULL,
                satellites INTEGER NOT NULL,
                uptime INTEGER NOT NULL
            )
        """)

        // Insert legacy session and sample
        db.execSQL("INSERT INTO sessions (id, startTime, sampleCount) VALUES (1, 1776500000000, 1)")
        db.execSQL("""
            INSERT INTO samples (
                id, sessionId, timestamp, state,
                topTemp, midTemp, botTemp,
                topValid, midValid, botValid,
                topOpen, midOpen, botOpen,
                topRate, midRate, botRate,
                latitude, longitude, gpsValid,
                satellites, uptime
            ) VALUES (
                101, 1, 1776500001000, 'ACTIVE',
                250.0, 200.0, 150.0,
                1, 1, 1,
                0, 0, 0,
                0.5, 0.2, 0.1,
                12.9716, 77.5946, 1,
                8, 3600
            )
        """)
        db.close()

        // Step 2: Run migration to Schema 3
        db = helper.runMigrationsAndValidate(TEST_DB, 3, true, SessionDatabase.MIGRATION_2_3)

        // Step 3: Validate migrated schema and data
        val cursorSession = db.query("SELECT id, startTime, deviceId, batchId FROM sessions WHERE id = 1")
        assertTrue("Migrated session must exist", cursorSession.moveToFirst())
        assertEquals(1L, cursorSession.getLong(0))
        assertEquals(1776500000000L, cursorSession.getLong(1))
        assertEquals("", cursorSession.getString(2)) // default empty deviceId
        assertEquals("NONE", cursorSession.getString(3)) // default batchId
        cursorSession.close()

        val cursorSample = db.query("SELECT id, sessionId, topRawQdeg, midRawQdeg, botRawQdeg, latUdeg, state FROM samples WHERE id = 101")
        assertTrue("Migrated sample must exist", cursorSample.moveToFirst())
        assertEquals(101L, cursorSample.getLong(0))
        assertEquals(1L, cursorSample.getLong(1))
        // 250.0°C * 4 = 1000 qdeg
        assertEquals(1000, cursorSample.getInt(2))
        // 200.0°C * 4 = 800 qdeg
        assertEquals(800, cursorSample.getInt(3))
        // 150.0°C * 4 = 600 qdeg
        assertEquals(600, cursorSample.getInt(4))
        // 12.9716 * 1_000_000 = 12971600 udeg
        assertEquals(12971600L, cursorSample.getLong(5))
        assertEquals("ACTIVE", cursorSample.getString(6))
        cursorSample.close()
    }
}
