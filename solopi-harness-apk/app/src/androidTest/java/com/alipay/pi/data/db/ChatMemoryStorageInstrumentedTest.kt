package com.alipay.pi.data.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.memory.MemoryManager
import com.alipay.pi.memory.MemoryRecordCodec
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatMemoryStorageInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun migrationPreservesExistingMemoryAndItsOwner() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .callback(object : SupportSQLiteOpenHelper.Callback(28) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE memories (id TEXT NOT NULL PRIMARY KEY, topic TEXT NOT NULL, content TEXT NOT NULL, agentId TEXT NOT NULL)")
                        db.execSQL("INSERT INTO memories VALUES ('legacy', 'language', 'Chinese', 'agent-a')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.use {
            val db = it.writableDatabase
            DatabaseMigrations.MIGRATION_28_29.migrate(db)
            db.query("SELECT topic, content, agentId, pending, pinned, protectedText FROM memories WHERE id = 'legacy'").use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("language", row.getString(0))
                assertEquals("Chinese", row.getString(1))
                assertEquals("agent-a", row.getString(2))
                assertEquals(0, row.getInt(3))
                assertEquals(0, row.getInt(4))
                assertTrue(row.isNull(5))
            }
        }
    }

    @Test
    fun encryptedRowsRoundTripAndProcedureApprovalIsAtomic() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.memoryDao()
            val codec = MemoryRecordCodec(Gson())
            val manager = MemoryManager(dao, codec)
            val source = MemorySource("以后导出先检查再压缩", "conversation-a")
            val initial = requireNotNull(manager.saveFromChat("agent-a", "export", "导出先检查再压缩", "导出", "procedure", "project", source) { true })
            val raw = requireNotNull(dao.getById(initial.latest.id))
            assertTrue(raw.topic.isEmpty() && raw.content.isEmpty() && raw.keywords.isEmpty())
            assertNotNull(raw.protectedText)
            assertNull(codec.decode(raw.copy(agentId = "agent-b")))
            assertTrue(manager.search("导出", "agent-a").isEmpty())
            assertTrue(manager.approve(initial.latest.id, initial.latest.updatedAt))
            val existing = manager.listAll("agent-a").single()
            assertEquals(source, existing.source)
            assertFalse(existing.pending)
            val next = requireNotNull(manager.saveFromChat("agent-a", "export", "导出先检查再归档", "导出", "procedure", "project",
                source.copy(quote = "以后导出先检查再归档"), expected = existing) { true })
            assertTrue(manager.approve(next.latest.id, next.latest.updatedAt))
            assertNull(dao.getById(existing.id))
            assertEquals("导出先检查再归档", manager.listAll("agent-a").single().content)
        } finally {
            database.close()
        }
    }
}
