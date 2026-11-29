package com.alipay.pi.testing

import com.alipay.pi.service.accessibility.PhoneActionSupport.ScreenPoint
import org.junit.Assert.*
import org.junit.Test

class LocalGestureScheduleExecutorTest {
    private val samples = listOf(
        LocalGestureSchedule.Sample(0, ScreenPoint(1, 1)),
        LocalGestureSchedule.Sample(25, ScreenPoint(2, 1)),
        LocalGestureSchedule.Sample(50, ScreenPoint(2, 2))
    )

    @Test fun `sends ordered samples at absolute deadlines and closes`() {
        val events = mutableListOf<LocalGestureScheduleExecutor.Action>()
        val deadlines = mutableListOf<Long>()
        var closed = false
        var clock = 100L
        assertTrue(LocalGestureScheduleExecutor.run(samples, { clock }, { deadlines.add(it); clock = it; true }, { true },
            { action, _ -> events.add(action); true }, { closed = true }))
        assertEquals(listOf(125L, 150L), deadlines)
        assertEquals(listOf(LocalGestureScheduleExecutor.Action.DOWN, LocalGestureScheduleExecutor.Action.MOVE,
            LocalGestureScheduleExecutor.Action.MOVE, LocalGestureScheduleExecutor.Action.UP), events)
        assertTrue(closed)
    }

    @Test fun `cancellation and guard failure stop before the next input and close`() {
        for (cancelDuringWait in listOf(true, false)) {
            val events = mutableListOf<LocalGestureScheduleExecutor.Action>()
            var checks = 0
            var closed = false
            val result = LocalGestureScheduleExecutor.run(samples, { 100 }, { !cancelDuringWait },
                { ++checks == 1 }, { action, _ -> events.add(action); true }, { closed = true })
            assertFalse(result)
            assertEquals(listOf(LocalGestureScheduleExecutor.Action.DOWN), events)
            assertTrue(closed)
        }
    }

    @Test fun `injection failure closes and invalid schedule never starts`() {
        var closed = 0
        var clock = 100L
        val events = mutableListOf<LocalGestureScheduleExecutor.Action>()
        assertFalse(LocalGestureScheduleExecutor.run(samples, { clock }, { clock = it; true }, { true },
            { action, _ -> events.add(action); action != LocalGestureScheduleExecutor.Action.MOVE }, { closed++ }))
        assertEquals(1, closed)
        assertEquals(listOf(LocalGestureScheduleExecutor.Action.DOWN, LocalGestureScheduleExecutor.Action.MOVE), events)
        assertFalse(LocalGestureScheduleExecutor.run(samples.reversed(), { 100 }, { true }, { true },
            { _, _ -> fail("invalid schedule sent input"); true }, { closed++ }))
        assertEquals(1, closed)
    }

    @Test fun `stopping the scheduler cancels the active input session`() {
        val injected = mutableListOf<LiveInputSession.Action>()
        val display = LiveInputSession.Display(100, 100, 0)
        val session = LiveInputSession(display, 100) { action, _, _, _, _ -> injected.add(action); true }
        var sequence = 1
        val result = LocalGestureScheduleExecutor.run(samples, { 100 }, { false }, { true },
            { action, sample ->
                session.handle("${action.name} ${sequence++} ${sample.point.x} ${sample.point.y}", display, 100) == LiveInputSession.Result.OK
            }, { session.close(101) })
        assertFalse(result)
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), injected)
    }

    @Test fun `late waypoint stops before further input and cancels session`() {
        var clock = 100L
        val injected = mutableListOf<LiveInputSession.Action>()
        val display = LiveInputSession.Display(100, 100, 0)
        val session = LiveInputSession(display, 100) { action, _, _, _, _ -> injected.add(action); true }
        var sequence = 1
        val result = LocalGestureScheduleExecutor.run(samples, { clock }, { deadline -> clock = deadline + 26; true }, { true },
            { action, sample ->
                session.handle("${action.name} ${sequence++} ${sample.point.x} ${sample.point.y}", display, clock) == LiveInputSession.Result.OK
            }, { session.close(clock) })
        assertFalse(result)
        assertEquals(listOf(LiveInputSession.Action.DOWN, LiveInputSession.Action.CANCEL), injected)
    }

    @Test fun `late release does not report success`() {
        var clock = 100L
        var closed = false
        val result = LocalGestureScheduleExecutor.run(samples, { clock }, { deadline -> clock = deadline; true }, { true },
            { action, _ -> if (action == LocalGestureScheduleExecutor.Action.UP) clock += 26; true }, { closed = true })
        assertFalse(result)
        assertTrue(closed)
    }

    @Test fun `early wakeup does not inject a future sample`() {
        val events = mutableListOf<LocalGestureScheduleExecutor.Action>()
        var closed = false
        assertFalse(LocalGestureScheduleExecutor.run(samples, { 100 }, { true }, { true },
            { action, _ -> events.add(action); true }, { closed = true }))
        assertEquals(listOf(LocalGestureScheduleExecutor.Action.DOWN), events)
        assertTrue(closed)
    }
}
