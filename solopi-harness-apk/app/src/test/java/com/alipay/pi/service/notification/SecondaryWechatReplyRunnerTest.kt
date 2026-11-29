package com.alipay.pi.service.notification

import com.alipay.pi.wechat.SECONDARY_DISPLAY_ROUTE
import com.alipay.pi.wechat.WechatReplyRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryWechatReplyRunnerTest {
    private val rule = WechatReplyRule(id = "rule", shortcutId = "", personKey = "", displayName = "friend",
        agentId = "agent", enabled = true, enabledAt = 100, route = SECONDARY_DISPLAY_ROUTE, secondaryWechatId = "wx-id")
    private val signal = SecondaryWechatSignal("notification", 200, secondaryWechatTextHash("hello"), 1, 1)
    private val good = VerifiedWechatMessage("wx-id", true, true, true, true, "hello", "window")
    private object Prepared : PreparedWechatReply

    private class Driver(var message: VerifiedWechatMessage? = null) : SecondaryWechatUiDriver {
        var prepared = false
        var submitted = false
        var closed = false
        var submissionCount = 0
        var confirmationCount = 0
        var outgoingMessageObserved = true
        override suspend fun openAndVerify(rule: WechatReplyRule, signal: SecondaryWechatSignal) = message
        override suspend fun openUnanswered(rule: WechatReplyRule) = message
        override suspend fun prepareReply(message: VerifiedWechatMessage, reply: String): PreparedWechatReply {
            prepared = true
            return Prepared
        }
        override fun validateAndSubmit(prepared: PreparedWechatReply): SecondaryWechatSubmit {
            submitted = true
            submissionCount++
            return SecondaryWechatSubmit.SUBMITTED
        }
        override suspend fun confirmSubmission(prepared: PreparedWechatReply): Boolean {
            confirmationCount++
            return outgoingMessageObserved
        }
        override suspend fun close() { closed = true }
    }

    private class Runtime : SecondaryWechatRuntime {
        var clock = 300L
        var current = true
        var claimed = true
        var generated = false
        var submission = SecondaryWechatSubmit.SUBMITTED
        var cancel = false
        var generationTimesOut = false
        var ruleCurrent = true
        var readMayContinue = true
        var afterGenerate: () -> Unit = {}
        override fun now() = clock
        override suspend fun isCurrent(signal: SecondaryWechatSignal) = current
        override suspend fun isRuleCurrent(rule: WechatReplyRule) = ruleCurrent
        override suspend fun acceptVerifiedRead(signal: SecondaryWechatSignal) = readMayContinue
        override suspend fun claim(rule: WechatReplyRule, signal: SecondaryWechatSignal, message: VerifiedWechatMessage) = claimed
        override suspend fun generate(rule: WechatReplyRule, message: String): String {
            if (cancel) throw CancellationException()
            if (generationTimesOut) withTimeout(1) { awaitCancellation() }
            generated = true
            afterGenerate()
            return "reply"
        }
        override suspend fun submitIfCurrent(rule: WechatReplyRule, signal: SecondaryWechatSignal,
                                             prepared: PreparedWechatReply, driver: SecondaryWechatUiDriver): SecondaryWechatSubmit =
            if (submission == SecondaryWechatSubmit.SUBMITTED) driver.validateAndSubmit(prepared) else submission
        override suspend fun submitBacklogIfCurrent(rule: WechatReplyRule, prepared: PreparedWechatReply,
                                                    driver: SecondaryWechatUiDriver): SecondaryWechatSubmit =
            if (ruleCurrent && submission == SecondaryWechatSubmit.SUBMITTED) driver.validateAndSubmit(prepared)
            else SecondaryWechatSubmit.CHANGED
    }

    @Test fun validRuleAndMessageSubmitOnce() = runBlocking {
        val runtime = Runtime()
        val driver = Driver(good)
        assertEquals(SecondaryWechatResult.SUBMITTED, SecondaryWechatReplyRunner(runtime).process(rule, signal, driver))
        assertTrue(driver.prepared && driver.submitted && driver.closed)
        assertEquals(1, driver.submissionCount)
        assertEquals(1, driver.confirmationCount)
    }

    @Test fun unconfirmedGestureRemainsUncertainWithoutAnotherSend() = runBlocking {
        val driver = Driver(good).apply { outgoingMessageObserved = false }
        assertEquals(SecondaryWechatResult.UNCERTAIN, SecondaryWechatReplyRunner(Runtime()).process(rule, signal, driver))
        assertEquals(1, driver.submissionCount)
        assertEquals(1, driver.confirmationCount)
        assertTrue(driver.closed)
    }

    @Test fun modelTimeoutIsReportedWithoutCancellingTheWorkerOrSendingEitherReply() = runBlocking {
        val driver = Driver(good)
        val backlogDriver = Driver(good)
        val runtime = Runtime().apply { generationTimesOut = true }
        val stages = mutableListOf<String>()
        val runner = SecondaryWechatReplyRunner(runtime, stages::add)
        assertEquals(SecondaryWechatResult.MODEL_TIMEOUT, runner.process(rule, signal, driver))
        assertEquals(SecondaryWechatResult.MODEL_TIMEOUT,
            runner.processBacklog(rule.copy(secondaryConsentGranted = true), backlogDriver))
        assertEquals(listOf("model_timeout", "model_timeout"), stages)
        assertFalse(driver.submitted)
        assertFalse(backlogDriver.submitted)
        assertTrue(driver.closed)
        assertTrue(backlogDriver.closed)
    }

    @Test fun enablingCanReplyOnceToAVerifiedBacklogWithoutANotification() = runBlocking {
        val runtime = Runtime().apply { current = false; readMayContinue = false; claimed = false }
        val driver = Driver(good)
        val enabled = rule.copy(secondaryConsentGranted = true)
        assertEquals(SecondaryWechatResult.SUBMITTED, SecondaryWechatReplyRunner(runtime).processBacklog(enabled, driver))
        assertEquals(1, driver.submissionCount)
        assertEquals(1, driver.confirmationCount)
        assertTrue(driver.closed)
    }

    @Test fun backlogNeedsFreshConsentAndStopsIfTheRuleChanges() = runBlocking {
        val enabled = rule.copy(secondaryConsentGranted = true)
        val expiredRuntime = Runtime().apply { clock = enabled.enabledAt + 120_001 }
        assertEquals(SecondaryWechatResult.EXPIRED, SecondaryWechatReplyRunner(expiredRuntime).processBacklog(enabled, Driver(good)))
        val runtime = Runtime()
        val driver = Driver(good)
        assertEquals(SecondaryWechatResult.EXPIRED, SecondaryWechatReplyRunner(runtime).processBacklog(rule, driver))
        assertFalse(runtime.generated)
        runtime.afterGenerate = { runtime.ruleCurrent = false }
        assertEquals(SecondaryWechatResult.CHANGED, SecondaryWechatReplyRunner(runtime).processBacklog(enabled, driver))
        assertFalse(driver.prepared)
        assertFalse(driver.submitted)
    }

    @Test fun unverifiedContactGroupOrMessageNeverGenerates() = runBlocking {
        val bad = listOf(null, VerifiedWechatMessage("other", true, true, true, true, "hello", "window"),
            VerifiedWechatMessage("wx-id", false, true, true, true, "hello", "window"),
            VerifiedWechatMessage("wx-id", true, false, true, true, "hello", "window"),
            VerifiedWechatMessage("wx-id", true, true, true, true, "different", "window"),
            VerifiedWechatMessage("wx-id", true, true, true, true, "hello", ""),
            // Identical text from a different sender cannot prove this notification's target.
            VerifiedWechatMessage("wx-id", true, true, false, true, "hello", "window"),
            // Merged or repeated notifications cannot prove a unique incoming message.
            VerifiedWechatMessage("wx-id", true, true, true, false, "hello", "window"))
        bad.forEach { message ->
            val runtime = Runtime()
            val driver = Driver(message)
            assertEquals(SecondaryWechatResult.UNVERIFIED, SecondaryWechatReplyRunner(runtime).process(rule, signal, driver))
            assertFalse(runtime.generated)
            assertFalse(driver.submitted)
            assertTrue(driver.closed)
        }
    }

    @Test fun disabledExpiredDuplicateAndChangedSignalsStopBeforeSending() = runBlocking {
        val disabled = Driver(good)
        assertEquals(SecondaryWechatResult.EXPIRED, SecondaryWechatReplyRunner(Runtime()).process(rule.copy(enabled = false), signal, disabled))
        assertTrue(disabled.closed)
        val expired = Driver(good)
        assertEquals(SecondaryWechatResult.EXPIRED, SecondaryWechatReplyRunner(Runtime().apply { clock = 120_201 }).process(rule, signal, expired))
        assertFalse(expired.submitted)
        val duplicate = Driver(good)
        assertEquals(SecondaryWechatResult.DUPLICATE, SecondaryWechatReplyRunner(Runtime().apply { claimed = false }).process(rule, signal, duplicate))
        assertFalse(duplicate.submitted)
        val changed = Driver(good)
        val runtime = Runtime().apply { afterGenerate = { current = false } }
        assertEquals(SecondaryWechatResult.CHANGED, SecondaryWechatReplyRunner(runtime).process(rule, signal, changed))
        assertFalse(changed.prepared)
    }

    @Test fun finalRevalidationFailureDoesNotSubmit() = runBlocking {
        val driver = Driver(good)
        val runtime = Runtime().apply { submission = SecondaryWechatSubmit.CHANGED }
        assertEquals(SecondaryWechatResult.CHANGED, SecondaryWechatReplyRunner(runtime).process(rule, signal, driver))
        assertFalse(driver.submitted)
        assertEquals(0, driver.confirmationCount)
        assertTrue(driver.closed)
    }

    @Test fun disablingTheRuleDuringGenerationAvoidsWritingADraft() = runBlocking {
        val driver = Driver(good)
        val runtime = Runtime().apply { afterGenerate = { ruleCurrent = false } }
        assertEquals(SecondaryWechatResult.CHANGED, SecondaryWechatReplyRunner(runtime).process(rule, signal, driver))
        assertFalse(driver.prepared)
        assertFalse(driver.submitted)
    }

    @Test fun aCanceledReadCannotSendTextToTheModel() = runBlocking {
        val runtime = Runtime().apply { readMayContinue = false }
        val driver = Driver(good)
        assertEquals(SecondaryWechatResult.CHANGED, SecondaryWechatReplyRunner(runtime).process(rule, signal, driver))
        assertFalse(runtime.generated)
        assertFalse(driver.prepared)
        assertTrue(driver.closed)
    }

    @Test fun cancellationReleasesDisplay() = runBlocking {
        val driver = Driver(good)
        val runtime = Runtime().apply { cancel = true }
        var cancelled = false
        try { SecondaryWechatReplyRunner(runtime).process(rule, signal, driver) }
        catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertTrue(driver.closed)
        assertFalse(driver.submitted)
    }
}
