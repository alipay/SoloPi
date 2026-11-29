package com.alipay.pi.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.memory.MessagingArchive
import com.alipay.pi.memory.MessagingRecordKind
import com.alipay.pi.wechat.WechatReplyRule
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessagingArchiveInstrumentedTest {
    @Test fun encryptedMessagesAreDeduplicatedSearchableAcrossAppsAndIsolatedByAgent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val archive = MessagingArchive(database, Gson())
            val wechat = WechatReplyRule(id = "binding-a", shortcutId = "test", personKey = "test",
                displayName = "Test A", agentId = "agent-a")
            val ding = wechat.copy(id = "binding-b", packageName = "com.example.dingtalk", displayName = "Test B")
            val other = ding.copy(agentId = "agent-b")
            val kind = MessagingRecordKind.INCOMING
            val body = "Blue elephant reservation moved to Friday"
            assertTrue(archive.record(wechat, "event-a", 100, kind, body) > 0)
            assertEquals(-1L, archive.record(wechat, "event-a", 100, kind, body))
            assertTrue(archive.record(ding, "event-a", 200, kind, "Blue elephant reservation confirmed") > 0)
            assertTrue(archive.record(other, "event-a", 300, kind, "Blue elephant private account") > 0)
            val raw = database.messagingArchiveDao().page("agent-a", Long.MAX_VALUE, "com.tencent.mm", null, 10).single()
            assertFalse(raw.payload.contains(body))
            assertFalse(raw.payload.contains("Test A"))
            val result = archive.search("agent-a", "Blue elephant reservation", "")
            assertEquals(2, result.size)
            assertTrue(result.none { it.excerpt.contains("private account") })
            val entry = archive.page("agent-a", Long.MAX_VALUE, null, "binding-a", "Friday").single()
            assertEquals("Test A", entry.contactName)
            assertFalse(archive.delete("agent-b", entry.sequence))
            assertTrue(archive.delete("agent-a", entry.sequence))
            assertEquals(-1L, archive.record(wechat, "event-a", 100, kind, body))
            assertTrue(archive.page("agent-a", Long.MAX_VALUE, null, "binding-a", "").isEmpty())
        } finally {
            database.close()
        }
    }
}
