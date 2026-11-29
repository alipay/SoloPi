package com.alipay.pi.testing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedMultiTouchScheduleTest {
    private val p0 = RecordedMultiTouchCollector.Pointer(0, 10, 20)
    private val p1 = RecordedMultiTouchCollector.Pointer(1, 80, 90)
    private val down = LiveMultiPointerTracker.Action.DOWN
    private val pointerDown = LiveMultiPointerTracker.Action.POINTER_DOWN
    private val move = LiveMultiPointerTracker.Action.MOVE
    private val pointerUp = LiveMultiPointerTracker.Action.POINTER_UP
    private val up = LiveMultiPointerTracker.Action.UP

    private fun sample(action: LiveMultiPointerTracker.Action, index: Int, time: Long, vararg pointers: RecordedMultiTouchCollector.Pointer) =
        RecordedMultiTouchCollector.Sample(action, index, time, pointers.toList())

    private fun gesture() = listOf(
        sample(down, 0, 0, p0), sample(pointerDown, 1, 10, p0, p1),
        sample(move, 0, 20, p0.copy(x = 20), p1), sample(pointerUp, 0, 30, p0, p1),
        sample(move, 0, 40, p1.copy(y = 80)), sample(up, 0, 50, p1)
    )

    @Test fun acceptsIndependentPointerLifetimes() {
        assertTrue(RecordedMultiTouchSchedule.valid(gesture(), 100, 100))
    }

    @Test fun rejectsMalformedTransitionsAndCoordinates() {
        val events = gesture()
        val variants = listOf(
            events.dropLast(1),
            events + events.last(),
            events.toMutableList().apply { this[1] = this[1].copy(actionIndex = 0) },
            events.toMutableList().apply { this[2] = this[2].copy(offsetMs = 9) },
            events.toMutableList().apply { this[2] = this[2].copy(pointers = listOf(p0)) },
            events.toMutableList().apply { this[1] = this[1].copy(pointers = listOf(p0, p1.copy(x = 100))) },
            events.toMutableList().apply { this[1] = this[1].copy(pointers = listOf(p1, p0)) },
            events.toMutableList().apply { this[3] = this[3].copy(action = LiveMultiPointerTracker.Action.CANCEL) },
            events.toMutableList().apply { this[5] = this[5].copy(offsetMs = 30_001) }
        )
        variants.forEach { assertFalse(RecordedMultiTouchSchedule.valid(it, 100, 100)) }
    }
}
