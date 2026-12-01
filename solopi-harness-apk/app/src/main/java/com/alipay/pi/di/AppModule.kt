package com.alipay.pi.di

import android.content.Context
import com.alipay.pi.BuildConfig
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.alipay.pi.agent.AgentRegistry
import com.alipay.pi.data.db.AppDatabase
import com.alipay.pi.data.db.ConversationDao
import com.alipay.pi.data.db.DatabaseMigrations
import com.alipay.pi.data.db.MemoryDao
import com.alipay.pi.data.db.MessageDao
import com.alipay.pi.data.db.PerformanceSampleDao
import com.alipay.pi.data.db.PerformanceResponseEventDao
import com.alipay.pi.data.db.PerformanceSessionDao
import com.alipay.pi.data.db.TestCaseDao
import com.alipay.pi.data.db.TestReportDao
import com.alipay.pi.data.db.TestRunDao
import com.alipay.pi.data.repository.ChatRepository
import com.alipay.pi.data.repository.AgentConfigRepository
import com.alipay.pi.data.repository.ConfigRepository
import com.alipay.pi.data.repository.ConversationRepository
import com.alipay.pi.data.repository.RunningConfigRepository
import com.alipay.pi.data.repository.SkillConfigRepository
import com.alipay.pi.data.repository.TestRepository
import com.alipay.pi.mcp.McpManager
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.skill.SkillLoader
import com.alipay.pi.skill.SkillRegistry
import com.alipay.pi.skill.builtin.ChatWithAgentSkill
import com.alipay.pi.skill.builtin.ClipboardSkill
import com.alipay.pi.skill.builtin.DeviceInfoSkill
import com.alipay.pi.skill.builtin.GetCurrentTimeSkill
import com.alipay.pi.skill.builtin.ListAgentsSkill
import com.alipay.pi.skill.builtin.MemoryDeleteSkill
import com.alipay.pi.skill.builtin.MemorySearchSkill
import com.alipay.pi.skill.builtin.MemoryUpsertSkill
import com.alipay.pi.skill.builtin.NodeJsSkill
import com.alipay.pi.skill.builtin.NotificationSkill
import com.alipay.pi.skill.builtin.PerformanceSkill
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.builtin.PythonSkill
import com.alipay.pi.skill.builtin.RunToolBatchSkill
import com.alipay.pi.skill.builtin.SetTimezoneSkill
import com.alipay.pi.skill.builtin.TestAssertionSkill
import com.alipay.pi.skill.builtin.TestRunSkill
import com.alipay.pi.skill.builtin.WebSearchSkill
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideGson(): Gson = GsonBuilder().create()

    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient {
        val logging = HttpLoggingInterceptor().apply {
            redactHeader("Authorization")
            redactHeader("x-api-key")
            level = if (BuildConfig.DEBUG) HttpLoggingInterceptor.Level.HEADERS else HttpLoggingInterceptor.Level.NONE
        }
        return OkHttpClient.Builder()
            .addInterceptor(logging)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext context: Context): AppDatabase {
        val migration1to2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `conversations` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `modelId` TEXT,
                        `modelName` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `conversationId` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `toolCallsJson` TEXT,
                        `toolCallId` TEXT,
                        FOREIGN KEY(`conversationId`) REFERENCES `conversations`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_conversationId` ON `messages` (`conversationId`)")
            }
        }

        val migration2to3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN attachmentsJson TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN toolName TEXT")
            }
        }

        val migration3to4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `test_cases` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `intent` TEXT NOT NULL,
                        `targetPackage` TEXT,
                        `stepsJson` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `test_reports` (
                        `id` TEXT NOT NULL,
                        `caseId` TEXT NOT NULL,
                        `caseName` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `totalSteps` INTEGER NOT NULL,
                        `passedSteps` INTEGER NOT NULL,
                        `failedSteps` INTEGER NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `stepsResultJson` TEXT NOT NULL,
                        `errorMsg` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`caseId`) REFERENCES `test_cases`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_test_reports_caseId` ON `test_reports` (`caseId`)")
            }
        }

        val migration4to5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE test_reports ADD COLUMN performanceJson TEXT NOT NULL DEFAULT '[]'")
            }
        }

        val migration5to6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE test_reports ADD COLUMN logcatPath TEXT")
                db.execSQL("ALTER TABLE test_reports ADD COLUMN logcatAnalysisJson TEXT")
            }
        }

        // v6→v7: introduce TestRun (压测 / 多用例合并报告). test_reports gains runId + iterationIndex;
        // each existing report is backfilled into its own 1×1 run (deterministic runId = 'run-' || report.id).
        val migration6to7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `test_runs` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `intent` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `totalCases` INTEGER NOT NULL,
                        `totalIterations` INTEGER NOT NULL,
                        `passedIterations` INTEGER NOT NULL,
                        `failedIterations` INTEGER NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `aggregatePerfJson` TEXT NOT NULL,
                        `aggregateLogcatJson` TEXT,
                        `errorMsg` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("ALTER TABLE test_reports ADD COLUMN runId TEXT")
                db.execSQL("ALTER TABLE test_reports ADD COLUMN iterationIndex INTEGER NOT NULL DEFAULT 0")
                // One run per existing report (1 case × 1 iteration).
                db.execSQL(
                    """
                    INSERT INTO test_runs (id, name, intent, status, totalCases, totalIterations, passedIterations, failedIterations, durationMs, aggregatePerfJson, aggregateLogcatJson, errorMsg, createdAt)
                    SELECT 'run-' || id, caseName, '', status, 1, 1,
                        CASE WHEN status='passed' THEN 1 ELSE 0 END,
                        CASE WHEN status='passed' THEN 0 ELSE 1 END,
                        durationMs, '{}', logcatAnalysisJson, errorMsg, createdAt
                    FROM test_reports
                    """.trimIndent()
                )
                db.execSQL("UPDATE test_reports SET runId = 'run-' || id WHERE runId IS NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_test_reports_runId` ON `test_reports` (`runId`)")
            }
        }

        // v7→v8: (1) test_runs gains aggregateLogcatPath column; (2) test_reports FK to test_cases
        // is removed (Room doesn't support ALTER TABLE DROP CONSTRAINT, so we recreate the table).
        val migration7to8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Add aggregateLogcatPath to test_runs
                db.execSQL("ALTER TABLE test_runs ADD COLUMN aggregateLogcatPath TEXT")

                // 2. Recreate test_reports without the FK constraint (ephemeral cases need caseId
                //    values that don't exist in test_cases). Manual cascade delete is handled in
                //    TestRepository.deleteCase().
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `test_reports_new` (
                        `id` TEXT NOT NULL,
                        `caseId` TEXT NOT NULL,
                        `caseName` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `totalSteps` INTEGER NOT NULL,
                        `passedSteps` INTEGER NOT NULL,
                        `failedSteps` INTEGER NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `stepsResultJson` TEXT NOT NULL,
                        `performanceJson` TEXT NOT NULL DEFAULT '[]',
                        `logcatPath` TEXT,
                        `logcatAnalysisJson` TEXT,
                        `errorMsg` TEXT,
                        `runId` TEXT,
                        `iterationIndex` INTEGER NOT NULL DEFAULT 0,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "INSERT INTO test_reports_new SELECT id, caseId, caseName, status, totalSteps, " +
                    "passedSteps, failedSteps, durationMs, stepsResultJson, performanceJson, " +
                    "logcatPath, logcatAnalysisJson, errorMsg, runId, iterationIndex, createdAt FROM test_reports"
                )
                db.execSQL("DROP TABLE test_reports")
                db.execSQL("ALTER TABLE test_reports_new RENAME TO test_reports")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_test_reports_caseId` ON `test_reports` (`caseId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_test_reports_runId` ON `test_reports` (`runId`)")
            }
        }

        // v8→v9: add logcatSummary column (AI-generated summary from A2A LogcatAnalyzer) to both
        // test_reports and test_runs.
        val migration8to9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE test_reports ADD COLUMN logcatSummary TEXT")
                db.execSQL("ALTER TABLE test_runs ADD COLUMN logcatSummary TEXT")
            }
        }

        val migration9to10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE test_reports ADD COLUMN evidenceManifestPath TEXT")
            }
        }

        val migration10to11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE test_runs ADD COLUMN postProcessStatus TEXT NOT NULL DEFAULT 'completed'")
                db.execSQL("ALTER TABLE test_runs ADD COLUMN postProcessUpdatedAt INTEGER")
            }
        }

        return Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            "pi_db"
        ).addMigrations(
            migration1to2, migration2to3, migration3to4, migration4to5,
            migration5to6, migration6to7, migration7to8, migration8to9, migration9to10,
            migration10to11, DatabaseMigrations.MIGRATION_11_12, DatabaseMigrations.MIGRATION_12_13,
            DatabaseMigrations.MIGRATION_13_14, DatabaseMigrations.MIGRATION_14_15, DatabaseMigrations.MIGRATION_15_16,
            DatabaseMigrations.MIGRATION_16_17, DatabaseMigrations.MIGRATION_17_18, DatabaseMigrations.MIGRATION_18_19,
            DatabaseMigrations.MIGRATION_19_20, DatabaseMigrations.MIGRATION_20_21, DatabaseMigrations.MIGRATION_21_22, DatabaseMigrations.MIGRATION_22_23, DatabaseMigrations.MIGRATION_23_24, DatabaseMigrations.MIGRATION_24_25, DatabaseMigrations.MIGRATION_25_26, DatabaseMigrations.MIGRATION_26_27, DatabaseMigrations.MIGRATION_27_28, DatabaseMigrations.MIGRATION_28_29, DatabaseMigrations.MIGRATION_29_30
        ).build()
    }

    @Provides
    @Singleton
    fun provideMemoryDao(database: AppDatabase): MemoryDao {
        return database.memoryDao()
    }

    @Provides
    @Singleton
    fun provideConversationDao(database: AppDatabase): ConversationDao {
        return database.conversationDao()
    }

    @Provides
    @Singleton
    fun provideMessageDao(database: AppDatabase): MessageDao {
        return database.messageDao()
    }

    @Provides
    @Singleton
    fun provideTestCaseDao(database: AppDatabase): TestCaseDao {
        return database.testCaseDao()
    }

    @Provides
    @Singleton
    fun provideTestReportDao(database: AppDatabase): TestReportDao {
        return database.testReportDao()
    }

    @Provides
    @Singleton
    fun provideTestRunDao(database: AppDatabase): TestRunDao {
        return database.testRunDao()
    }

    @Provides
    @Singleton
    fun providePerformanceSessionDao(database: AppDatabase): PerformanceSessionDao {
        return database.performanceSessionDao()
    }

    @Provides
    @Singleton
    fun providePerformanceSampleDao(database: AppDatabase): PerformanceSampleDao {
        return database.performanceSampleDao()
    }

    @Provides
    @Singleton
    fun providePerformanceResponseEventDao(database: AppDatabase): PerformanceResponseEventDao {
        return database.performanceResponseEventDao()
    }

    @Provides
    @Singleton
    fun providePerformanceResetEventDao(database: AppDatabase): com.alipay.pi.data.db.PerformanceResetEventDao {
        return database.performanceResetEventDao()
    }

    @Provides
    @Singleton
    fun provideMemoryManager(memoryDao: MemoryDao, gson: Gson): MemoryManager {
        return MemoryManager(memoryDao, com.alipay.pi.memory.MemoryRecordCodec(gson))
    }

    @Provides
    @Singleton
    fun provideAgentRegistry(memoryManager: MemoryManager): AgentRegistry {
        return AgentRegistry(memoryManager)
    }

    @Provides
    @Singleton
    fun provideConfigRepository(@ApplicationContext context: Context, gson: Gson): ConfigRepository {
        return ConfigRepository(context, gson)
    }

    @Provides
    @Singleton
    fun provideRunningConfigRepository(@ApplicationContext context: Context, gson: Gson): RunningConfigRepository {
        return RunningConfigRepository(context, gson)
    }

    @Provides
    @Singleton
    fun provideAgentConfigRepository(@ApplicationContext context: Context, gson: Gson): AgentConfigRepository {
        return AgentConfigRepository(context, gson)
    }

    @Provides
    @Singleton
    fun provideAttachmentStorage(@ApplicationContext context: Context): com.alipay.pi.data.repository.AttachmentStorage {
        return com.alipay.pi.data.repository.AttachmentStorage(context)
    }

    @Provides
    @Singleton
    fun provideChatRepository(
        okHttpClient: OkHttpClient,
        gson: Gson,
        attachmentStorage: com.alipay.pi.data.repository.AttachmentStorage
    ): ChatRepository {
        return ChatRepository(okHttpClient, gson, attachmentStorage)
    }

    @Provides
    @Singleton
    fun provideConversationRepository(
        conversationDao: ConversationDao,
        messageDao: MessageDao,
        gson: Gson,
        attachmentStorage: com.alipay.pi.data.repository.AttachmentStorage
    ): ConversationRepository {
        return ConversationRepository(conversationDao, messageDao, gson, attachmentStorage)
    }

    @Provides
    @Singleton
    fun provideSkillConfigRepository(@ApplicationContext context: Context, gson: Gson): SkillConfigRepository {
        return SkillConfigRepository(context, gson)
    }

    @Provides
    @Singleton
    fun provideTestRepository(
        testCaseDao: TestCaseDao,
        testReportDao: TestReportDao,
        testRunDao: TestRunDao,
        gson: Gson,
        evidenceStorage: com.alipay.pi.testing.EvidenceStorage
    ): TestRepository {
        return TestRepository(testCaseDao, testReportDao, testRunDao, gson, evidenceStorage)
    }

    @Provides
    @Singleton
    fun provideEvidenceStorage(@ApplicationContext context: Context): com.alipay.pi.testing.EvidenceStorage {
        return com.alipay.pi.testing.EvidenceStorage(context.filesDir)
    }

    @Provides
    @Singleton
    fun providePerformanceCollector(
        @ApplicationContext context: Context,
        adbManager: AdbManager
    ): com.alipay.pi.testing.PerformanceCollector {
        return com.alipay.pi.testing.PerformanceCollector(context, adbManager)
    }

    @Provides
    @Singleton
    fun provideSoloPiSettingsRepository(@ApplicationContext context: Context): com.alipay.pi.data.repository.SoloPiSettingsRepository {
        return com.alipay.pi.data.repository.SoloPiSettingsRepository(context)
    }

    @Provides
    @Singleton
    fun provideLogcatCollector(
        evidenceStorage: com.alipay.pi.testing.EvidenceStorage
    ): com.alipay.pi.testing.LogcatCollector {
        return com.alipay.pi.testing.LogcatCollector(evidenceStorage::openOutput)
    }

    @Provides
    @Singleton
    fun provideSkillRegistry(
        @ApplicationContext context: Context,
        okHttpClient: OkHttpClient,
        gson: Gson,
        memoryManager: MemoryManager,
        agentRegistry: AgentRegistry,
        a2aRegistry: com.alipay.pi.a2a.A2ARegistry,
        skillConfigRepository: SkillConfigRepository,
        runningConfigRepository: RunningConfigRepository,
        adbManager: AdbManager,
        screenshotJudge: com.alipay.pi.testing.ScreenshotJudge,
        testExecutionEngine: com.alipay.pi.testing.TestExecutionEngine,
        testRepository: com.alipay.pi.data.repository.TestRepository,
        directRecordingCoordinator: com.alipay.pi.testing.DirectRecordingCoordinator,
        performanceCollector: com.alipay.pi.testing.PerformanceCollector,
        performanceSessionRepository: com.alipay.pi.data.repository.PerformanceSessionRepository,
        performanceSessionUploader: com.alipay.pi.testing.PerformanceSessionUploader,
        performanceStressController: com.alipay.pi.testing.PerformanceStressController,
        screenRecordingSkill: com.alipay.pi.skill.builtin.ScreenRecordingSkill,
        soloPiWorkflowSkill: com.alipay.pi.skill.builtin.SoloPiWorkflowSkill,
        networkRestrictionSkill: com.alipay.pi.skill.builtin.NetworkRestrictionSkill,
        screenRecordingRepository: com.alipay.pi.data.repository.ScreenRecordingRepository,
        soloPiSettingsRepository: com.alipay.pi.data.repository.SoloPiSettingsRepository,
        toastEventTracker: com.alipay.pi.service.accessibility.ToastEventTracker,
        operationGate: com.alipay.pi.testing.TestOperationGate,
        agentConfigRepository: com.alipay.pi.data.repository.AgentConfigRepository,
        memoryPreferences: com.alipay.pi.memory.MemoryPreferences,
        wechatReplyCandidates: com.alipay.pi.wechat.WechatReplyCandidates,
        wechatReplyRuleRepository: com.alipay.pi.wechat.WechatReplyRuleRepository,
        wechatReplyStatus: com.alipay.pi.wechat.WechatReplyStatus,
        secondaryWechatBinding: com.alipay.pi.wechat.SecondaryWechatBindingCoordinator
    ): SkillRegistry {
        val registry = SkillRegistry(skillConfigRepository, runningConfigRepository)
        // Register built-in skills
        registry.register(GetCurrentTimeSkill())
        registry.register(DeviceInfoSkill(context))
        registry.register(WebSearchSkill(okHttpClient, gson))
        // Register clipboard and notification skills
        registry.register(ClipboardSkill(context))
        registry.register(NotificationSkill(context))
        registry.register(com.alipay.pi.skill.builtin.PermissionSetupSkill(context, adbManager))
        // Register memory skills
        registry.register(MemoryUpsertSkill(memoryManager))
        registry.register(MemorySearchSkill(memoryManager, memoryPreferences::isEnabled))
        registry.register(MemoryDeleteSkill(memoryManager))
        registry.register(SetTimezoneSkill(memoryManager))
        // Register multi-agent skills
        a2aRegistry.let { /* ensure constructed — registrar@Application already triggers it; kept for ordering clarity */ }
        registry.register(ChatWithAgentSkill(a2aRegistry))
        registry.register(ListAgentsSkill(agentRegistry, a2aRegistry))
        registry.register(com.alipay.pi.skill.builtin.AgentConfigSkill(agentConfigRepository))
        registry.register(com.alipay.pi.skill.builtin.WechatReplySetupSkill(context, wechatReplyCandidates, wechatReplyRuleRepository, agentConfigRepository, wechatReplyStatus, secondaryWechatBinding))
        // Register code execution skills
        registry.register(PythonSkill(context))
        registry.register(NodeJsSkill(context))
        // Register phone automation skill (accessibility + ADB fallback)
        val adbFallbackExecutor = AdbFallbackExecutor(adbManager, context)
        val phoneAutomationSkill = PhoneAutomationSkill(
                context,
                adbFallbackExecutor,
                soloPiSettingsRepository,
                toastEventTracker,
                screenRecordingRepository,
                operationGate = operationGate
        )
        registry.register(phoneAutomationSkill)
        registry.register(com.alipay.pi.skill.builtin.SecondaryDisplaySkill(phoneAutomationSkill, operationGate))
        registry.register(com.alipay.pi.skill.builtin.SecondaryWechatManualSkill(operationGate))
        registry.register(com.alipay.pi.skill.builtin.SecondaryTakeoverSkill())
        // Register batch execution skill (must be after registry is populated)
        registry.register(RunToolBatchSkill(registry))
        // Register test assertion skill (needs registry to invoke phone_get_ui_tree / phone_screenshot)
        registry.register(TestAssertionSkill(registry, screenshotJudge))
        // Register test case run skill (lets the Agent list/replay cases by natural language)
        registry.register(TestRunSkill(testRepository, testExecutionEngine, directRecordingCoordinator, gson,
            accessibilityGranted = { com.alipay.pi.service.permission.CapabilityPermission.ACCESSIBILITY.isGranted(context) }))
        // Register performance collector skill (dumpsys/BatteryManager-backed, no root)
        registry.register(
            PerformanceSkill(
                performanceCollector,
                performanceSessionRepository,
                performanceSessionUploader,
                performanceStressController,
                gson,
                context
            )
        )
        registry.register(screenRecordingSkill)
        registry.register(soloPiWorkflowSkill)
        registry.register(networkRestrictionSkill)

        // Load custom skills and ADB imports asynchronously
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            // Ensure import directories exist
            SkillLoader.ensureImportDirs(context)
            // Load previously saved custom skills
            registry.applicationContext = context.applicationContext
            registry.loadCustomSkills()
            // Load skills from ADB import directory
            registry.loadFromAdbImport(context)
        }

        return registry
    }

    @Provides
    @Singleton
    fun provideMcpManager(
        okHttpClient: OkHttpClient,
        gson: Gson,
        skillRegistry: SkillRegistry
    ): McpManager {
        return McpManager(okHttpClient, gson, skillRegistry)
    }
}
