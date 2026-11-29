package com.alipay.pi.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AdbEndpointTest {
    @Test
    fun parsesHostPortAndDefaults() {
        assertEquals(AdbEndpoint("localhost", 5555), AdbEndpoint.parse("localhost:5555"))
        assertEquals(AdbEndpoint("10.0.2.2", 5555), AdbEndpoint.parse("10.0.2.2"))
        assertEquals(AdbEndpoint("::1", 5037), AdbEndpoint.parse("[::1]:5037"))
    }

    @Test
    fun rejectsInvalidEndpoint() {
        assertThrows(IllegalArgumentException::class.java) { AdbEndpoint.parse("host:0") }
        assertThrows(IllegalArgumentException::class.java) { AdbEndpoint.parse("host name:5555") }
        assertThrows(IllegalArgumentException::class.java) { AdbEndpoint.parse("host/path") }
    }
}
