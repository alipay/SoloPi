package com.alipay.pi.testing

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DetachedGestureTransportTest {
    @Test fun bootstrapRejectsUntrustedArguments() {
        val apk = "/data/app/~~x/com.alipay.pi-y/base.apk"
        val target = "com.example.app"
        val session = "a".repeat(32)
        assertTrue(DetachedGestureTransport.command(apk, target, session).contains("GestureSocketRelayMain"))
        assertThrows(IllegalArgumentException::class.java) { DetachedGestureTransport.command("$apk;id", target, session) }
        assertThrows(IllegalArgumentException::class.java) { DetachedGestureTransport.command(apk, "$target;id", session) }
        assertThrows(IllegalArgumentException::class.java) { DetachedGestureTransport.command(apk, target, "../bad") }
    }
}
