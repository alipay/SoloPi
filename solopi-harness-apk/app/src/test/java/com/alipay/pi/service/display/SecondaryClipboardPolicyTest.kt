package com.alipay.pi.service.display

import org.junit.Assert.assertEquals
import org.junit.Test

class SecondaryClipboardPolicyTest {
    @Test fun restoresOnlyWhenClipboardStillContainsOurValue() {
        assertEquals(ClipboardRestoreAction.RESTORE, secondaryClipboardRestoreAction(false, ClipboardObservation.OURS))
        assertEquals(ClipboardRestoreAction.CLEAR, secondaryClipboardRestoreAction(true, ClipboardObservation.OURS))
    }

    @Test fun doesNotOverwriteNewOrClearedUserClipboard() {
        for (priorEmpty in listOf(false, true)) {
            assertEquals(ClipboardRestoreAction.LEAVE, secondaryClipboardRestoreAction(priorEmpty, ClipboardObservation.EMPTY))
            assertEquals(ClipboardRestoreAction.LEAVE, secondaryClipboardRestoreAction(priorEmpty, ClipboardObservation.OTHER))
            assertEquals(ClipboardRestoreAction.UNCONFIRMED, secondaryClipboardRestoreAction(priorEmpty, ClipboardObservation.UNREADABLE))
        }
    }
}
