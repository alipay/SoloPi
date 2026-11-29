package com.alipay.pi.ui.chat

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class SecondaryReviewCoordinatorTest {
    private val details = SecondaryReviewDetails(SecondaryReviewStage.BEFORE_INPUT, "contact", "message")
    @Test fun onlyMatchingRequestCanBeAccepted() = runBlocking {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        val result = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(byteArrayOf(1), details) }
        val id = requireNotNull(coordinator.request.value).id
        coordinator.respond(id + 1, true)
        assertFalse(result.isCompleted)
        coordinator.respond(id, true)
        coordinator.respond(id, false)
        assertTrue(requireNotNull(result.await()).accepted)
        assertNull(coordinator.request.value)
    }

    @Test fun timeoutAndCancellationClearPendingRequest() = runBlocking {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        assertNull(coordinator.awaitConfirmation(byteArrayOf(1), details, timeoutMillis = 10))
        assertNull(coordinator.request.value)
        val task = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(byteArrayOf(1), details) }
        task.cancelAndJoin()
        assertNull(coordinator.request.value)
    }

    @Test fun rejectionEndsRequest() = runBlocking {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        val result = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(byteArrayOf(1), details) }
        coordinator.respond(requireNotNull(coordinator.request.value).id, false)
        assertFalse(requireNotNull(result.await()).accepted)
        assertNull(coordinator.request.value)
    }

    @Test fun stoppingHostRejectsPendingAndFutureRequestsUntilRestart() = runBlocking {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        val result = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(byteArrayOf(1), details) }
        val oldId = requireNotNull(coordinator.request.value).id
        coordinator.stop()
        assertFalse(requireNotNull(result.await()).accepted)
        assertNull(coordinator.request.value)
        assertNull(coordinator.awaitConfirmation(byteArrayOf(1), details))

        coordinator.start()
        val next = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(byteArrayOf(1), details) }
        val newId = requireNotNull(coordinator.request.value).id
        coordinator.respond(oldId, true)
        assertFalse(next.isCompleted)
        coordinator.respond(newId, true)
        assertTrue(requireNotNull(next.await()).accepted)
    }

    @Test fun detailsAreBoundToRequest() = runBlocking {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        val task = async(start = CoroutineStart.UNDISPATCHED) { coordinator.awaitConfirmation(byteArrayOf(1), details) }
        val request = requireNotNull(coordinator.request.value)
        assertTrue(request.details == details)
        coordinator.respond(request.id, false)
        task.await()
        Unit
    }

    @Test fun freshFrameRequiresNewGenerationAndPostConfirmationTimestamp() {
        assertTrue(isFreshReviewScreenshot(110, 120, 105, 100))
        assertTrue(isFreshReviewScreenshot(105, 120, 105, null))
        assertFalse(isFreshReviewScreenshot(104, 120, 105, null))
        assertFalse(isFreshReviewScreenshot(105, 120, 105, 105))
        assertFalse(isFreshReviewScreenshot(110, 2_111, 105, 100))
        assertFalse(isFreshReviewScreenshot(130, 120, 105, 100))
    }

    @Test fun stopCleansUpOnceAndPreventsRepeatActionsUntilNewTurn() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        var cleanups = 0
        assertTrue(coordinator.installCleanup { cleanups++ })
        assertFalse(coordinator.installCleanup { cleanups++ })
        assertTrue(coordinator.claimInput())
        assertFalse(coordinator.claimInput())
        assertTrue(coordinator.claimSend())
        assertFalse(coordinator.claimSend())
        coordinator.setBeforeSendImage(byteArrayOf(1))
        coordinator.stop()
        coordinator.stop()
        coordinator.clearCleanup()
        assertEquals(1, cleanups)
        assertNull(coordinator.beforeSendImage())
        assertFalse(coordinator.claimInput())
        assertFalse(coordinator.claimSend())
        coordinator.acknowledgeUnresolvedSend()
        coordinator.start()
        assertTrue(coordinator.claimInput())
        assertTrue(coordinator.claimSend())
    }

    @Test fun explicitCleanupRemovesSnapshotAndIsIdempotent() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        var cleanups = 0
        assertTrue(coordinator.installCleanup { cleanups++ })
        coordinator.setBeforeSendImage(byteArrayOf(2))
        coordinator.clearCleanup()
        coordinator.stop()
        assertEquals(1, cleanups)
        assertNull(coordinator.beforeSendImage())
    }

    @Test fun unresolvedSendBlocksMutationsButAllowsObservationUntilConfirmedOrNewSession() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        assertNull(coordinator.blockUnresolvedSend("secondary_click", "before"))
        assertTrue(coordinator.claimSend())
        for (name in listOf("secondary_click", "secondary_input_text_at", "secondary_wechat_send_prepared",
                "run_tool_batch", "execute_python", "phone_shell", "write_clipboard")) {
            val blocked = requireNotNull(coordinator.blockUnresolvedSend(name, "call"))
            assertTrue(blocked.isError)
            assertEquals("call", blocked.toolCallId)
        }
        for (name in listOf("secondary_screenshot", "secondary_read_screen_text", "secondary_get_ui_tree", "secondary_wait")) {
            assertNull(coordinator.blockUnresolvedSend(name, "read"))
        }
        coordinator.clearCleanup()
        assertTrue(requireNotNull(coordinator.blockUnresolvedSend("secondary_click", "uncertain")).isError)
        coordinator.confirmSend()
        assertNull(coordinator.blockUnresolvedSend("secondary_click", "confirmed"))
        assertFalse(coordinator.claimSend())
        coordinator.stop()
        coordinator.start()
        assertNull(coordinator.blockUnresolvedSend("secondary_click", "next"))
        assertTrue(coordinator.claimSend())
    }

    @Test fun unresolvedSendPersistsAcrossStoppedAndRestartedTurns() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        assertTrue(coordinator.claimSend())
        coordinator.stop()
        coordinator.start()
        assertTrue(requireNotNull(coordinator.blockUnresolvedSend("secondary_click", "next-turn")).isError)
        assertNull(coordinator.blockUnresolvedSend("secondary_screenshot", "observe"))
        assertFalse(coordinator.claimSend())
    }

    @Test fun unresolvedSendSurvivesCoordinatorRecreationUntilUserAcknowledges() {
        val store = object : SecondarySendLockStore {
            var value = false
            override fun read() = value
            override fun write(unresolved: Boolean): Boolean { value = unresolved; return true }
        }
        val first = SecondaryReviewCoordinator(store) { 123L }.also { it.start() }
        assertTrue(first.claimSend())
        first.stop()
        val restored = SecondaryReviewCoordinator(store) { 124L }
        assertTrue(restored.sendUnresolved.value)
        assertTrue(requireNotNull(restored.blockUnresolvedSend("secondary_click", "later")).isError)
        restored.start()
        restored.acknowledgeUnresolvedSend()
        assertTrue(restored.sendUnresolved.value)
        restored.stop()
        restored.acknowledgeUnresolvedSend()
        assertFalse(restored.sendUnresolved.value)
        assertFalse(SecondaryReviewCoordinator(store) { 125L }.sendUnresolved.value)
    }

    @Test fun recreatedIdleCoordinatorCanAcknowledgePersistentUnresolvedSend() = runBlocking {
        val store = object : SecondarySendLockStore {
            var value = false
            override fun read() = value
            override fun write(unresolved: Boolean): Boolean { value = unresolved; return true }
        }
        val previousProcess = SecondaryReviewCoordinator(store) { 100L }.also { it.start() }
        assertTrue(previousProcess.claimSend())
        // A process may terminate after dispatch without ever running stop().
        val restored = SecondaryReviewCoordinator(store) { 101L }
        assertTrue(restored.sendUnresolved.value)
        assertFalse(restored.claimSend())
        assertNull(restored.awaitConfirmation(byteArrayOf(1), details, 10))
        restored.acknowledgeUnresolvedSend()
        assertFalse(restored.sendUnresolved.value)
        assertFalse(store.value)
        restored.start()
        assertTrue(restored.claimSend())
        restored.acknowledgeUnresolvedSend()
        assertTrue(restored.sendUnresolved.value)
        restored.stop()
        restored.acknowledgeUnresolvedSend()
        assertFalse(restored.sendUnresolved.value)
        assertFalse(SecondaryReviewCoordinator(store) { 102L }.sendUnresolved.value)
    }

    @Test fun registrationStartsEveryTurnAndIdleAcknowledgementIsBlockedWhileRunning() {
        val store = object : SecondarySendLockStore {
            var value = false
            override fun read() = value
            override fun write(unresolved: Boolean): Boolean { value = unresolved; return true }
        }
        val coordinator = SecondaryReviewCoordinator(store) { 123L }
        repeat(2) {
            com.alipay.pi.service.agent.AgentExecutionService.registerReviewCoordinator(coordinator)
            assertTrue(coordinator.claimSend())
            coordinator.acknowledgeUnresolvedSend()
            assertTrue(coordinator.sendUnresolved.value)
            coordinator.stop()
            com.alipay.pi.service.agent.AgentExecutionService.clearReviewCoordinator(coordinator)
            coordinator.acknowledgeUnresolvedSend()
            assertFalse(coordinator.sendUnresolved.value)
        }
    }

    @Test fun storageFailureNeverAllowsSendOrClearsLock() {
        val store = object : SecondarySendLockStore {
            var value = false
            var fail = true
            override fun read() = value
            override fun write(unresolved: Boolean): Boolean {
                if (fail) return false
                value = unresolved
                return true
            }
        }
        val coordinator = SecondaryReviewCoordinator(store) { 123L }.also { it.start() }
        assertFalse(coordinator.claimSend())
        store.fail = false
        assertTrue(coordinator.claimSend())
        store.fail = true
        assertFalse(coordinator.confirmSend())
        coordinator.stop()
        coordinator.acknowledgeUnresolvedSend()
        assertTrue(coordinator.sendUnresolved.value)
    }

    @Test fun rejectedBeforeDispatchDoesNotLockOtherActions() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        coordinator.clearCleanup()
        assertNull(coordinator.blockUnresolvedSend("secondary_click", "not_sent"))
    }

    @Test fun focusedDraftAllowsOnlyObservationWriteAndCancelUntilCleanedUp() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        var cleanups = 0
        assertTrue(coordinator.installCleanup { cleanups++ })
        assertTrue(coordinator.markFocusPending())
        assertFalse(coordinator.markFocusPending())
        for (name in listOf("secondary_screenshot", "secondary_read_screen_text", "secondary_wechat_write_message",
                "secondary_wechat_cancel_prepared")) assertNull(coordinator.blockUnresolvedSend(name, "read"))
        for (name in listOf("secondary_click", "secondary_open_app", "secondary_input_text", "run_tool_batch")) {
            assertTrue(requireNotNull(coordinator.blockUnresolvedSend(name, "mutate")).isError)
        }
        coordinator.clearCleanup()
        assertEquals(1, cleanups)
        assertNull(coordinator.blockUnresolvedSend("secondary_click", "after-cancel"))
        assertTrue(coordinator.markFocusPending())
        coordinator.stop()
        coordinator.start()
        assertNull(coordinator.blockUnresolvedSend("secondary_click", "next-turn"))
    }

    @Test fun writtenDraftReleasesFocusGateButNotAnUnresolvedSendGate() {
        val coordinator = SecondaryReviewCoordinator { 123L }.also { it.start() }
        assertTrue(coordinator.markFocusPending())
        coordinator.clearFocusPending()
        assertNull(coordinator.blockUnresolvedSend("secondary_wechat_send_prepared", "send"))
        assertTrue(coordinator.claimSend())
        assertTrue(requireNotNull(coordinator.blockUnresolvedSend("secondary_wechat_cancel_prepared", "cancel")).isError)
        assertNull(coordinator.blockUnresolvedSend("secondary_screenshot", "inspect"))
    }
}
