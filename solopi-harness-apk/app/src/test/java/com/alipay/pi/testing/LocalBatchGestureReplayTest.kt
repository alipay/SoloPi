package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class LocalBatchGestureReplayTest {
    @Test fun readyRequiresSupportedVersionAndValidGeometry() {
        assertEquals(LiveInputSession.Display(1080, 1920, 0), LocalBatchGestureReplay.parseReady("READY 3 1080 1920 0"))
        for (value in listOf("READY 1 1080 1920 0", "READY 3 0 1920 0", "READY 3 1080 1920 4",
            "READY 3 1080 1920 0 extra", "READY 3 x 1920 0", "READY 3 20000 1920 0")) {
            assertNull(value, LocalBatchGestureReplay.parseReady(value))
        }
    }
}
