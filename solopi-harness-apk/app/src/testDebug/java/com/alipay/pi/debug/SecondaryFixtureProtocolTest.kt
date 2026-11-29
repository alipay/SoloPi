package com.alipay.pi.debug

import org.junit.Assert.*
import org.junit.Test

class SecondaryFixtureProtocolTest {
    @Test fun acceptsOnlyFixedCommandsAndBoundedIds() {
        assertTrue(FixtureProtocol.validId("test_1-2"))
        assertFalse(FixtureProtocol.validId(""))
        assertFalse(FixtureProtocol.validId("a".repeat(65)))
        assertFalse(FixtureProtocol.validId("test;command"))
        assertTrue(FixtureProtocol.validCommand("start"))
        assertTrue(FixtureProtocol.validCommand("status"))
        assertTrue(FixtureProtocol.validCommand("cancel"))
        assertFalse(FixtureProtocol.validCommand("tool_call"))
    }

    @Test fun closesOnlyTheIdentifiedFixtureTask() {
        assertTrue(FixtureProtocol.mayCloseTask(10, 10))
        assertFalse(FixtureProtocol.mayCloseTask(10, 11))
        assertFalse(FixtureProtocol.mayCloseTask(-1, -1))
        assertFalse(FixtureProtocol.mayCloseTask(10, -2))
    }

    @Test fun serializesRequestsAndPreservesResults() {
        assertTrue(FixtureCoordinator.reserve("unit_first"))
        assertFalse(FixtureCoordinator.reserve("unit_second"))
        FixtureCoordinator.finish("unit_first", "failed", "cleanup", "cleanup_uncertain")
        val result = FixtureCoordinator.status("unit_first")
        assertEquals("failed", result.get("status").asString)
        assertEquals("cleanup_uncertain", result.get("error").asString)
        assertFalse(FixtureCoordinator.reserve("unit_first"))
        assertTrue(FixtureCoordinator.reserve("unit_second"))
        FixtureCoordinator.finish("unit_second", "completed", "done")
    }

    @Test fun cancellationBeforeRunnerStartsReleasesReservation() {
        assertTrue(FixtureCoordinator.reserve("unit_cancel_before_start"))
        FixtureCoordinator.jobFinished("unit_cancel_before_start", kotlinx.coroutines.CancellationException())
        assertEquals("cancelled", FixtureCoordinator.status("unit_cancel_before_start").get("status").asString)
        assertTrue(FixtureCoordinator.reserve("unit_after_cancel"))
        FixtureCoordinator.finish("unit_after_cancel", "completed", "done")
    }
}
