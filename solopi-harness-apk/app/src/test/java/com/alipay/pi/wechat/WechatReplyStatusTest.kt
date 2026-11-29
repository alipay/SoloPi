package com.alipay.pi.wechat

import org.junit.Assert.assertEquals
import org.junit.Test

class WechatReplyStatusTest {
    @Test fun secondaryDiagnosticCanBeClearedIndependently() {
        val status = WechatReplyStatus()
        status.observeSecondaryDiagnostic("first", SecondaryWechatDiagnosticState.Unavailable)
        assertEquals(SecondaryWechatDiagnosticState.Unavailable, status.secondaryDiagnostic.value)
        status.clearSecondaryDiagnostic()
        assertEquals(SecondaryWechatDiagnosticState.NotObserved, status.secondaryDiagnostic.value)
        assertEquals(WechatNotificationCompatibility.NO_NOTIFICATION, status.compatibility.value)
    }
    @Test fun secondaryDiagnosticIgnoresRemovalOfOlderNotification() {
        val status = WechatReplyStatus()
        status.observeSecondaryDiagnostic("old", SecondaryWechatDiagnosticState.Unavailable)
        status.observeSecondaryDiagnostic("new", SecondaryWechatDiagnosticState.Unavailable)
        status.removeSecondaryDiagnostic("old")
        assertEquals(SecondaryWechatDiagnosticState.Unavailable, status.secondaryDiagnostic.value)
        status.removeSecondaryDiagnostic("new")
        assertEquals(SecondaryWechatDiagnosticState.NotObserved, status.secondaryDiagnostic.value)
        status.observeSecondaryDiagnostic("new", SecondaryWechatDiagnosticState.Unavailable)
        status.clearSecondaryDiagnostic()
        status.removeSecondaryDiagnostic("new")
        assertEquals(SecondaryWechatDiagnosticState.NotObserved, status.secondaryDiagnostic.value)
    }
    @Test fun compatibilityDoesNotOverwriteReplyStateAndCanBeCleared() {
        val status = WechatReplyStatus()
        status.set(WechatReplyRuntimeState.PROCESSING)
        status.setCompatibility(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        assertEquals(WechatReplyRuntimeState.PROCESSING, status.state.value)
        assertEquals(WechatNotificationCompatibility.UNSUPPORTED_FORMAT, status.compatibility.value)
        status.setCompatibility(WechatNotificationCompatibility.NO_NOTIFICATION)
        assertEquals(WechatReplyRuntimeState.PROCESSING, status.state.value)
        assertEquals(WechatNotificationCompatibility.NO_NOTIFICATION, status.compatibility.value)
    }
}
