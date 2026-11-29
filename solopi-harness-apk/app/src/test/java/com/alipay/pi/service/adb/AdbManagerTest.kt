package com.alipay.pi.service.adb

import java.io.EOFException
import java.net.SocketException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbManagerTest {
    @Test
    fun eofAndSocketAbortInvalidateTheTransport() {
        assertTrue(isAdbTransportFailure(EOFException()))
        assertTrue(isAdbTransportFailure(SocketException("Software caused connection abort")))
    }

    @Test
    fun textualConnectionFailuresInvalidateTheTransport() {
        assertTrue(isAdbTransportFailure(IllegalStateException("connection closed")))
        assertTrue(isAdbTransportFailure(IllegalStateException("broken pipe")))
    }

    @Test
    fun unrelatedBusinessFailuresDoNotInvalidateTheTransport() {
        assertFalse(isAdbTransportFailure(IllegalArgumentException("invalid package name")))
    }
}
