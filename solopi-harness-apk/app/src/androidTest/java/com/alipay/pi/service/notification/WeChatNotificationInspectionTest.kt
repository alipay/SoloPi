package com.alipay.pi.service.notification

import android.app.Notification
import android.app.Person
import android.os.Process
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.wechat.WechatNotificationCompatibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WeChatNotificationInspectionTest {
    @Test fun incompatibleNotificationsReportReasonWithoutMessageOrIdentity() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val user = Person.Builder().setName("private-name").setKey("private-key").build()
        val style = Notification.MessagingStyle(user).setGroupConversation(false)
            .addMessage("private-message", System.currentTimeMillis(), user)
        val ordinary = Notification.Builder(context, "test").setContentText("private-message").build()
        val noIdentity = Notification.Builder(context, "test").setStyle(style).build()
        val noAction = Notification.Builder(context, "test").setStyle(style).setShortcutId("private-shortcut").build()
        listOf(
            ordinary to WechatNotificationCompatibility.UNSUPPORTED_FORMAT,
            noIdentity to WechatNotificationCompatibility.MISSING_IDENTITY,
            noAction to WechatNotificationCompatibility.NO_REPLY_ACTION,
        ).forEach { (notification, expected) ->
            val sbn = StatusBarNotification("com.tencent.mm", "com.tencent.mm", 1, null, 0, 0, 0,
                notification, Process.myUserHandle(), System.currentTimeMillis())
            val inspection = WeChatNotificationParser.inspect(sbn)
            assertEquals(expected, inspection.compatibility)
            assertFalse(inspection.toString().contains("private-"))
        }
    }
}
