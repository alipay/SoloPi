package com.alipay.pi.service.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Intent
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.wechat.WechatNotificationCompatibility
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessagingNotificationInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val self = Person.Builder().setKey("test-self").setName("Me").build()
    private val peer = Person.Builder().setKey("test-peer").setName("Contact").build()
    private val now = System.currentTimeMillis()

    @Test fun verifiedMessagesCanBeArchivedWithoutQuickReply() {
        val observed = WeChatNotificationParser.inspectMessaging(notification(moveSelfLast = true))
        assertEquals(WechatNotificationCompatibility.NO_REPLY_ACTION, observed.compatibility)
        assertNull(observed.candidate)
        val conversation = requireNotNull(observed.conversation)
        assertEquals("key:test-peer", conversation.personKey)
        assertEquals(listOf(true, false), conversation.messages.map { it.incoming })
        assertEquals(listOf("Test incoming", "Test outgoing"), conversation.messages.map { it.text })
    }

    @Test fun appMayReplyOnlyThroughItsOwnActionAndForIncomingText() {
        val localAction = PendingIntent.getBroadcast(context, 171, Intent("solopi.test.MESSAGING").setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
        try {
            val valid = WeChatNotificationParser.inspectMessaging(notification(intent = localAction))
            assertEquals(context.packageName, valid.candidate?.packageName)
            assertEquals("Test incoming", valid.candidate?.text)
            val wrongPackage = WeChatNotificationParser.inspectMessaging(notification(intent = localAction, packageName = "com.example.other"))
            assertNull(wrongPackage.candidate)
            assertNotNull(wrongPackage.conversation)
            assertNull(WeChatNotificationParser.inspectMessaging(notification(intent = localAction, moveSelfLast = true)).candidate)
            assertNull(WeChatNotificationParser.inspectMessaging(notification(intent = localAction, group = true)).conversation)
        } finally {
            localAction.cancel()
        }
    }

    private fun notification(intent: PendingIntent? = null, group: Boolean = false, moveSelfLast: Boolean = false,
                             packageName: String = context.packageName): StatusBarNotification {
        val style = Notification.MessagingStyle(self).setGroupConversation(group).addMessage("Test incoming", now - 400, peer)
        if (moveSelfLast) style.addMessage("Test outgoing", now - 100, null as Person?)
        val builder = Notification.Builder(context, "test").setStyle(style).setShortcutId("test-chat")
        if (intent != null) {
            val action = Notification.Action.Builder(null, "Reply", intent)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                .addRemoteInput(RemoteInput.Builder("reply").build()).build()
            builder.addAction(action)
        }
        return StatusBarNotification(packageName, packageName, 1, null, 0, 0, 0, builder.build(), Process.myUserHandle(), now)
    }
}
