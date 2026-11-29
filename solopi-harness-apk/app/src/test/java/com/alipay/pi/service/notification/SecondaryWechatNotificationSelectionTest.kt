package com.alipay.pi.service.notification

import com.alipay.pi.service.notification.SecondaryWechatNotificationDiagnostic.HistoryForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SecondaryWechatNotificationSelectionTest {
    private fun fields(
        packageName: String = "com.tencent.mm", currentUser: Boolean = true,
        intentCreatorPackage: String? = "com.tencent.mm", intentCreatorCurrentUser: Boolean = true,
        intentIsActivity: Boolean = true,
        key: String = "notification", postedAt: Long = 42, now: Long = 43, connection: Long = 1, revision: Long = 1,
        groupSummary: Boolean = false, grouped: Boolean = false, groupConversation: Boolean = false,
        count: Int = 0, template: String? = null, hasMessages: Boolean = false,
        hasLines: Boolean = false, hasSummary: Boolean = false,
        text: String? = "private text", bigText: String? = null,
        historicMessages: HistoryForm = HistoryForm.ABSENT, remoteInputHistory: HistoryForm = HistoryForm.ABSENT,
    ) = SecondaryWechatNotificationFields(packageName, currentUser, intentCreatorPackage, intentCreatorCurrentUser,
        intentIsActivity, key, postedAt, now, connection, revision, groupSummary, grouped,
        groupConversation, count, template, hasMessages, hasLines, hasSummary, text, bigText,
        historicMessagesForm = historicMessages, remoteInputHistoryForm = remoteInputHistory)

    @Test fun singleTextProducesRedactedSignal() {
        val source = fields(bigText = "private text")
        val signal = SecondaryWechatNotificationSelection.select(source)
        assertNotNull(signal)
        assertEquals(secondaryWechatTextHash("private text"), signal!!.textHash)
        assertEquals(42, signal.postedAt)
        assertFalse(source.toString().contains("private text"))
        assertFalse(signal.toString().contains("private text"))
    }

    @Test fun rejectsGroupAndMergedNotificationForms() {
        val invalid = listOf(fields(groupSummary = true), fields(grouped = true), fields(groupConversation = true),
            fields(count = -1), fields(hasMessages = true), fields(hasLines = true),
            fields(remoteInputHistory = HistoryForm.SINGLE), fields(template = "android.app.Notification\$InboxStyle"),
            fields(hasSummary = true), fields(bigText = "different"), fields(text = "line one\nline two"))
        invalid.forEach { assertNull(SecondaryWechatNotificationSelection.select(it)) }
    }

    @Test fun rejectsMissingIdentityAndUnsafeTextBoundaries() {
        val invalid = listOf(fields(key = ""), fields(key = "x".repeat(1025)), fields(postedAt = 0),
            fields(connection = 0), fields(revision = 0), fields(text = null), fields(text = "  "),
            fields(text = "x".repeat(4001)), fields(text = "one\rtwo"))
        invalid.forEach { assertNull(SecondaryWechatNotificationSelection.select(it)) }
    }

    @Test fun rejectsOtherPackagesUsersAndNonActivityTargets() {
        val invalid = listOf(fields(packageName = "other"), fields(currentUser = false),
            fields(intentCreatorPackage = null), fields(intentCreatorPackage = "other"),
            fields(intentCreatorCurrentUser = false), fields(intentIsActivity = false))
        invalid.forEach { assertNull(SecondaryWechatNotificationSelection.select(it)) }
    }

    @Test fun rejectsFutureAndExpiredNotifications() {
        assertNull(SecondaryWechatNotificationSelection.select(fields(postedAt = 44)))
        assertNotNull(SecondaryWechatNotificationSelection.select(fields(now = 120_042)))
        assertNull(SecondaryWechatNotificationSelection.select(fields(now = 120_043)))
    }

    @Test fun changeIsDistinguishableAndEachSignalUsesItsOwnRevision() {
        val first = SecondaryWechatNotificationSelection.select(fields(revision = 1))!!
        val second = SecondaryWechatNotificationSelection.select(fields(revision = 2, text = "changed"))!!
        assertFalse(first.textHash == second.textHash)
        assertEquals(1, first.revision)
        assertEquals(2, second.revision)
    }

    @Test fun diagnosticContainsOnlyFixedCategoriesAndUsesSameEligibility() {
        val secret = "private-微信-content"
        val cases = listOf(
            fields(text = secret), fields(text = secret, grouped = true),
            fields(text = secret, intentIsActivity = false), fields(text = null),
            fields(text = secret, bigText = "different"), fields(text = secret, now = 120_043),
        )
        for (source in cases) {
            val diagnostic = SecondaryWechatNotificationDiagnostic.from(source)
            assertEquals(SecondaryWechatNotificationSelection.select(source) != null, diagnostic.preliminaryEligible)
            assertFalse(diagnostic.toString().contains(secret))
            assertFalse(diagnostic.toString().contains("notification"))
        }
        assertEquals(SecondaryWechatNotificationDiagnostic.TextForm.MISSING,
            SecondaryWechatNotificationDiagnostic.from(fields(text = null)).textForm)
        assertEquals(SecondaryWechatNotificationDiagnostic.BigTextForm.DIFFERENT,
            SecondaryWechatNotificationDiagnostic.from(fields(bigText = "other")).bigTextForm)
    }

    @Test fun historyArrayDiagnosticsDifferentiateMissingNullSizeAndMalformedValues() {
        fun classify(present: Boolean, value: Any?) = classifyHistoryArray(present, value) { it is CharSequence }
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.ABSENT, classify(false, null))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.NULL, classify(true, null))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.EMPTY, classify(true, emptyArray<CharSequence>()))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.SINGLE, classify(true, arrayOf("secret")))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.MULTIPLE, classify(true, arrayOf("secret", "other")))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.INVALID, classify(true, arrayOf<Any?>(null)))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.INVALID, classify(true, "not an array"))
        assertEquals(SecondaryWechatNotificationDiagnostic.HistoryForm.OVERSIZED, classify(true, Array(33) { "secret" }))
    }

    @Test fun anUnreadBadgeCountCanDescribeOnePreview() {
        assertEquals(SecondaryWechatNotificationDiagnostic.NumberForm.NEGATIVE, SecondaryWechatNotificationDiagnostic.from(fields(count = -1)).numberForm)
        assertEquals(SecondaryWechatNotificationDiagnostic.NumberForm.ZERO, SecondaryWechatNotificationDiagnostic.from(fields(count = 0)).numberForm)
        assertEquals(SecondaryWechatNotificationDiagnostic.NumberForm.ONE, SecondaryWechatNotificationDiagnostic.from(fields(count = 1)).numberForm)
        assertEquals(SecondaryWechatNotificationDiagnostic.NumberForm.MULTIPLE, SecondaryWechatNotificationDiagnostic.from(fields(count = 2)).numberForm)
        assertNotNull(SecondaryWechatNotificationSelection.select(fields(count = 2, remoteInputHistory = HistoryForm.NULL)))
        assertNull(SecondaryWechatNotificationSelection.select(fields(count = 2, hasLines = true)))
        assertNull(SecondaryWechatNotificationSelection.select(fields(count = 2, hasSummary = true)))
        assertNull(SecondaryWechatNotificationSelection.select(fields(remoteInputHistory = HistoryForm.SINGLE)))
    }

    @Test fun nullableAndEmptyHistoryExtrasDoNotCountAsMessages() {
        val emptyForms = setOf(HistoryForm.ABSENT, HistoryForm.NULL, HistoryForm.EMPTY)
        for (form in HistoryForm.entries) {
            for (source in listOf(fields(historicMessages = form), fields(remoteInputHistory = form))) {
                val diagnostic = SecondaryWechatNotificationDiagnostic.from(source)
                assertEquals(form !in emptyForms, diagnostic.history)
                assertEquals(form in emptyForms, diagnostic.preliminaryEligible)
                assertEquals(form in emptyForms, SecondaryWechatNotificationSelection.select(source) != null)
            }
        }
    }
}
