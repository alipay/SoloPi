package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingManualActionGateTest {
    @Test fun suppressesOverlappingAndDelayedEventsOnlyForTheSameSession() {
        val gate = RecordingManualActionGate()
        gate.reset("first")
        assertFalse(gate.isActive("first"))
        assertTrue(gate.begin("first", 100))
        assertTrue(gate.isActive("first"))
        assertFalse(gate.isActive("second"))
        assertFalse(gate.begin("first", 110))
        assertFalse(gate.overlaps("first", 80, 99))
        assertTrue(gate.overlaps("first", 90, 105))
        assertTrue(gate.end("first", 200))
        assertFalse(gate.isActive("first"))
        assertTrue(gate.overlaps("first", 150, 150))
        assertTrue(gate.overlaps("first", 190, 210))
        assertFalse(gate.overlaps("first", 201, 250))
        gate.reset("second")
        assertFalse(gate.begin("first", 300))
        assertTrue(gate.overlaps("first", 201, 250))
        assertFalse(gate.overlaps("second", 150, 150))
    }

    @Test fun rejectsInvalidTimesAndFailsClosedAtCapacity() {
        val gate = RecordingManualActionGate()
        gate.reset("session")
        assertFalse(gate.begin("session", -1))
        repeat(128) { index ->
            assertTrue(gate.begin("session", index * 2L))
            assertTrue(gate.end("session", index * 2L + 1))
        }
        assertTrue(gate.begin("session", 300))
        assertFalse(gate.end("session", 299))
        assertFalse(gate.end("session", 301))
        assertTrue(gate.overlaps("session", 302, 303))
        assertFalse(gate.begin("session", 400))
    }
}
