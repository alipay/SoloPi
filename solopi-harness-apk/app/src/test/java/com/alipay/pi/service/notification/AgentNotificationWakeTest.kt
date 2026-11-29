package com.alipay.pi.service.notification

import org.junit.Assert.*
import org.junit.Test

class AgentNotificationWakeTest {
    @Test fun countsOnlyAllowedPackagesDuringConnectionAndRotatesEpoch() {
        val counter = AgentNotificationWakeCounter(false)
        val initial = counter.snapshot()
        counter.posted("com.tencent.mm")
        assertFalse(counter.snapshot().get("available").asBoolean)
        counter.connected()
        val first = counter.snapshot()
        assertNotEquals(initial.get("epoch"), first.get("epoch"))
        counter.posted(null); counter.posted("other.app"); counter.posted("com.solopi.fastpath.demo")
        counter.posted("com.tencent.mm"); counter.posted("com.tencent.mm")
        assertEquals(2L, counter.snapshot().get("sequence").asLong)
        assertEquals(setOf("available", "epoch", "sequence"), counter.snapshot().keySet())
        counter.disconnected(); val disconnected = counter.snapshot()
        assertFalse(disconnected.get("available").asBoolean); assertEquals(0L, disconnected.get("sequence").asLong)
        assertNotEquals(first.get("epoch"), disconnected.get("epoch"))
        counter.connected(); assertNotEquals(disconnected.get("epoch"), counter.snapshot().get("epoch"))
    }

    @Test fun debugCounterAcceptsOnlyExactOriginalFixturePackages() {
        val counter = AgentNotificationWakeCounter(true); counter.connected()
        counter.posted("com.solopi.fastpath.demo"); counter.posted("com.solopi.fastpath.replyfixture")
        counter.posted("com.solopi.fastpath.demo.other")
        assertEquals(2L, counter.snapshot().get("sequence").asLong)
    }
}
