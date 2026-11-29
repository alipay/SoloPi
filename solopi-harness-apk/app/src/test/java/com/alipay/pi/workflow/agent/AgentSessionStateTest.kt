package com.alipay.pi.workflow.agent

import com.alipay.pi.testing.TestOperationGate
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class AgentSessionStateTest {
    private class Clock : AgentClock {
        var now = 10_000L
        override fun elapsedMs() = now
        override fun wallMs() = now + 1_000_000
        fun advance(ms: Long) { now += ms }
    }
    private class Lease(private val gate: TestOperationGate) : AgentLease {
        override fun acquire(owner: String) = gate.tryStartAgent(owner)
        override fun held(owner: String) = gate.isAgentOwner(owner)
        override fun release(owner: String) = gate.finishAgent(owner)
    }
    private val token = "owner-token-1234567890"
    private val config = AgentSessionConfig(10, 10_000, 2_000, 3, 3)
    private fun page(signature: String = "test-signature") = JsonObject().apply {
        addProperty("signature", signature); add("page", JsonObject().apply { addProperty("complete", true) })
    }

    @Test fun ownerAndSessionIdentityAreRequiredAcrossAllQueriesAndMutations() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        assertEquals("invalid_owner_token", state.start("short", config).error)
        val ticket = state.start(token, config).value!!
        assertFalse(gate.tryStartExecution())
        assertFalse(gate.tryStartRecording())
        assertFalse(gate.tryStartLiveControl())
        assertFalse(gate.tryStartHistoryDeletion())
        assertEquals("owner_mismatch", state.status(ticket.sessionId, "wrong-owner-token-123").error)
        assertEquals("session_not_found", state.status("other", token).error)
        assertEquals("session_not_found", state.status(null, "wrong-owner-token-123", byOwner = true).error)
        assertEquals("owner_mismatch", state.timeline(ticket.sessionId, "wrong-owner-token-123").error)
        assertEquals("owner_mismatch", state.mutate(ticket.sessionId, "wrong-owner-token-123", "cancel").error)
        val observed = state.finishObservation(ticket, page(), null, true).value!!
        assertTrue(observed.get("observationId").asString.startsWith("observation-"))
        assertFalse(state.status(ticket.sessionId, token).value!!.toString().contains(token))
        assertFalse(state.timeline(ticket.sessionId, token).value!!.toString().contains(token))
        assertEquals("paused", state.mutate(ticket.sessionId, token, "pause").value!!.get("state").asString)
        assertEquals("already_paused", state.mutate(ticket.sessionId, token, "pause").error)
        assertEquals("active", state.mutate(ticket.sessionId, token, "resume").value!!.get("state").asString)
        assertEquals("ended", state.mutate(ticket.sessionId, token, "end").value!!.get("state").asString)
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }

    @Test fun terminalSessionKeepsLeaseUntilOutstandingObservationReturns() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val first = state.start(token, config).value!!
        val cancelled = state.mutate(first.sessionId, token, "cancel").value!!
        assertEquals("cancelled", cancelled.get("state").asString)
        assertTrue(cancelled.get("cleanupPending").asBoolean)
        assertEquals("session_conflict", state.start(token, config).error)
        assertEquals("cleanup_unconfirmed", state.retryCleanup(first.sessionId, token).error)
        assertFalse(gate.tryStartExecution())
        assertEquals("terminal_session", state.finishObservation(first, page(), null, true).error)
        assertFalse(state.status(first.sessionId, token).value!!.get("leaseHeld").asBoolean)
        val second = state.start(token, config).value!!
        assertEquals("stale_work", state.finishObservation(first, page(), null, true).error)
        assertEquals("observation_not_found", state.currentObservation(second.sessionId, token).error)
        state.finishObservation(second, page(), null, true)
        state.mutate(second.sessionId, token, "end")
    }

    @Test fun virtualTaskRestorationIsReportedSeparatelyFromDisplayRelease() {
        val state = AgentSessionState(Lease(TestOperationGate()), Clock())
        val ticket = state.start(token, config.copy(screenMode = "virtual", targetPackage = "org.example" )).value!!
        val resource = object : AgentSessionResource {
            override suspend fun release() = true
            override fun taskRestorationStatus() = "unconfirmed"
        }
        assertTrue(state.attachResource(ticket, resource))
        state.finishObservation(ticket, page(), null, true)
        state.mutate(ticket.sessionId, token, "end")
        assertTrue(state.finishResourceCleanup(state.claimAutomaticResourceCleanup()!!, true))
        val status = state.status(ticket.sessionId, token).value!!
        assertFalse(status.get("cleanupPending").asBoolean)
        assertEquals("unconfirmed", status.get("taskRestorationStatus").asString)
    }

    @Test fun sessionResourceRetainsLeaseThroughCancellationAndFailedCleanup() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val ticket = state.start(token, config).value!!
        val resource = AgentSessionResource { true }
        assertTrue(state.attachResource(ticket, resource))
        assertFalse(state.attachResource(ticket, AgentSessionResource { true }))
        state.mutate(ticket.sessionId, token, "cancel")
        assertNull(state.claimAutomaticResourceCleanup())
        assertFalse(gate.tryStartExecution())
        assertEquals("terminal_session", state.finishObservation(ticket, page(), null, true).error)
        val cleanup = state.claimAutomaticResourceCleanup()!!
        assertSame(resource, cleanup.resource)
        assertEquals("owner_mismatch", state.claimResourceCleanup(ticket.sessionId, "wrong-owner-token-123").error)
        assertEquals("cleanup_unconfirmed", state.claimResourceCleanup(ticket.sessionId, token).error)
        assertTrue(state.finishResourceCleanup(cleanup, false))
        assertFalse(gate.tryStartExecution())
        assertNull(state.claimAutomaticResourceCleanup())
        val retry = state.claimResourceCleanup(ticket.sessionId, token).value!!
        assertFalse(state.finishResourceCleanup(cleanup, true))
        assertFalse(gate.tryStartExecution())
        assertTrue(state.finishResourceCleanup(retry, true))
        assertFalse(state.finishResourceCleanup(retry, true))
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
        assertEquals("cancelled", state.retryCleanup(ticket.sessionId, token).value!!.get("state").asString)
    }

    @Test fun timeoutAndInitialFailureKeepResourceUntilConfirmed() {
        val gate = TestOperationGate(); val clock = Clock(); val state = AgentSessionState(Lease(gate), clock)
        val ticket = state.start(token, config).value!!
        assertTrue(state.attachResource(ticket, AgentSessionResource { true }))
        assertEquals("initial_observation_failed", state.finishObservation(ticket, null, "initial_observation_failed", true).error)
        assertEquals("failed", state.status(ticket.sessionId, token).value!!.get("state").asString)
        assertFalse(gate.tryStartRecording())
        assertTrue(state.finishResourceCleanup(state.claimAutomaticResourceCleanup()!!, true))
        assertTrue(gate.tryStartRecording()); gate.finishRecording()
        val next = state.start(token, config).value!!
        assertFalse(state.attachResource(ticket, AgentSessionResource { true }))
        assertTrue(state.attachResource(next, AgentSessionResource { true }))
        state.finishObservation(next, page(), null, true)
        clock.advance(2_001)
        state.expireIfDue()
        assertEquals("expired", state.status(next.sessionId, token).value!!.get("state").asString)
        assertFalse(gate.tryStartRecording())
        assertTrue(state.finishResourceCleanup(state.claimAutomaticResourceCleanup()!!, true))
        assertTrue(gate.tryStartRecording()); gate.finishRecording()
    }

    @Test fun cancellationWaitsForVirtualLaunchSubmissionAndPreventsLaterSubmission() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val ticket = state.start(token, config).value!!
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val submitted = executor.submit<Boolean> {
                state.submitWhileWorkActive(ticket) { entered.countDown(); proceed.await(3, TimeUnit.SECONDS) }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val cancelled = executor.submit<AgentStateResult<JsonObject>> { state.mutate(ticket.sessionId, token, "cancel") }
            assertFalse(cancelled.isDone)
            proceed.countDown()
            assertTrue(submitted.get(2, TimeUnit.SECONDS))
            assertEquals("cancelled", cancelled.get(2, TimeUnit.SECONDS).value!!.get("state").asString)
            var resubmitted = false
            assertFalse(state.submitWhileWorkActive(ticket) { resubmitted = true; true })
            assertFalse(resubmitted)
            assertFalse(gate.tryStartExecution())
            assertEquals("terminal_session", state.finishObservation(ticket, null, "cancelled", true).error)
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { proceed.countDown(); executor.shutdownNow() }
    }

    @Test fun idleAndDurationLimitsUseMonotonicTimeAndReleaseAfterWork() {
        val clock = Clock(); val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), clock)
        val first = state.start(token, config).value!!
        state.finishObservation(first, page(), null, true)
        clock.advance(1_500)
        assertEquals("active", state.status(first.sessionId, token).value!!.get("state").asString)
        clock.advance(1_500)
        assertEquals("active", state.status(first.sessionId, token, byOwner = true, touch = false).value!!.get("state").asString)
        clock.advance(501)
        state.expireIfDue()
        val expired = state.status(first.sessionId, token).value!!
        assertEquals("expired", expired.get("state").asString)
        assertEquals("idle_timeout", expired.get("terminalReason").asString)
        assertTrue(gate.tryStartLiveControl()); gate.finishLiveControl()
        val second = state.start(token, config.copy(maxDurationMs = 1_000)).value!!
        clock.advance(1_000)
        state.expireIfDue()
        assertEquals("session_expired", state.finishObservation(second, page(), null, true).error)
        assertEquals("max_duration_exceeded", state.status(second.sessionId, token).value!!.get("terminalReason").asString)
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }

    @Test fun failedInitialCaptureReleasesLeaseButLaterFailureDoesNotEndSession() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val first = state.start(token, config).value!!
        assertEquals("page_root_unavailable", state.finishObservation(first, null, "page_root_unavailable", true).error)
        assertEquals("failed", state.status(first.sessionId, token).value!!.get("state").asString)
        val second = state.start(token, config).value!!
        state.finishObservation(second, page(), null, true)
        val ticket = state.beginObservation(second.sessionId, token).value!!
        assertEquals("session_busy", state.beginObservation(second.sessionId, token).error)
        assertEquals("observation_failed", state.finishObservation(ticket, null, "observation_failed", false).error)
        assertEquals("active", state.status(second.sessionId, token).value!!.get("state").asString)
        state.mutate(second.sessionId, token, "end")
    }

    @Test fun delayedObservationCannotCompleteAnotherObservationInSameSession() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val first = state.start(token, config).value!!
        state.finishObservation(first, page(), null, true)
        val next = state.beginObservation(first.sessionId, token).value!!
        assertEquals("stale_work", state.finishObservation(first, page(), null, true).error)
        assertTrue(state.status(first.sessionId, token).value!!.get("observationPending").asBoolean)
        assertEquals("session_busy", state.beginObservation(first.sessionId, token).error)
        assertNotNull(state.finishObservation(next, page(), null, false).value)
        state.mutate(first.sessionId, token, "end")
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }

    @Test fun staleAndDuplicateStepsNeverDispatchAndCancellationRetainsLease() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val first = state.start(token, config).value!!
        val observed = state.finishObservation(first, page(), null, true).value!!
        val observationId = observed.get("observationId").asString
        val reservation = state.reserveAction(first.sessionId, token, "step-1", observationId, "back", "hash").value!!
        assertNull(state.reserveAction(first.sessionId, token, "step-1", observationId, "back", "hash").value!!.ticket)
        assertEquals("step_id_conflict", state.reserveAction(first.sessionId, token, "step-1", observationId, "back", "other").error)
        assertEquals("step_id_conflict", state.reserveAction(first.sessionId, token, "step-1", "another-observation", "back", "hash").error)
        assertEquals("owner_mismatch", state.receipt(first.sessionId, "wrong-owner-token-123", "step-1").error)
        var submissions = 0
        assertEquals("action_mismatch", state.dispatchAction(reservation.ticket!!, page(), "other") { submissions++; true })
        assertEquals("stale_observation", state.dispatchAction(reservation.ticket!!, page("changed"), "hash") { submissions++; true })
        assertEquals("rejected", state.finishAction(reservation.ticket, null, "stale_observation").value!!.get("status").asString)
        assertEquals(0, submissions)
        val next = state.reserveAction(first.sessionId, token, "step-2", observationId, "back", "hash").value!!.ticket!!
        assertNull(state.dispatchAction(next, page(), "hash") { submissions++; true })
        assertEquals(1, submissions)
        assertTrue(state.mutate(first.sessionId, token, "cancel").value!!.get("cleanupPending").asBoolean)
        assertFalse(gate.tryStartExecution())
        assertEquals("failed", state.finishAction(next, page("after"), null).value!!.get("status").asString)
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
        assertEquals("stale_work", state.finishAction(next, page(), null).error)
    }

    @Test fun virtualObservationAgeIsCheckedAtSubmission() {
        for ((age, expected) in listOf(30_000L to null, 30_001L to "stale_observation", -1L to "stale_observation")) {
            val clock = Clock(); val state = AgentSessionState(Lease(TestOperationGate()), clock)
            val ticket = state.start(token, config.copy(maxDurationMs = 100_000, idleTimeoutMs = 100_000,
                screenMode = "virtual", targetPackage = "example.test")).value!!
            val observation = state.finishObservation(ticket, page(), null, true).value!!
            val work = state.reserveAction(ticket.sessionId, token, "step", observation.get("observationId").asString,
                "click", "hash").value!!.ticket!!
            clock.advance(age)
            var submitted = false
            assertEquals(expected, state.dispatchAction(work, page(), "hash") { submitted = true; true })
            assertEquals(expected == null, submitted)
        }
    }

    @Test fun virtualAgeStartsAtScreenshotCaptureRatherThanPublication() {
        val clock = Clock(); val state = AgentSessionState(Lease(TestOperationGate()), clock)
        val ticket = state.start(token, config.copy(maxDurationMs = 100_000, idleTimeoutMs = 100_000,
            screenMode = "virtual", targetPackage = "example.test")).value!!
        val captured = page().apply { addProperty("virtualCapturedElapsedMs", clock.now) }
        clock.advance(30_001)
        val observation = state.finishObservation(ticket, captured, null, true).value!!
        val work = state.reserveAction(ticket.sessionId, token, "step", observation.get("observationId").asString, "click", "hash").value!!.ticket!!
        assertEquals("stale_observation", state.dispatchAction(work, page(), "hash") { fail("must not submit"); true })
    }

    @Test fun previewPreservesObservationAndCancellationWaitsForPreviewWork() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val ticket = state.start(token, config.copy(screenMode = "virtual", targetPackage = "example.test")).value!!
        val control = object : AgentVirtualControl {
            override suspend fun create() = true
            override suspend fun launch() = true
            override fun capture() = AgentPageResult(page())
            override fun displayId() = 7
            override suspend fun release() = true
        }
        assertTrue(state.attachResource(ticket, control))
        val initial = state.finishObservation(ticket, page(), null, true).value!!
        assertEquals("owner_mismatch", state.beginVirtualPreview(ticket.sessionId, "wrong-owner-token-123").error)
        val preview = state.beginVirtualPreview(ticket.sessionId, token).value!!
        assertEquals("session_busy", state.beginObservation(ticket.sessionId, token).error)
        assertNotNull(state.finishVirtualPreview(preview, control, JsonObject(), null).value)
        assertEquals(initial.get("observationId"), state.currentObservation(ticket.sessionId, token).value!!.get("observationId"))
        val pending = state.beginVirtualPreview(ticket.sessionId, token).value!!
        assertTrue(state.mutate(ticket.sessionId, token, "cancel").value!!.get("cleanupPending").asBoolean)
        assertNull(state.claimAutomaticResourceCleanup()); assertFalse(gate.tryStartExecution())
        assertEquals("terminal_session", state.finishVirtualPreview(pending, control, JsonObject(), null).error)
        assertTrue(state.finishResourceCleanup(state.claimAutomaticResourceCleanup()!!, true))
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }

    @Test fun actionBudgetsAndNoProgressTerminateSessions() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val ticket = state.start(token, config.copy(maxNoProgressSteps = 2)).value!!
        var observationId = state.finishObservation(ticket, page(), null, true).value!!.get("observationId").asString
        for (n in 1..2) {
            val work = state.reserveAction(ticket.sessionId, token, "step-$n", observationId, "wait", "hash-$n").value!!.ticket!!
            assertNull(state.dispatchAction(work, page(), "hash-$n") { true })
            val receipt = state.finishAction(work, page(), null).value!!
            assertEquals("succeeded", receipt.get("status").asString)
            observationId = receipt.getAsJsonObject("settledObservation").get("observationId").asString
        }
        val status = state.status(ticket.sessionId, token).value!!
        assertEquals(2, status.get("acceptedSteps").asInt)
        assertEquals("no_progress_loop_detected", status.get("terminalReason").asString)
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }

    @Test fun visualProgressResetsNoProgressBudgetAndMissingEvidenceFallsBackToTree() {
        val state = AgentSessionState(Lease(TestOperationGate()), Clock())
        val ticket = state.start(token, config.copy(maxNoProgressSteps = 2)).value!!
        fun observed(hash: String?) = page().apply { hash?.let { addProperty("progressSignature", it) } }
        var id = state.finishObservation(ticket, observed("one"), null, true).value!!.get("observationId").asString
        fun action(step: Int, hash: String?) {
            val work = state.reserveAction(ticket.sessionId, token, "step-$step", id, "wait", "hash-$step").value!!.ticket!!
            assertNull(state.dispatchAction(work, page(), "hash-$step") { true })
            id = state.finishAction(work, observed(hash), null).value!!.getAsJsonObject("settledObservation").get("observationId").asString
        }
        action(1, "one")
        action(2, "two")
        assertEquals("active", state.status(ticket.sessionId, token).value!!.get("state").asString)
        action(3, null)
        action(4, null)
        assertEquals("no_progress_loop_detected", state.status(ticket.sessionId, token).value!!.get("terminalReason").asString)
    }

    @Test fun repeatedActionAndStepBudgetsStopDispatchBeforeDeviceSubmission() {
        val gate = TestOperationGate(); val state = AgentSessionState(Lease(gate), Clock())
        val initial = state.start(token, config.copy(maxRepeatedActions = 1)).value!!
        var obs = state.finishObservation(initial, page(), null, true).value!!.get("observationId").asString
        val first = state.reserveAction(initial.sessionId, token, "repeat-1", obs, "home", "same").value!!.ticket!!
        assertNull(state.dispatchAction(first, page(), "same") { true })
        obs = state.finishAction(first, page("changed"), null).value!!.getAsJsonObject("settledObservation").get("observationId").asString
        val second = state.reserveAction(initial.sessionId, token, "repeat-2", obs, "home", "same").value!!.ticket!!
        var dispatched = false
        assertEquals("loop_detected", state.dispatchAction(second, page("changed"), "same") { dispatched = true; true })
        assertFalse(dispatched)
        assertFalse(gate.tryStartExecution())
        assertEquals("failed", state.finishAction(second, null, "loop_detected").value!!.get("status").asString)
        assertTrue(gate.tryStartExecution()); gate.finishExecution()

        val next = state.start(token, config.copy(maxSteps = 1)).value!!
        obs = state.finishObservation(next, page(), null, true).value!!.get("observationId").asString
        val once = state.reserveAction(next.sessionId, token, "budget-1", obs, "back", "one").value!!.ticket!!
        assertNull(state.dispatchAction(once, page(), "one") { true })
        obs = state.finishAction(once, page("changed"), null).value!!.getAsJsonObject("settledObservation").get("observationId").asString
        val over = state.reserveAction(next.sessionId, token, "budget-2", obs, "home", "two").value!!.ticket!!
        assertEquals("step_budget_exhausted", state.dispatchAction(over, page("changed"), "two") { dispatched = true; true })
        assertFalse(dispatched)
        state.finishAction(over, null, "step_budget_exhausted")
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }
}
