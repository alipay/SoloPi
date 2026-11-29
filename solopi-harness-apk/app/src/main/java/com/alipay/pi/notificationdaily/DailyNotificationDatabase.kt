package com.alipay.pi.notificationdaily

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Entity(tableName = "daily_notification_events")
data class DailyNotificationEntity(
    @PrimaryKey val id: String,
    val packageName: String,
    val appName: String,
    val postedAt: Long,
    val title: String,
    val text: String,
    val kind: String = "notification",
)

@Entity(tableName = "daily_notification_reports")
data class DailyReportEntity(
    @PrimaryKey val date: String,
    val status: String,
    val content: String,
    val generatedAt: Long,
    val coverageEnd: Long,
    val notificationCount: Int,
    val error: String? = null,
    val sourceHash: String = "",
    val generationToken: String? = null,
)

@Entity(tableName = "daily_notification_control")
data class DailyNotificationControl(@PrimaryKey val id: Int = 0, val generationEpoch: Long = 0)

@Entity(tableName = "daily_notification_deleted_reports")
data class DailyNotificationDeletedReport(@PrimaryKey val date: String, val sourceHash: String)

data class DailyNotificationApp(val packageName: String, val appName: String)

@Dao
interface DailyNotificationDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertEvent(event: DailyNotificationEntity): Long

    @Query("SELECT * FROM daily_notification_events WHERE postedAt >= :start AND postedAt < :end ORDER BY postedAt, id")
    suspend fun recordsBetween(start: Long, end: Long): List<DailyNotificationEntity>

    @Query("SELECT packageName, MAX(appName) AS appName FROM daily_notification_events GROUP BY packageName ORDER BY appName")
    fun apps(): Flow<List<DailyNotificationApp>>

    @Query("SELECT * FROM daily_notification_reports ORDER BY date DESC")
    fun reports(): Flow<List<DailyReportEntity>>

    @Query("SELECT * FROM daily_notification_reports WHERE date = :date LIMIT 1")
    suspend fun report(date: String): DailyReportEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertReport(report: DailyReportEntity)

    @Query("SELECT generationEpoch FROM daily_notification_control WHERE id = 0")
    suspend fun generationEpoch(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putControl(control: DailyNotificationControl)

    @Query("UPDATE daily_notification_reports SET status = 'failed', error = 'SUMMARY_INVALIDATED', generationToken = NULL WHERE status = 'running'")
    suspend fun invalidateRunningReports()

    @Query("DELETE FROM daily_notification_reports WHERE date = :date")
    suspend fun deleteReport(date: String)

    @Query("SELECT sourceHash FROM daily_notification_deleted_reports WHERE date = :date")
    suspend fun deletedReportHash(date: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putDeletedReport(report: DailyNotificationDeletedReport)

    @Query("DELETE FROM daily_notification_deleted_reports WHERE date = :date")
    suspend fun clearDeletedReport(date: String)

    @Query("DELETE FROM daily_notification_deleted_reports WHERE date < :cutoffDate")
    suspend fun deleteOldDeletedReports(cutoffDate: String)

    @Query("DELETE FROM daily_notification_deleted_reports")
    suspend fun clearDeletedReports()

    @Query("DELETE FROM daily_notification_events WHERE postedAt < :cutoff")
    suspend fun deleteEventsBefore(cutoff: Long): Int

    @Query("DELETE FROM daily_notification_reports WHERE date < :cutoffDate")
    suspend fun deleteReportsBefore(cutoffDate: String): Int

    @Query("DELETE FROM daily_notification_events")
    suspend fun clearEvents()

    @Query("DELETE FROM daily_notification_reports")
    suspend fun clearReports()
}

@Database(entities = [DailyNotificationEntity::class, DailyReportEntity::class, DailyNotificationControl::class,
    DailyNotificationDeletedReport::class], version = 2, exportSchema = false)
abstract class DailyNotificationDatabase : RoomDatabase() {
    abstract fun notifications(): DailyNotificationDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `daily_notification_deleted_reports` (`date` TEXT NOT NULL, `sourceHash` TEXT NOT NULL, PRIMARY KEY(`date`))")
            }
        }
    }
}

@Singleton
class DailyNotificationRepository internal constructor(private val database: DailyNotificationDatabase) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        Room.databaseBuilder(context, DailyNotificationDatabase::class.java, "daily_notification.db")
            .addMigrations(DailyNotificationDatabase.MIGRATION_1_2).build()
    )
    private val dao = database.notifications()

    val reports: Flow<List<DailyReportEntity>> = dao.reports()
    val apps: Flow<List<DailyNotificationApp>> = dao.apps()

    suspend fun insert(event: DailyNotificationEntity): Boolean = dao.insertEvent(event) != -1L
    suspend fun recordsBetween(start: Long, end: Long): List<DailyNotificationEntity> = dao.recordsBetween(start, end)
    suspend fun report(date: String): DailyReportEntity? = dao.report(date)
    suspend fun currentGenerationEpoch(): Long = dao.generationEpoch() ?: 0L

    suspend fun beginReportGeneration(report: DailyReportEntity, expectedEpoch: Long, sourceHash: String, force: Boolean, isCurrentDay: Boolean): String? = database.withTransaction {
        if ((dao.generationEpoch() ?: 0L) != expectedEpoch) return@withTransaction null
        val deletedHash = dao.deletedReportHash(report.date)
        if (!force && deletedHash != null && (isCurrentDay || deletedHash == sourceHash)) return@withTransaction null
        val token = UUID.randomUUID().toString()
        dao.upsertReport(report.copy(status = "running", generationToken = token))
        token
    }

    suspend fun finishReportGeneration(token: String, expectedEpoch: Long, report: DailyReportEntity): Boolean = database.withTransaction {
        if ((dao.generationEpoch() ?: 0L) != expectedEpoch) return@withTransaction false
        val current = dao.report(report.date)
        if (current?.generationToken != token || current.status != "running") return@withTransaction false
        dao.upsertReport(report.copy(generationToken = null))
        if (report.status == "success") dao.clearDeletedReport(report.date)
        true
    }

    suspend fun deleteReport(date: String, excludedPackages: Set<String>) = database.withTransaction {
        val localDate = LocalDate.parse(date)
        val zone = ZoneId.systemDefault()
        val start = localDate.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = localDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val events = dao.recordsBetween(start, end).filter { it.packageName !in excludedPackages }
        dao.putDeletedReport(DailyNotificationDeletedReport(date, notificationSourceHash(events)))
        invalidateGenerations()
        dao.deleteReport(date)
    }

    private suspend fun invalidateGenerations() {
        val current = dao.generationEpoch() ?: 0L
        check(current != Long.MAX_VALUE) { "Notification data generation exhausted" }
        dao.putControl(DailyNotificationControl(generationEpoch = current + 1))
        dao.invalidateRunningReports()
    }

    suspend fun purgeBefore(cutoff: Long) {
        val date = Instant.ofEpochMilli(cutoff).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        database.withTransaction {
            val events = dao.deleteEventsBefore(cutoff)
            val reports = dao.deleteReportsBefore(date)
            dao.deleteOldDeletedReports(date)
            if (events > 0 || reports > 0) invalidateGenerations()
        }
    }

    suspend fun clearAll() {
        database.withTransaction {
            invalidateGenerations()
            dao.clearEvents()
            dao.clearReports()
            dao.clearDeletedReports()
        }
    }
}
