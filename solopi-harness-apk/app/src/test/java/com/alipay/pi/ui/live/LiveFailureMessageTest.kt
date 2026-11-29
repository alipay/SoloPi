package com.alipay.pi.ui.live

import com.alipay.pi.R
import com.alipay.pi.service.adb.AdbConnectionState
import org.junit.Assert.assertEquals
import org.junit.Test

class LiveFailureMessageTest {
    @Test fun localDebuggingStatusDistinguishesConnectionAndFailure() {
        assertEquals(R.string.live_local_not_connected, localAdbStatus(AdbConnectionState.Disconnected, false))
        assertEquals(R.string.live_local_connecting, localAdbStatus(AdbConnectionState.Connecting, false))
        assertEquals(R.string.live_local_connect_failed, localAdbStatus(AdbConnectionState.Error("detail"), false))
        assertEquals(R.string.live_local_not_connected, localAdbStatus(AdbConnectionState.Connected, false))
        assertEquals(R.string.live_local_connected, localAdbStatus(AdbConnectionState.Connected, true))
    }
    @Test fun knownFailureReasonsHaveSpecificRecoveryMessages() {
        assertEquals(R.string.live_error_accessibility_lost, liveFailureMessage("accessibility_unavailable"))
        assertEquals(R.string.live_error_window_changed, liveFailureMessage("window_changed"))
        assertEquals(R.string.live_error_window_changed, liveFailureMessage("unsafe_or_changed_window"))
        assertEquals(R.string.live_error_display, liveFailureMessage("display_unavailable"))
        assertEquals(R.string.live_error_activity_probe, liveFailureMessage("activity_probe_failed"))
        assertEquals(R.string.live_error_session_unavailable, liveFailureMessage("session_unavailable"))
        assertEquals(R.string.live_status_failed, liveFailureMessage("unknown"))
    }
}
