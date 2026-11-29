package com.alipay.pi.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object DatabaseMigrations {
    val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `performance_sessions` (
                    `id` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `targetPackage` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `sampleIntervalMs` INTEGER NOT NULL,
                    `responseTrackingAvailableAtStart` INTEGER NOT NULL,
                    `sampleCount` INTEGER NOT NULL,
                    `startedAt` INTEGER NOT NULL,
                    `endedAt` INTEGER,
                    `errorMsg` TEXT,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_performance_sessions_targetPackage` " +
                    "ON `performance_sessions` (`targetPackage`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_performance_sessions_startedAt` " +
                    "ON `performance_sessions` (`startedAt`)"
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `performance_samples` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `sessionId` TEXT NOT NULL,
                    `timestampMs` INTEGER NOT NULL,
                    `appPssMb` REAL,
                    `appPrivateDirtyMb` REAL,
                    `processVmSizeMb` REAL,
                    `processVmRssMb` REAL,
                    `processThreadCount` INTEGER,
                    `totalMemMb` INTEGER,
                    `availMemMb` INTEGER,
                    `appCpuPercent` REAL,
                    `totalCpuPercent` REAL,
                    `fps` INTEGER,
                    `jankyFrames` INTEGER,
                    `totalFrames` INTEGER,
                    `rxSpeedKbS` REAL,
                    `txSpeedKbS` REAL,
                    `batteryCurrentMa` REAL,
                    `batteryVoltageMv` INTEGER,
                    `batteryPowerMw` REAL,
                    `batteryTemperatureC` REAL,
                    `collectionMethod` TEXT NOT NULL,
                    FOREIGN KEY(`sessionId`) REFERENCES `performance_sessions`(`id`)
                        ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_performance_samples_sessionId` " +
                    "ON `performance_samples` (`sessionId`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_performance_samples_sessionId_timestampMs` " +
                    "ON `performance_samples` (`sessionId`, `timestampMs`)"
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `performance_response_events` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `sessionId` TEXT NOT NULL,
                    `clickedAtMs` INTEGER NOT NULL,
                    `sourceLabel` TEXT,
                    `responseTimeMs` INTEGER NOT NULL,
                    `refreshTimeMs` INTEGER NOT NULL,
                    `changeEventCount` INTEGER NOT NULL,
                    FOREIGN KEY(`sessionId`) REFERENCES `performance_sessions`(`id`)
                        ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_performance_response_events_sessionId` " +
                    "ON `performance_response_events` (`sessionId`)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_performance_response_events_sessionId_clickedAtMs` " +
                    "ON `performance_response_events` (`sessionId`, `clickedAtMs`)"
            )
        }
    }

    val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_cases", "parameterConfigJson")) {
                db.execSQL(
                    "ALTER TABLE test_cases ADD COLUMN parameterConfigJson TEXT NOT NULL " +
                        "DEFAULT '{\"definitions\":[],\"mode\":\"default\",\"separateValues\":{},\"unionValues\":[]}'"
                )
            }
        }
    }

    val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_sessions", "selectedItems")) {
                db.execSQL("ALTER TABLE performance_sessions ADD COLUMN selectedItems TEXT")
            }
            if (!db.hasColumn("performance_sessions", "workflowMode")) {
                db.execSQL("ALTER TABLE performance_sessions ADD COLUMN workflowMode TEXT")
            }
            if (!db.hasColumn("performance_samples", "deviceRxBytes")) {
                db.execSQL("ALTER TABLE performance_samples ADD COLUMN deviceRxBytes INTEGER")
            }
            if (!db.hasColumn("performance_samples", "deviceTxBytes")) {
                db.execSQL("ALTER TABLE performance_samples ADD COLUMN deviceTxBytes INTEGER")
            }
            if (!db.hasColumn("performance_samples", "windowJankyFrames")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN windowJankyFrames INTEGER")
            if (!db.hasColumn("performance_samples", "windowMaxFrameMs")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN windowMaxFrameMs REAL")
            if (!db.hasColumn("performance_samples", "windowJankPercent")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN windowJankPercent REAL")
            if (!db.hasColumn("performance_samples", "processesJson")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN processesJson TEXT")
        }
    }

    val MIGRATION_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "appUidRxBytes")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidRxBytes INTEGER")
            if (!db.hasColumn("performance_samples", "appUidTxBytes")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidTxBytes INTEGER")
            if (!db.hasColumn("performance_samples", "appUidTrafficSampledAtMs")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidTrafficSampledAtMs INTEGER")
            if (!db.hasColumn("performance_samples", "appUidTrafficPartial")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidTrafficPartial INTEGER")
        }
    }

    val MIGRATION_15_16 = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "appUidTrafficSource")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidTrafficSource TEXT")
            if (!db.hasColumn("performance_samples", "appUidRxSpeedKbS")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidRxSpeedKbS REAL")
            if (!db.hasColumn("performance_samples", "appUidTxSpeedKbS")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN appUidTxSpeedKbS REAL")
        }
    }

    val MIGRATION_16_17 = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "frameSampledAtMs")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN frameSampledAtMs INTEGER")
        }
    }

    val MIGRATION_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_reports", "plannedStepsJson")) db.execSQL("ALTER TABLE test_reports ADD COLUMN plannedStepsJson TEXT")
        }
    }

    val MIGRATION_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_reports", "controlFlowTraceJson")) db.execSQL("ALTER TABLE test_reports ADD COLUMN controlFlowTraceJson TEXT")
        }
    }

    val MIGRATION_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_reports", "deviceSnapshotJson")) db.execSQL("ALTER TABLE test_reports ADD COLUMN deviceSnapshotJson TEXT")
        }
    }

    val MIGRATION_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_reports", "attemptTraceJson")) db.execSQL("ALTER TABLE test_reports ADD COLUMN attemptTraceJson TEXT")
        }
    }

    val MIGRATION_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "cpuTemperatureC")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN cpuTemperatureC REAL")
        }
    }

    val MIGRATION_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "legacyFpsEstimate")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN legacyFpsEstimate INTEGER")
            if (!db.hasColumn("performance_samples", "legacyJankyFrames")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN legacyJankyFrames INTEGER")
            if (!db.hasColumn("performance_samples", "legacyMaxFrameMs")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN legacyMaxFrameMs INTEGER")
            if (!db.hasColumn("performance_samples", "legacyJankPercent")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN legacyJankPercent REAL")
        }
    }

    val MIGRATION_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_cases", "legacyOperationLog")) db.execSQL("ALTER TABLE test_cases ADD COLUMN legacyOperationLog TEXT")
            if (!db.hasColumn("test_cases", "legacySnapshotFingerprint")) db.execSQL("ALTER TABLE test_cases ADD COLUMN legacySnapshotFingerprint TEXT")
        }
    }

    val MIGRATION_24_25 = object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("test_cases", "legacySourceMetadataJson")) db.execSQL("ALTER TABLE test_cases ADD COLUMN legacySourceMetadataJson TEXT")
        }
    }

    val MIGRATION_25_26 = object : Migration(25, 26) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "metricKey")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN metricKey TEXT")
        }
    }

    val MIGRATION_26_27 = object : Migration(26, 27) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (!db.hasColumn("performance_samples", "frameActivity")) db.execSQL("ALTER TABLE performance_samples ADD COLUMN frameActivity TEXT")
        }
    }

    val MIGRATION_27_28 = object : Migration(27, 28) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `performance_reset_events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `sessionId` TEXT NOT NULL, `metric` TEXT NOT NULL, `afterSampleId` INTEGER NOT NULL, `requestedAtMs` INTEGER NOT NULL, FOREIGN KEY(`sessionId`) REFERENCES `performance_sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_performance_reset_events_sessionId` ON `performance_reset_events` (`sessionId`)")
        }
    }

    val MIGRATION_28_29 = object : Migration(28, 29) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE memories ADD COLUMN pending INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE memories ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE memories ADD COLUMN replacesId TEXT")
            db.execSQL("ALTER TABLE memories ADD COLUMN replacesVersion INTEGER")
            db.execSQL("ALTER TABLE memories ADD COLUMN protectedText TEXT")
        }
    }

    val MIGRATION_29_30 = object : Migration(29, 30) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS messaging_archive (
                    sequence INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    eventId TEXT NOT NULL, agentId TEXT NOT NULL, packageName TEXT NOT NULL,
                    bindingId TEXT NOT NULL, occurredAt INTEGER NOT NULL, kind TEXT NOT NULL, payload TEXT NOT NULL
                )
            """.trimIndent())
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_messaging_archive_eventId ON messaging_archive(eventId)")
            db.execSQL("CREATE INDEX IF NOT EXISTS index_messaging_archive_agentId_sequence ON messaging_archive(agentId, sequence)")
        }
    }

    private fun SupportSQLiteDatabase.hasColumn(table: String, column: String): Boolean =
        query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIndex >= 0 && cursor.getString(nameIndex) == column) return@use true
            }
            false
        }
}
