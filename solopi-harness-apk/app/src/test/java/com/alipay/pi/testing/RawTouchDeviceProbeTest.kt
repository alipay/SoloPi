package com.alipay.pi.testing

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class RawTouchDeviceProbeTest {
    @Test fun boundsProbeOutputAndRejectsIncompleteData() {
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceProbe.parse(Buffer().writeUtf8("x".repeat(256 * 1024 + 1))))
        assertEquals(RawTouchDeviceDiscovery.Result.Unavailable, RawTouchDeviceProbe.parse(Buffer().writeUtf8("permission denied")))
    }
}
