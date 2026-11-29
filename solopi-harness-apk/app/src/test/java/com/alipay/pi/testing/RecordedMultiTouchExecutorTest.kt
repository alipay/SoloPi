package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedMultiTouchExecutorTest {
    private val a = RecordedMultiTouchCollector.Pointer(0, 10, 20)
    private val b = RecordedMultiTouchCollector.Pointer(1, 70, 80)
    private fun plan() = listOf(
        RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.DOWN, 0, 0, listOf(a)),
        RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, 10, listOf(a, b)),
        RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_UP, 0, 30, listOf(a, b)),
        RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.UP, 0, 50, listOf(b))
    )

    @Test fun dispatchesAtRecordedTimesAndReleases() {
        var time = 100L
        var releases = 0
        val sent = mutableListOf<Pair<String, Long>>()
        assertTrue(RecordedMultiTouchExecutor.run(plan(), 100, 100, { time }, { time = it; true }, { true },
            { sent += it.action.name to time; true }, { releases++; true }))
        assertEquals(listOf("DOWN" to 100L, "POINTER_DOWN" to 110L, "POINTER_UP" to 130L, "UP" to 150L), sent)
        assertEquals(1, releases)
    }

    @Test fun failureAndLateEventsReleaseAndNeverContinue() {
        var time = 100L
        var releases = 0
        var count = 0
        assertFalse(RecordedMultiTouchExecutor.run(plan(), 100, 100, { time }, { time = it; true }, { true },
            { count++; count != 2 }, { releases++; true }))
        assertEquals(2, count)
        assertEquals(1, releases)
        count = 0
        assertFalse(RecordedMultiTouchExecutor.run(plan(), 100, 100, { time }, { time = it + 100; true }, { true },
            { count++; true }, { releases++; true }))
        assertEquals(0, count)
        assertEquals(2, releases)
    }

    @Test fun rejectsInvalidPlanBeforeInputAndRequiresConfirmedRelease() {
        var sent = 0
        var released = 0
        assertFalse(RecordedMultiTouchExecutor.run(plan().dropLast(1), 100, 100, { 0 }, { true }, { true },
            { sent++; true }, { released++; true }))
        assertEquals(0, sent)
        assertEquals(0, released)
        var time = 0L
        assertFalse(RecordedMultiTouchExecutor.run(plan(), 100, 100, { time }, { time = it; true }, { true },
            { true }, { false }))
    }
}
