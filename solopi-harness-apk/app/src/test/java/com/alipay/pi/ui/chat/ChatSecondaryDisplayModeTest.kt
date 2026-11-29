package com.alipay.pi.ui.chat

import com.alipay.pi.data.model.SoloPiSettings
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatSecondaryDisplayModeTest {
    @Test fun focusModeRequiresSecondaryDisplayAndExplicitOptIn() {
        assertEquals(SecondaryDisplayFocusMode.ISOLATED, chatSecondaryDisplayFocusMode(SoloPiSettings()))
        assertEquals(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS,
            chatSecondaryDisplayFocusMode(SoloPiSettings(secondaryDisplayInteractiveFocusEnabled = true)))
        assertNull(chatSecondaryDisplayFocusMode(SoloPiSettings(
            secondaryDisplayControlEnabled = false, secondaryDisplayInteractiveFocusEnabled = true)))
    }

    @Test fun directWechatSendCanTakeFocusOnlyWithinEnabledSecondaryDisplay() {
        assertEquals(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS,
            chatSecondaryDisplayFocusMode(SoloPiSettings(), directWechatSend = true))
        assertNull(chatSecondaryDisplayFocusMode(
            SoloPiSettings(secondaryDisplayControlEnabled = false), directWechatSend = true))
    }
}
