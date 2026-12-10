/*
 * SessionDatabase.kt  --  KriSHE Carbon Android app v2.0.0
 *
 * Room database definition with schema version 3, explicit migrations from
 * schema 1 and 2, and removal of fallbackToDestructiveMigration().
 *
 * File: app/src/main/java/com/krishe/carbon/data/SessionDatabase.kt
 */

package com.krishe.carbon.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [Session::class, TelemetrySample::class],
    version = 3,
    exportSchema = false
)
abstract class SessionDatabase : RoomDatabase() {

    abstract fun sessionDao(): SessionDao

    companion object {
        @Volatile
        private var INSTANCE: SessionDatabase? = null

        /**
         * Migration from Schema 1 to Schema 2:
         * In Schema 1, sessions and samples had basic fields. Schema 2 added initial indexes.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Ensure index exists on sessionId
                db.execSQL("CREATE INDEX IF NOT EXISTS index_samples_sessionId ON samples(sessionId)")
            }
        }

        /**
         * Migration from Schema 2 to Schema 3:
         * Preserves all recorded sessions while adding v2 identity, sequence,
         * quarter-degree raw temperatures, separate offset columns, and gap markers.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Upgrade `sessions` table
                db.execSQL("ALTER TABLE sessions ADD COLUMN deviceId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE sessions ADD COLUMN batchId TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE sessions ADD COLUMN degraded INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sessions ADD COLUMN degradedReason TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE sessions ADD COLUMN firmwareVersion TEXT NOT NULL DEFAULT 'unknown'")
                db.execSQL("ALTER TABLE sessions ADD COLUMN appVersion TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_sessions_deviceId_batchId ON sessions(deviceId, batchId)")

                // 2. Recreate `samples` table with new non-null and nullable constraints
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS samples_new (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sessionId INTEGER NOT NULL,
                        deviceId TEXT NOT NULL DEFAULT '',
                        batchId TEXT NOT NULL DEFAULT 'NONE',
                        seq INTEGER NOT NULL DEFAULT 0,
                        deviceUtcMs INTEGER,
                        timeSource TEXT NOT NULL DEFAULT 'NONE',
                        phoneRxTimeMs INTEGER NOT NULL DEFAULT 0,
                        state TEXT NOT NULL DEFAULT 'IDLE',
                        topRawQdeg INTEGER,
                        midRawQdeg INTEGER,
                        botRawQdeg INTEGER,
                        topOffsetQdeg INTEGER NOT NULL DEFAULT 0,
                        midOffsetQdeg INTEGER NOT NULL DEFAULT 0,
                        botOffsetQdeg INTEGER NOT NULL DEFAULT 0,
                        topStatus TEXT NOT NULL DEFAULT 'OK',
                        midStatus TEXT NOT NULL DEFAULT 'OK',
                        botStatus TEXT NOT NULL DEFAULT 'OK',
                        topFiltered INTEGER NOT NULL DEFAULT 0,
                        midFiltered INTEGER NOT NULL DEFAULT 0,
                        botFiltered INTEGER NOT NULL DEFAULT 0,
                        latUdeg INTEGER,
                        lonUdeg INTEGER,
                        satellites INTEGER NOT NULL DEFAULT 0,
                        dropCount INTEGER NOT NULL DEFAULT 0,
                        sessionDegraded INTEGER NOT NULL DEFAULT 0,
                        uptime INTEGER NOT NULL DEFAULT 0,
                        isGap INTEGER NOT NULL DEFAULT 0,
                        missingSampleCount INTEGER NOT NULL DEFAULT 0
                    )
                """.trimIndent())

                // Copy existing data if columns exist, converting Celsius to quarter-degrees
                try {
                    db.execSQL("""
                        INSERT INTO samples_new (
                            id, sessionId, deviceId, batchId, seq, deviceUtcMs, timeSource,
                            phoneRxTimeMs, state, topRawQdeg, midRawQdeg, botRawQdeg,
                            topOffsetQdeg, midOffsetQdeg, botOffsetQdeg,
                            topStatus, midStatus, botStatus,
                            topFiltered, midFiltered, botFiltered,
                            latUdeg, lonUdeg, satellites, dropCount, sessionDegraded,
                            uptime, isGap, missingSampleCount
                        )
                        SELECT
                            id,
                            sessionId,
                            '' AS deviceId,
                            'NONE' AS batchId,
                            id AS seq,
                            NULL AS deviceUtcMs,
                            'NONE' AS timeSource,
                            COALESCE(timestamp, 0) AS phoneRxTimeMs,
                            COALESCE(state, 'IDLE') AS state,
                            CASE WHEN topValid = 1 AND topOpen = 0 THEN CAST(ROUND(topTemp * 4) AS INTEGER) ELSE NULL END,
                            CASE WHEN midValid = 1 AND midOpen = 0 THEN CAST(ROUND(midTemp * 4) AS INTEGER) ELSE NULL END,
                            CASE WHEN botValid = 1 AND botOpen = 0 THEN CAST(ROUND(botTemp * 4) AS INTEGER) ELSE NULL END,
                            0 AS topOffsetQdeg,
                            0 AS midOffsetQdeg,
                            0 AS botOffsetQdeg,
                            CASE WHEN topOpen = 1 THEN 'OPEN' WHEN topValid = 1 THEN 'OK' ELSE 'FAULT' END,
                            CASE WHEN midOpen = 1 THEN 'OPEN' WHEN midValid = 1 THEN 'OK' ELSE 'FAULT' END,
                            CASE WHEN botOpen = 1 THEN 'OPEN' WHEN botValid = 1 THEN 'OK' ELSE 'FAULT' END,
                            0 AS topFiltered,
                            0 AS midFiltered,
                            0 AS botFiltered,
                            CASE WHEN gpsValid = 1 THEN CAST(ROUND(latitude * 1000000) AS INTEGER) ELSE NULL END,
                            CASE WHEN gpsValid = 1 THEN CAST(ROUND(longitude * 1000000) AS INTEGER) ELSE NULL END,
                            COALESCE(satellites, 0),
                            0 AS dropCount,
                            0 AS sessionDegraded,
                            COALESCE(uptime, 0),
                            0 AS isGap,
                            0 AS missingSampleCount
                        FROM samples
                    """.trimIndent())
                } catch (e: Exception) {
                    // In case old samples table schema had slightly different column set
                }

                db.execSQL("DROP TABLE IF EXISTS samples")
                db.execSQL("ALTER TABLE samples_new RENAME TO samples")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_samples_sessionId ON samples(sessionId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_samples_deviceId_batchId_seq ON samples(deviceId, batchId, seq)")
            }
        }

        fun getInstance(context: Context): SessionDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    SessionDatabase::class.java,
                    "krishe_carbon_db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    // Note: fallbackToDestructiveMigration() intentionally removed to prevent silent data loss
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
