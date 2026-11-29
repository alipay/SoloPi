package com.alipay.pi.service.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class BackgroundTaskPolicyTest {
    private val task = DisplayTask(12, -1, 0, 0, false, setOf("com.example"))

    @Test fun backgroundLauncherCanMoveWithoutLosingIdentity() {
        assertEquals(BackgroundTaskPolicy.Decision.Move(task), BackgroundTaskPolicy.decide(listOf(task), "com.example", 0, 7, true))
    }

    @Test fun visibleOtherDisplayMultipleAndDeepLinksAreBlocked() {
        val blocked = BackgroundTaskPolicy.Decision.Blocked
        assertEquals(blocked, BackgroundTaskPolicy.decide(listOf(task.copy(visible = true)), "com.example", 0, 7, true))
        assertEquals(blocked, BackgroundTaskPolicy.decide(listOf(task.copy(displayId = 8)), "com.example", 0, 7, true))
        assertEquals(blocked, BackgroundTaskPolicy.decide(listOf(task, task.copy(id = 13)), "com.example", 0, 7, true))
        assertEquals(blocked, BackgroundTaskPolicy.decide(listOf(task.copy(parentId = 2)), "com.example", 0, 7, true))
        assertEquals(blocked, BackgroundTaskPolicy.decide(listOf(task), "com.example", 0, 7, false))
    }

    @Test fun otherUserDoesNotMatchAndRestorationRequiresSameTask() {
        assertEquals(BackgroundTaskPolicy.Decision.NewTask, BackgroundTaskPolicy.decide(listOf(task), "com.example", 10, 7, true))
        assertTrue(BackgroundTaskPolicy.canRestore(task, task.copy(displayId = 7), 7))
        assertFalse(BackgroundTaskPolicy.canRestore(task, task.copy(id = 13, displayId = 7), 7))
        assertFalse(BackgroundTaskPolicy.canRestore(task, task.copy(userId = 10, displayId = 7), 7))
        assertFalse(BackgroundTaskPolicy.canRestore(task, task.copy(packages = setOf("other"), displayId = 7), 7))
        assertFalse(BackgroundTaskPolicy.canRestore(task, task.copy(displayId = 0), 7))
    }

    @Test fun onlyUniqueNewVisibleRootTaskCanBeRestoredBehindMainDisplay() {
        val created = task.copy(id = 20, displayId = 7, visible = true)
        fun candidate(before: List<DisplayTask>, after: List<DisplayTask>) =
            BackgroundTaskPolicy.newTaskForCleanup(before, after, "com.example", 0, 7)
        assertEquals(created, candidate(listOf(task), listOf(task, created)))
        assertNull(candidate(listOf(created), listOf(created)))
        assertNull(candidate(emptyList(), listOf(created, created.copy(id = 21))))
        assertNull(candidate(emptyList(), listOf(created.copy(parentId = 3))))
        assertNull(candidate(emptyList(), listOf(created.copy(userId = 1))))
        assertNull(candidate(emptyList(), listOf(created.copy(packages = setOf("other")))))
        assertNull(candidate(emptyList(), listOf(created.copy(visible = false))))
    }

    @Test fun taskIdentityMustRemainAvailableAndMatch() {
        val token = Any()
        assertTrue(BackgroundTaskPolicy.sameTaskToken(token, token))
        assertFalse(BackgroundTaskPolicy.sameTaskToken(token, Any()))
        assertFalse(BackgroundTaskPolicy.sameTaskToken(token, null))
        assertFalse(BackgroundTaskPolicy.sameTaskToken(null, null))
    }
}
