package com.alipay.pi.notificationdaily

import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyNotificationDatabaseInstrumentedTest {
    @Test fun deduplicatesEventIdsAndQueriesHalfOpenTimeRange() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DailyNotificationDatabase::class.java,
        ).build()
        try {
            val dao = db.notifications()
            val first = DailyNotificationEntity("first", "app.one", "One", 100L, "Title", "Text")
            assertNotEquals(-1L, dao.insertEvent(first))
            assertEquals(-1L, dao.insertEvent(first))
            dao.insertEvent(first.copy(id = "second", postedAt = 200L))
            assertEquals(listOf(first), dao.recordsBetween(100L, 200L))
            assertEquals(1, dao.recordsBetween(200L, 201L).size)
            dao.deleteEventsBefore(200L)
            assertEquals(1, dao.recordsBetween(0L, 201L).size)
        } finally {
            db.close()
        }
    }

    @Test fun deletedReportsRejectInFlightAndStaleGenerations() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DailyNotificationDatabase::class.java,
        ).build()
        try {
            val repository = DailyNotificationRepository(db)
            val report = DailyReportEntity("2026-11-09", "running", "", 0L, 0L, 0)
            val epoch = repository.currentGenerationEpoch()
            val token = requireNotNull(repository.beginReportGeneration(report, epoch, "hash", false, false))
            repository.deleteReport(report.date, emptySet())
            assertFalse(repository.finishReportGeneration(token, epoch, report.copy(status = "success", content = "old")))
            assertNull(repository.report(report.date))
            assertNull(repository.beginReportGeneration(report, epoch, "hash", false, false))
            val nextEpoch = repository.currentGenerationEpoch()
            val next = requireNotNull(repository.beginReportGeneration(report, nextEpoch, "hash", true, false))
            assertTrue(repository.finishReportGeneration(next, nextEpoch, report.copy(status = "success", content = "new")))
            assertEquals("new", repository.report(report.date)?.content)
        } finally { db.close() }
    }

    @Test fun clearAndReplacementInvalidatePreviousTokens() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DailyNotificationDatabase::class.java,
        ).build()
        try {
            val repository = DailyNotificationRepository(db)
            val report = DailyReportEntity("2026-11-09", "running", "", 0L, 0L, 0)
            val epoch = repository.currentGenerationEpoch()
            val old = requireNotNull(repository.beginReportGeneration(report, epoch, "hash", false, false))
            val current = requireNotNull(repository.beginReportGeneration(report, epoch, "hash", false, false))
            assertFalse(repository.finishReportGeneration(old, epoch, report.copy(status = "success")))
            repository.clearAll()
            assertFalse(repository.finishReportGeneration(current, epoch, report.copy(status = "success")))
            assertNull(repository.beginReportGeneration(report, epoch, "hash", false, false))
            assertNull(repository.report(report.date))
        } finally { db.close() }
    }

    @Test fun retentionCleanupInvalidatesRunningReportEvenWhenReportRemains() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DailyNotificationDatabase::class.java,
        ).build()
        try {
            val repository = DailyNotificationRepository(db)
            val report = DailyReportEntity("2099-11-09", "running", "", 0L, 0L, 0)
            repository.insert(DailyNotificationEntity("old", "app.one", "One", 100L, "Title", "Text"))
            val epoch = repository.currentGenerationEpoch()
            val token = requireNotNull(repository.beginReportGeneration(report, epoch, "hash", false, false))
            repository.purgeBefore(200L)
            assertEquals("failed", repository.report(report.date)?.status)
            assertEquals("SUMMARY_INVALIDATED", repository.report(report.date)?.error)
            assertNull(repository.report(report.date)?.generationToken)
            assertFalse(repository.finishReportGeneration(token, epoch, report.copy(status = "success", content = "stale")))
            assertEquals("", repository.report(report.date)?.content)
        } finally { db.close() }
    }

    @Test fun deletedReportDoesNotReturnUntilNewEventsOrManualRegeneration() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DailyNotificationDatabase::class.java,
        ).build()
        try {
            val repository = DailyNotificationRepository(db)
            val report = DailyReportEntity("2026-11-09", "running", "", 0L, 0L, 0)
            val emptyHash = notificationSourceHash(emptyList())
            repository.deleteReport(report.date, emptySet())
            val epoch = repository.currentGenerationEpoch()
            assertNull(repository.beginReportGeneration(report, epoch, emptyHash, false, false))
            assertNull(repository.beginReportGeneration(report, epoch, "new-source-hash", false, true))
            val manual = requireNotNull(repository.beginReportGeneration(report, epoch, emptyHash, true, true))
            assertTrue(repository.finishReportGeneration(manual, epoch, report.copy(status = "failed")))
            assertNull(repository.beginReportGeneration(report, epoch, emptyHash, false, false))
            val changed = requireNotNull(repository.beginReportGeneration(report, epoch, "new-source-hash", false, false))
            assertTrue(repository.finishReportGeneration(changed, epoch, report.copy(status = "success")))
            assertTrue(repository.beginReportGeneration(report, epoch, emptyHash, false, false) != null)
        } finally { db.close() }
    }

    @Test fun migrationFromVersionOnePreservesExistingReportsAndEvents() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "daily-migration-test-${java.util.UUID.randomUUID()}.db"
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `daily_notification_events` (`id` TEXT NOT NULL, `packageName` TEXT NOT NULL, `appName` TEXT NOT NULL, `postedAt` INTEGER NOT NULL, `title` TEXT NOT NULL, `text` TEXT NOT NULL, `kind` TEXT NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `daily_notification_reports` (`date` TEXT NOT NULL, `status` TEXT NOT NULL, `content` TEXT NOT NULL, `generatedAt` INTEGER NOT NULL, `coverageEnd` INTEGER NOT NULL, `notificationCount` INTEGER NOT NULL, `error` TEXT, `sourceHash` TEXT NOT NULL, `generationToken` TEXT, PRIMARY KEY(`date`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `daily_notification_control` (`id` INTEGER NOT NULL, `generationEpoch` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("INSERT INTO daily_notification_events VALUES ('event', 'app', 'App', 123, 'Title', 'Body', 'notification')")
                        db.execSQL("INSERT INTO daily_notification_reports VALUES ('2026-11-09', 'success', 'Report', 100, 123, 1, NULL, 'hash', NULL)")
                        db.execSQL("INSERT INTO daily_notification_control VALUES (0, 3)")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, DailyNotificationDatabase::class.java, name)
            .addMigrations(DailyNotificationDatabase.MIGRATION_1_2).build()
        try {
            val dao = db.notifications()
            assertEquals("Body", dao.recordsBetween(0L, 1000L).single().text)
            assertEquals("Report", dao.report("2026-11-09")?.content)
            assertEquals(3L, dao.generationEpoch())
            assertNull(dao.deletedReportHash("2026-11-09"))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
