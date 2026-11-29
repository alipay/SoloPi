package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMultiProtocolTest {
    @Test fun twoPointerMessageRoundTripsAtLimits() {
        val pointers = listOf(
            LiveMultiPointerTracker.Pointer(0, 30, 0xfffffffeL, 16_383, 16_383),
            LiveMultiPointerTracker.Pointer(1, 31, 123, 42, 99)
        )
        val line = LiveMultiProtocol.format(100_000, LiveMultiPointerTracker.Action.POINTER_DOWN, 1, pointers)
        assertTrue(line.length <= LiveMultiProtocol.MAX_LINE)
        assertEquals(LiveMultiProtocol.Command.Motion(100_000, LiveMultiPointerTracker.Action.POINTER_DOWN, 1, pointers), LiveMultiProtocol.parse(line))
    }

    @Test fun versionsAndMalformedMessagesFailClosed() {
        val v1 = "READY 1 1080 1920 0"
        val v2 = "READY 2 2 1080 1920 0"
        assertNull(LiveMultiProtocol.parseReady(v1))
        assertNull(LiveInputPeer.parseReady(v2))
        assertEquals(LiveInputSession.Display(1080, 1920, 0), LiveMultiProtocol.parseReady(v2))
        assertNull(LiveMultiProtocol.parse("M 1 PD 1 2 0 0 1 20 30"))
        assertNull(LiveMultiProtocol.parse("M 1 D 0 1 0 0 4294967295 20 30"))
        assertNull(LiveMultiProtocol.parse("M 1 D 0 1 0 0 1 -1 30"))
        assertNull(LiveMultiProtocol.parse("M 1 D 0 1 0 0 1 20 30\n"))
        assertNull(LiveMultiProtocol.parse("CHECK 1 " + "a".repeat(65)))
        val single = LiveInputSession(LiveInputSession.Display(100, 200, 0), 0) { _, _, _, _, _ -> true }
        assertEquals(LiveInputSession.Result.FAILED, single.handle("M 1 D 0 1 0 0 1 20 30", singleDisplay(), 1))
    }

    private fun singleDisplay() = LiveInputSession.Display(100, 200, 0)
}
