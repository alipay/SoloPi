package com.alipay.pi.service.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WeChatMessageSelectionTest {
    private val self = PersonIdentity("self", "wechat:self", "Me")
    private val sender = PersonIdentity("sender", "wechat:sender", "Friend")

    private fun message(person: PersonIdentity? = sender, text: String? = "private message", time: Long = 10, attachment: Boolean = false) =
        IncomingMessage(person, text, time, attachment)

    private fun snapshot(vararg messages: IncomingMessage, isGroup: Boolean = false, me: PersonIdentity? = self,
                         key: String = "notification", shortcut: String = "shortcut") =
        MessageSnapshot(key, shortcut, isGroup, me, messages.toList())

    @Test fun selectsLatestIncomingMessageAndDoesNotPrintIt() {
        val selected = WeChatMessageSelection.select(snapshot(message(time = 1), message(self, "sent", 2), message(time = 3)))
        assertNotNull(selected)
        assertEquals("key:sender", selected!!.personKey)
        assertEquals("Friend", selected.senderDisplayName)
        assertEquals(3L, selected.timestamp)
        assertEquals(64, selected.fingerprint.length)
        assertFalse(selected.toString().contains("private message"))
        assertFalse(message().toString().contains("private message"))
    }

    @Test fun rejectsSelfAndAmbiguousLatestMessages() {
        assertNull(WeChatMessageSelection.select(snapshot(message(time = 1), message(self, "outgoing", 2))))
        assertNull(WeChatMessageSelection.select(snapshot(message(time = 1), message(null, "outgoing", 2))))
        assertNull(WeChatMessageSelection.select(snapshot(message(time = 3), message(self, "same time", 3))))
    }

    @Test fun rejectsGroupsUnknownSendersAndMissingIdentity() {
        assertNull(WeChatMessageSelection.select(snapshot(message(), isGroup = true)))
        assertNull(WeChatMessageSelection.select(snapshot(message(), me = null)))
        assertNull(WeChatMessageSelection.select(snapshot(message(), me = PersonIdentity(null, null, "Me"))))
        assertNull(WeChatMessageSelection.select(snapshot(message(person = PersonIdentity(null, null, "Friend")))))
        assertNull(WeChatMessageSelection.select(snapshot(message(person = PersonIdentity(null, "uri:friend", "Friend")),
            me = PersonIdentity("self", null, "Me"))))
        assertNull(WeChatMessageSelection.select(snapshot(message(), message(PersonIdentity("other", null, "Other"), time = 2))))
        assertNull(WeChatMessageSelection.select(snapshot(message(), shortcut = "")))
    }

    @Test fun rejectsAttachmentsEmptyTextAndInvalidTime() {
        assertNull(WeChatMessageSelection.select(snapshot(message(attachment = true))))
        assertNull(WeChatMessageSelection.select(snapshot(message(text = " "))))
        assertNull(WeChatMessageSelection.select(snapshot(message(text = "a".repeat(8_001)))))
        assertNull(WeChatMessageSelection.select(snapshot(message(time = 0))))
    }

    @Test fun identityFallsBackToStableUri() {
        val senderWithUri = PersonIdentity(null, "wechat:friend", "Friend")
        val selfWithUri = PersonIdentity(null, "wechat:self", "Me")
        assertEquals("uri:wechat:friend", WeChatMessageSelection.select(snapshot(message(senderWithUri), me = selfWithUri))?.personKey)
    }

    @Test fun conflictingStableIdentifiersAreNotTreatedAsTheSamePerson() {
        val conflict = PersonIdentity("other", "wechat:sender", "Someone")
        assertNull(WeChatMessageSelection.select(snapshot(message(conflict, time = 1), message(time = 2))))
        val conflictingSelf = PersonIdentity("self", "wechat:other", "Me")
        assertNull(WeChatMessageSelection.select(snapshot(message(conflictingSelf))))
    }
}
