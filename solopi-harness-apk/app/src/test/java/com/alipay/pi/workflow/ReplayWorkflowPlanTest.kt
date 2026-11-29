package com.alipay.pi.workflow

import com.alipay.pi.data.db.TestCaseEntity
import com.alipay.pi.testing.ReplayCaseFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayWorkflowPlanTest {
    private val first = TestCaseEntity(id = "first", name = "Same", intent = "", targetPackage = "com.example.first", createdAt = 1)
    private val second = TestCaseEntity(id = "second", name = "Same", intent = "", targetPackage = "com.example.second", createdAt = 2)
    private val cases = listOf(first, second)

    @Test
    fun duplicateNamesRequireIdOrUnambiguousTarget() {
        assertThrows(IllegalArgumentException::class.java) {
            ReplayWorkflowPlanner.create(mapOf("caseName" to "Same"), cases)
        }
        val byId = ReplayWorkflowPlanner.create(mapOf("caseName" to "Same", "caseId" to "first"), cases)
        assertEquals("first", byId.selected.id)
        val byTarget = ReplayWorkflowPlanner.create(mapOf("caseName" to "Same", "targetApp" to "com.example.second"), cases)
        assertEquals("second", byTarget.selected.id)
        assertNull(byTarget.options.targetPackageOverride)
        assertThrows(IllegalArgumentException::class.java) {
            ReplayWorkflowPlanner.create(mapOf("caseName" to "Other", "caseId" to "first"), cases)
        }
    }

    @Test
    fun selectedSnapshotAndSuppliedOptionsReachEngine() {
        val fingerprint = ReplayCaseFingerprint.of(first)
        val plan = ReplayWorkflowPlanner.create(mapOf(
            "caseName" to "Same", "caseId" to "first", "caseFingerprint" to fingerprint,
            "targetApp" to "com.example.new", "restartApp" to "FALSE", "headless" to "true", "requestId" to "run.42"
        ), cases)
        assertEquals("run.42", plan.requestId)
        assertTrue(plan.headless)
        assertEquals(false, plan.options.restartApp)
        assertEquals("com.example.new", plan.options.targetPackageOverride)
        assertEquals(mapOf("first" to fingerprint), plan.options.caseFingerprints)
        assertFalse(plan.selected.targetPackage == plan.options.targetPackageOverride)
    }

    @Test
    fun invalidOrStaleParametersAreRejected() {
        val base = mapOf("caseName" to "Same", "caseId" to "first")
        assertThrows(IllegalStateException::class.java) {
            ReplayWorkflowPlanner.create(base + ("caseFingerprint" to ReplayCaseFingerprint.of(second)), cases)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplayWorkflowPlanner.create(base + ("caseFingerprint" to "invalid"), cases)
        }
        assertThrows(IllegalStateException::class.java) {
            ReplayWorkflowPlanner.create(base + ("restartApp" to "yes"), cases)
        }
        assertThrows(IllegalStateException::class.java) {
            ReplayWorkflowPlanner.create(base + ("headless" to ""), cases)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplayWorkflowPlanner.create(base + ("requestId" to "bad id"), cases)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplayWorkflowPlanner.create(base + ("targetApp" to "invalid"), cases)
        }
    }
}
