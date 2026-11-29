package com.alipay.pi.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Fts4
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import com.alipay.pi.testing.TestCaseParameterConfigs

@RunWith(AndroidJUnit4::class)
class PerformanceDatabaseMigrationInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val databaseName = "performance-migration-test"
    private val caseDatabaseName = "case-parameter-migration-test"

    @Test fun migration27To28PreservesHistoryAndCascadesResetEvents() {
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE performance_sessions (id TEXT PRIMARY KEY NOT NULL)")
                        db.execSQL("CREATE TABLE performance_samples (id INTEGER PRIMARY KEY, sessionId TEXT NOT NULL)")
                        db.execSQL("INSERT INTO performance_sessions VALUES ('session')")
                        db.execSQL("INSERT INTO performance_samples VALUES (17, 'session')")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        try {
            val db = helper.writableDatabase
            db.execSQL("PRAGMA foreign_keys=ON")
            DatabaseMigrations.MIGRATION_27_28.migrate(db)
            db.query("SELECT id FROM performance_samples WHERE sessionId='session'").use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(17L, cursor.getLong(0))
            }
            db.execSQL("INSERT INTO performance_reset_events (sessionId, metric, afterSampleId, requestedAtMs) VALUES ('session', 'Network', 17, 1234)")
            db.execSQL("DELETE FROM performance_sessions WHERE id='session'")
            db.query("SELECT COUNT(*) FROM performance_reset_events").use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(0, cursor.getInt(0))
            }
        } finally { helper.close() }
    }

    @Test fun migration26To27PreservesSamplesAndLeavesActivityUnknown() {
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE performance_samples (id INTEGER PRIMARY KEY, timestampMs INTEGER NOT NULL, fps INTEGER)")
                        db.execSQL("INSERT INTO performance_samples VALUES (1, 1234, 42)")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        try {
            val db = helper.writableDatabase
            DatabaseMigrations.MIGRATION_26_27.migrate(db)
            db.query("SELECT timestampMs, fps, frameActivity FROM performance_samples WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst()); assertEquals(1234L, cursor.getLong(0)); assertEquals(42, cursor.getInt(1)); assertTrue(cursor.isNull(2))
            }
        } finally { helper.close() }
    }

    @Test fun migration25To26PreservesSamplesAndMarksOldSnapshots() {
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE performance_samples (id INTEGER PRIMARY KEY, timestampMs INTEGER NOT NULL, fps INTEGER)")
                        db.execSQL("INSERT INTO performance_samples VALUES (1, 1234, 42)")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        try {
            val db = helper.writableDatabase
            DatabaseMigrations.MIGRATION_25_26.migrate(db)
            db.query("SELECT timestampMs, fps, metricKey FROM performance_samples WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1234L, cursor.getLong(0))
                assertEquals(42, cursor.getInt(1))
                assertTrue(cursor.isNull(2))
            }
        } finally { helper.close() }
    }

    @Test fun migration24To25RetainsLegacyLogAndDefaultsMetadataToNull() {
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE test_cases (id TEXT PRIMARY KEY, legacyOperationLog TEXT, legacySnapshotFingerprint TEXT)")
                        db.execSQL("INSERT INTO test_cases VALUES ('case', 'log', 'fingerprint')")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        try {
            val db = helper.writableDatabase
            DatabaseMigrations.MIGRATION_24_25.migrate(db)
            db.query("SELECT legacyOperationLog, legacySnapshotFingerprint, legacySourceMetadataJson FROM test_cases WHERE id = 'case'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("log", cursor.getString(0)); assertEquals("fingerprint", cursor.getString(1))
                assertTrue(cursor.isNull(2))
            }
        } finally { helper.close() }
    }

    @Test fun migration23To24RetainsExistingCaseAndDefaultsLegacyLogToNull() {
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
            androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context).name(null)
                .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE test_cases (id TEXT PRIMARY KEY, stepsJson TEXT NOT NULL)")
                        db.execSQL("INSERT INTO test_cases VALUES ('case', '[1]')")
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        try {
            val db = helper.writableDatabase
            DatabaseMigrations.MIGRATION_23_24.migrate(db)
            db.query("SELECT stepsJson, legacyOperationLog, legacySnapshotFingerprint FROM test_cases WHERE id = 'case'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("[1]", cursor.getString(0))
                assertTrue(cursor.isNull(1)); assertTrue(cursor.isNull(2))
            }
        } finally { helper.close() }
    }

    @Test
    fun migration22To23PreservesMeasurementsAndLeavesLegacyFieldsEmpty() {
        val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
                androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(null)
                    .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(1) {
                        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            db.execSQL("CREATE TABLE performance_samples (id INTEGER PRIMARY KEY, cpuTemperatureC REAL, fps INTEGER)")
                            db.execSQL("INSERT INTO performance_samples VALUES (1, 42.5, 37)")
                        }
                        override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    }).build()
            )
        try {
            val db = helper.writableDatabase
            DatabaseMigrations.MIGRATION_22_23.migrate(db)
            db.query("SELECT cpuTemperatureC, fps, legacyFpsEstimate, legacyJankyFrames, legacyMaxFrameMs, legacyJankPercent FROM performance_samples WHERE id = 1").use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals(42.5f, cursor.getFloat(0), 0f)
                assertEquals(37, cursor.getInt(1))
                for (column in 2..5) assertEquals(true, cursor.isNull(column))
            }
        } finally { helper.close() }
    }

    @After
    fun tearDown() {
        context.deleteDatabase(databaseName)
        context.deleteDatabase(caseDatabaseName)
    }

    @Test
    fun migration11To17PreservesExistingDataAndCreatesPerformanceTables() = runBlocking {
        val legacy = Room.databaseBuilder(context, LegacyV11Database::class.java, databaseName)
            .allowMainThreadQueries()
            .build()
        legacy.conversationDao().insert(
            ConversationEntity(
                id = "existing-conversation",
                title = "before migration",
                modelId = null,
                modelName = null
            )
        )
        legacy.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(DatabaseMigrations.MIGRATION_11_12, DatabaseMigrations.MIGRATION_12_13, DatabaseMigrations.MIGRATION_13_14, DatabaseMigrations.MIGRATION_14_15, DatabaseMigrations.MIGRATION_15_16, DatabaseMigrations.MIGRATION_16_17, DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19, DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(30, upgraded.openHelper.readableDatabase.version)
            assertEquals("before migration", upgraded.conversationDao().getById("existing-conversation")?.title)

            val session = PerformanceSessionEntity(
                id = "migration-session",
                name = "migration",
                targetPackage = "com.example.target",
                sampleIntervalMs = 1_000L
            )
            upgraded.performanceSessionDao().upsert(session)
            upgraded.performanceSampleDao().insertAndRefreshCount(
                PerformanceSampleEntity(
                    sessionId = session.id,
                    timestampMs = 1L,
                    appPssMb = 42f, appUidRxBytes = 1234, appUidTxBytes = 56,
                    appUidTrafficSampledAtMs = 1000, appUidTrafficPartial = true,
                    collectionMethod = "test"
                )
            )

            val stored = upgraded.performanceSessionDao().getById(session.id)
            assertNotNull(stored)
            assertEquals(1, stored?.sampleCount)
            val sample = upgraded.performanceSampleDao().getBySession(session.id).single()
            assertEquals(1234L, sample.appUidRxBytes)
            assertEquals(56L, sample.appUidTxBytes)
            assertEquals(true, sample.appUidTrafficPartial)
            upgraded.performanceResponseEventDao().insertAll(
                listOf(
                    PerformanceResponseEventEntity(
                        sessionId = session.id,
                        clickedAtMs = 2L,
                        responseTimeMs = 20L,
                        refreshTimeMs = 40L,
                        changeEventCount = 2
                    )
                )
            )
            assertEquals(1, upgraded.performanceResponseEventDao().getBySession(session.id).size)
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun migration12To17PreservesCasesAndAddsDefaultParameterConfig() = runBlocking {
        val legacy = Room.databaseBuilder(context, LegacyV12Database::class.java, caseDatabaseName)
            .allowMainThreadQueries()
            .build()
        legacy.testCaseDao().upsert(
            LegacyV12TestCaseEntity(
                id = "existing-case",
                name = "before migration",
                intent = "preserve me",
                targetPackage = "com.example.target"
            )
        )
        legacy.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, caseDatabaseName)
            .addMigrations(DatabaseMigrations.MIGRATION_12_13, DatabaseMigrations.MIGRATION_13_14, DatabaseMigrations.MIGRATION_14_15, DatabaseMigrations.MIGRATION_15_16, DatabaseMigrations.MIGRATION_16_17, DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19, DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30)
            .allowMainThreadQueries()
            .build()
        try {
            val stored = upgraded.testCaseDao().getById("existing-case")
            assertEquals(30, upgraded.openHelper.readableDatabase.version)
            assertEquals("before migration", stored?.name)
            assertEquals("com.example.target", stored?.targetPackage)
            val config = TestCaseParameterConfigs.decode(stored?.parameterConfigJson.orEmpty())
            assertEquals(true, config.isSuccess)
            assertEquals(listOf(emptyMap<String, String>()), config.variants)
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun migration14To16PreservesPerformanceSamples() = runBlocking {
        val legacy = Room.databaseBuilder(context, LegacyV14Database::class.java, databaseName)
            .allowMainThreadQueries().build()
        legacy.performanceSessionDao().upsert(PerformanceSessionEntity(id = "v14-session", name = "old", targetPackage = "com.example.target", sampleIntervalMs = 1000))
        legacy.openHelper.writableDatabase.execSQL("INSERT INTO performance_samples (sessionId, timestampMs, deviceRxBytes, collectionMethod) VALUES ('v14-session', 42, 123, 'test')")
        legacy.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(DatabaseMigrations.MIGRATION_14_15, DatabaseMigrations.MIGRATION_15_16, DatabaseMigrations.MIGRATION_16_17, DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19, DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).allowMainThreadQueries().build()
        try {
            val sample = upgraded.performanceSampleDao().getBySession("v14-session").single()
            assertEquals(123L, sample.deviceRxBytes)
            assertNull(sample.appUidRxBytes)
            assertNull(sample.appUidTrafficPartial)
            assertNull(sample.appUidTrafficSource)
            assertNull(sample.appUidRxSpeedKbS)
            assertEquals(30, upgraded.openHelper.readableDatabase.version)
        } finally { upgraded.close() }
    }

    @Test
    fun migration15To16PreservesUidTrafficWithoutInventingRealtimeValues() = runBlocking {
        val legacy = Room.databaseBuilder(context, LegacyV14Database::class.java, databaseName)
            .allowMainThreadQueries().build()
        legacy.performanceSessionDao().upsert(PerformanceSessionEntity(id = "v15-session", name = "old", targetPackage = "com.example.target", sampleIntervalMs = 1000))
        val db = legacy.openHelper.writableDatabase
        DatabaseMigrations.MIGRATION_14_15.migrate(db)
        db.execSQL("INSERT INTO performance_samples (sessionId, timestampMs, appUidRxBytes, appUidTrafficPartial, collectionMethod) VALUES ('v15-session', 42, 123, 1, 'test')")
        db.execSQL("PRAGMA user_version = 15")
        legacy.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(DatabaseMigrations.MIGRATION_15_16, DatabaseMigrations.MIGRATION_16_17, DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19, DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).allowMainThreadQueries().build()
        try {
            val sample = upgraded.performanceSampleDao().getBySession("v15-session").single()
            assertEquals(123L, sample.appUidRxBytes)
            assertEquals(true, sample.appUidTrafficPartial)
            assertNull(sample.appUidTrafficSource)
            assertNull(sample.appUidRxSpeedKbS)
            assertNull(sample.appUidTxSpeedKbS)
        } finally { upgraded.close() }
    }

    @Test
    fun migration16To17PreservesOldFrameValuesWithoutInventingTheirTime() = runBlocking {
        val legacy = Room.databaseBuilder(context, LegacyV14Database::class.java, databaseName)
            .allowMainThreadQueries().build()
        legacy.performanceSessionDao().upsert(PerformanceSessionEntity(id = "v16-session", name = "old", targetPackage = "com.example.target", sampleIntervalMs = 1000))
        val db = legacy.openHelper.writableDatabase
        DatabaseMigrations.MIGRATION_14_15.migrate(db)
        DatabaseMigrations.MIGRATION_15_16.migrate(db)
        db.execSQL("INSERT INTO performance_samples (sessionId, timestampMs, fps, collectionMethod) VALUES ('v16-session', 42, 50, 'test')")
        db.execSQL("PRAGMA user_version = 16")
        legacy.close()
        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(DatabaseMigrations.MIGRATION_16_17, DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19, DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30).allowMainThreadQueries().build()
        try {
            val sample = upgraded.performanceSampleDao().getBySession("v16-session").single()
            assertEquals(50, sample.fps)
            assertNull(sample.frameSampledAtMs)
            assertNull(sample.legacyFpsEstimate)
            assertNull(sample.legacyJankyFrames)
            assertNull(sample.legacyMaxFrameMs)
            assertNull(sample.legacyJankPercent)
            assertNull(sample.cpuTemperatureC)
            assertEquals(30, upgraded.openHelper.readableDatabase.version)
        } finally { upgraded.close() }
    }
}

@Entity(tableName = "memories")
data class LegacyMemoryEntity(
    @PrimaryKey val id: String,
    val topic: String,
    val content: String,
    val keywords: String,
    val scope: String,
    val type: String,
    val agentId: String,
    val createdAt: Long,
    val updatedAt: Long
)

@Fts4(contentEntity = LegacyMemoryEntity::class)
@Entity(tableName = "memories_fts")
data class LegacyMemoryFts(val content: String, val keywords: String)

@Entity(tableName = "performance_samples", foreignKeys = [ForeignKey(entity = PerformanceSessionEntity::class,
    parentColumns = ["id"], childColumns = ["sessionId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("sessionId"), Index(value = ["sessionId", "timestampMs"])])
data class LegacyV14PerformanceSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: String,
    val timestampMs: Long,
    val appPssMb: Float? = null, val appPrivateDirtyMb: Float? = null,
    val processVmSizeMb: Float? = null, val processVmRssMb: Float? = null, val processThreadCount: Int? = null,
    val totalMemMb: Long? = null, val availMemMb: Long? = null,
    val appCpuPercent: Float? = null, val totalCpuPercent: Float? = null,
    val fps: Int? = null, val jankyFrames: Int? = null, val totalFrames: Int? = null,
    val windowJankyFrames: Int? = null, val windowMaxFrameMs: Float? = null, val windowJankPercent: Float? = null,
    val processesJson: String? = null, val rxSpeedKbS: Float? = null, val txSpeedKbS: Float? = null,
    val deviceRxBytes: Long? = null, val deviceTxBytes: Long? = null,
    val batteryCurrentMa: Float? = null, val batteryVoltageMv: Int? = null,
    val batteryPowerMw: Float? = null, val batteryTemperatureC: Float? = null, val collectionMethod: String
)

@Database(entities = [LegacyMemoryEntity::class, LegacyMemoryFts::class, ConversationEntity::class, MessageEntity::class,
    TestCaseEntity::class, TestReportEntity::class, TestRunEntity::class, PerformanceSessionEntity::class,
    LegacyV14PerformanceSampleEntity::class, PerformanceResponseEventEntity::class], version = 14, exportSchema = false)
abstract class LegacyV14Database : RoomDatabase() {
    abstract fun performanceSessionDao(): PerformanceSessionDao
}

@Database(
    entities = [
        LegacyMemoryEntity::class,
        LegacyMemoryFts::class,
        ConversationEntity::class,
        MessageEntity::class,
        TestCaseEntity::class,
        TestReportEntity::class,
        TestRunEntity::class
    ],
    version = 11,
    exportSchema = false
)
abstract class LegacyV11Database : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
}

@Entity(tableName = "test_cases")
data class LegacyV12TestCaseEntity(
    @PrimaryKey val id: String,
    val name: String,
    val intent: String,
    val targetPackage: String? = null,
    val stepsJson: String = "[]",
    val source: String = "recorded",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L
)

@Dao
interface LegacyV12TestCaseDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(case: LegacyV12TestCaseEntity)
}

@Database(
    entities = [
        LegacyMemoryEntity::class,
        LegacyMemoryFts::class,
        ConversationEntity::class,
        MessageEntity::class,
        LegacyV12TestCaseEntity::class,
        TestReportEntity::class,
        TestRunEntity::class,
        PerformanceSessionEntity::class,
        PerformanceSampleEntity::class,
        PerformanceResponseEventEntity::class
    ],
    version = 12,
    exportSchema = false
)
abstract class LegacyV12Database : RoomDatabase() {
    abstract fun testCaseDao(): LegacyV12TestCaseDao
}
