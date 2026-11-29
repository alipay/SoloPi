package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayTaskPolicyTest {
    private val target = ReplayTaskPolicy.Task(1, 0, 0, true, "com.example.app/.Detail")

    @Test fun focusTransitionAllowsTemporaryAbsenceButRejectsIdentityConflicts() {
        val other = target.copy(id = 2, topComponent = "com.example.other/.Main")
        assertTrue(ReplayTaskPolicy.safeDuringFocus(listOf(other), target, "com.example.app"))
        assertTrue(ReplayTaskPolicy.safeDuringFocus(listOf(target.copy(running = false)), target, "com.example.app"))
        assertFalse(ReplayTaskPolicy.safeDuringFocus(listOf(target.copy(id = 3)), target, "com.example.app"))
        assertFalse(ReplayTaskPolicy.safeDuringFocus(listOf(target.copy(topComponent = "com.example.app/.Different")), target, "com.example.app"))
        assertFalse(ReplayTaskPolicy.safeDuringFocus(listOf(target.copy(userId = 10)), target, "com.example.app"))
        assertFalse(ReplayTaskPolicy.safeDuringFocus(listOf(target.copy(displayId = 1)), target, "com.example.app"))
        assertFalse(ReplayTaskPolicy.safeDuringFocus(listOf(target, target), target, "com.example.app"))
    }

    @Test fun selectsOnlyOneRunningTaskForUserAndPrimaryDisplay() {
        val unrelated = target.copy(id = 2, topComponent = "com.example.other/.Main")
        assertEquals(target, ReplayTaskPolicy.select(listOf(unrelated, target), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(listOf(target.copy(userId = 10)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(listOf(target.copy(displayId = 2)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(listOf(target.copy(running = false)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(listOf(target, target.copy(id = 3)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(List(100) { unrelated }, "com.example.app", 0))
    }

    @Test fun legacyTasksRequireUnambiguousUserAndDisplayFromStacks() {
        val tasks = listOf(ReplayTaskPolicy.LegacyTask(1, true, target.topComponent))
        val stack = ReplayTaskPolicy.LegacyStack(0, listOf(1), listOf(0))
        val joined = ReplayTaskPolicy.correlateLegacy(tasks, listOf(stack))!!
        assertEquals(target, ReplayTaskPolicy.select(joined, "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(ReplayTaskPolicy.correlateLegacy(tasks, listOf(stack.copy(taskUserIds = listOf(10))))!!, "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(ReplayTaskPolicy.correlateLegacy(tasks, listOf(stack.copy(displayId = 2)))!!, "com.example.app", 0))
        assertNull(ReplayTaskPolicy.select(ReplayTaskPolicy.correlateLegacy(tasks, emptyList())!!, "com.example.app", 0))
        assertNull(ReplayTaskPolicy.correlateLegacy(tasks, listOf(stack.copy(taskUserIds = emptyList()))))
        assertNull(ReplayTaskPolicy.correlateLegacy(tasks, listOf(stack, stack)))
        assertNull(ReplayTaskPolicy.correlateLegacy(tasks + tasks, listOf(stack)))
    }

    @Test fun foregroundRequiresFirstRunningTaskOnCurrentUserAndPrimaryDisplay() {
        val other = target.copy(id = 2, topComponent = "com.example.other/.Main")
        assertEquals(target, ReplayTaskPolicy.foreground(listOf(target, other), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.foreground(listOf(other, target), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.foreground(listOf(target.copy(userId = 10)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.foreground(listOf(target.copy(displayId = 1)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.foreground(listOf(target.copy(running = false)), "com.example.app", 0))
        assertNull(ReplayTaskPolicy.foreground(List(100) { target }, "com.example.app", 0))
    }

    @Test fun launchConfirmationRequiresFiveConsecutiveMatchingObservations() {
        val observations = ReplayTaskPolicy.StableObservation<Int>()
        repeat(4) { assertFalse(observations.observe(1)) }
        assertFalse(observations.observe(null))
        repeat(4) { assertFalse(observations.observe(1)) }
        assertFalse(observations.observe(2))
        repeat(3) { assertFalse(observations.observe(2)) }
        assertTrue(observations.observe(2))
    }
}
