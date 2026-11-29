package com.alipay.pi.testing

import org.junit.Assert.*
import org.junit.Test

class LocalMultiTapScheduleTest {
    @Test fun validatesEntirePlanBeforeExecution() {
        assertNotNull(LocalMultiTapSchedule.parse("TAPS 3 100 10 20", 100, 100))
        listOf("TAPS 0 100 10 20", "TAPS 100 100 10 20", "TAPS 3 19 10 20",
            "TAPS 3 100 100 20", "TAPS 99 2000 10 20", "TAPS 3 100 -1 20")
            .forEach { assertNull(it, LocalMultiTapSchedule.parse(it, 100, 100)) }
    }

    @Test fun schedulesIndividualTapsAndRechecksActivity() {
        val plan = requireNotNull(LocalMultiTapSchedule.parse("TAPS 3 100 10 20", 100, 100))
        var clock = 1000L
        var checks = 0
        var closed = 0
        val events = mutableListOf<Pair<Boolean, Long>>()
        assertTrue(LocalMultiTapSchedule.run(plan, { clock }, { clock = it; true }, { true },
            { checks++; true }, { down -> events += down to clock; clock }, { closed++ }))
        assertEquals(listOf(true to 1000L, false to 1040L, true to 1100L, false to 1140L, true to 1200L, false to 1240L), events)
        assertEquals(3, checks)
        assertEquals(1, closed)
    }

    @Test fun failedWaitOrLateDispatchReleasesWithoutFurtherEvents() {
        val plan = requireNotNull(LocalMultiTapSchedule.parse("TAPS 3 100 10 20", 100, 100))
        var clock = 1000L
        val events = mutableListOf<Boolean>()
        var closed = 0
        assertFalse(LocalMultiTapSchedule.run(plan, { clock }, { deadline -> clock = deadline + 26; true }, { true },
            { true }, { events += it; clock }, { closed++ }))
        assertEquals(listOf(true), events)
        assertEquals(1, closed)
    }

    @Test fun cancellationAfterDownReleasesAndStops() {
        val plan = requireNotNull(LocalMultiTapSchedule.parse("TAPS 3 100 10 20", 100, 100))
        var clock = 1000L
        var closed = 0
        val events = mutableListOf<Boolean>()
        assertFalse(LocalMultiTapSchedule.run(plan, { clock }, { deadline ->
            clock = deadline; false
        }, { true }, { true }, { events += it; clock }, { closed++ }))
        assertEquals(listOf(true), events)
        assertEquals(1, closed)
    }

    @Test fun slowInitialCheckDoesNotConsumeFirstTapTimingBudget() {
        val plan = requireNotNull(LocalMultiTapSchedule.parse("TAPS 2 100 10 20", 100, 100))
        var clock = 1000L
        val events = mutableListOf<Pair<Boolean, Long>>()
        var checks = 0
        assertTrue(LocalMultiTapSchedule.run(plan, { clock }, { clock = it; true }, { true },
            { checks++; if (checks == 1) clock += 80; true }, { down -> events += down to clock; clock }, {}))
        assertEquals(listOf(true to 1080L, false to 1120L, true to 1180L, false to 1220L), events)
    }

    @Test fun lateReleaseConfirmationFailsAndCloses() {
        val plan = requireNotNull(LocalMultiTapSchedule.parse("TAPS 1 100 10 20", 100, 100))
        var clock = 1000L
        var closed = 0
        assertFalse(LocalMultiTapSchedule.run(plan, { clock }, { clock = it; true }, { true }, { true },
            { down -> val sent = clock; if (!down) clock += 26; sent }, { closed++ }))
        assertEquals(1, closed)
    }

    @Test fun slowLaterCheckDoesNotSendAnAlreadyLateTap() {
        val plan = requireNotNull(LocalMultiTapSchedule.parse("TAPS 3 100 10 20", 100, 100))
        var clock = 1000L
        var checks = 0
        var closed = 0
        val events = mutableListOf<Boolean>()
        assertFalse(LocalMultiTapSchedule.run(plan, { clock }, { clock = it; true }, { true },
            { checks++; if (checks == 2) clock += 26; true }, { down -> events += down; clock }, { closed++ }))
        assertEquals(listOf(true, false), events)
        assertEquals(1, closed)
    }
}
