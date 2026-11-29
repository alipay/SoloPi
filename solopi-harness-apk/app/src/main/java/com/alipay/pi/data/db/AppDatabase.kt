package com.alipay.pi.data.db

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        MemoryEntity::class,
        MemoryFts::class,
        ConversationEntity::class,
        MessageEntity::class,
        TestCaseEntity::class,
        TestReportEntity::class,
        TestRunEntity::class,
        PerformanceSessionEntity::class,
        PerformanceSampleEntity::class,
        PerformanceResponseEventEntity::class,
        PerformanceResetEventEntity::class,
        MessagingArchiveEntity::class
    ],
    version = 30,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun messagingArchiveDao(): MessagingArchiveDao
    abstract fun memoryDao(): MemoryDao
    abstract fun conversationDao(): ConversationDao
    abstract fun messageDao(): MessageDao
    abstract fun testCaseDao(): TestCaseDao
    abstract fun testReportDao(): TestReportDao
    abstract fun testRunDao(): TestRunDao
    abstract fun performanceSessionDao(): PerformanceSessionDao
    abstract fun performanceSampleDao(): PerformanceSampleDao
    abstract fun performanceResponseEventDao(): PerformanceResponseEventDao
    abstract fun performanceResetEventDao(): PerformanceResetEventDao
}
