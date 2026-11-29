package com.alipay.pi.service.notification

import com.alipay.pi.wechat.WechatReplyRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/** A transient signal: notification text is used only to compare with a verified incoming message. */
internal class SecondaryWechatSignal(
    val key: String,
    val postedAt: Long,
    val textHash: String,
    val connection: Long,
    val revision: Long,
    val titleHash: String? = null,
) {
    override fun toString(): String = "SecondaryWechatSignal(redacted)"
}

/** Created only by the device driver after reading the conversation and contact profile. */
internal class VerifiedWechatMessage(
    val wechatId: String,
    val privateChat: Boolean,
    val incoming: Boolean,
    /** Conversation and message were independently verified in the owned display. */
    val notificationTargetVerified: Boolean,
    /** The signal and visible message represent one unambiguous incoming message. */
    val singleIncomingMessage: Boolean,
    val text: String,
    val screenToken: String,
) {
    override fun toString(): String = "VerifiedWechatMessage(redacted)"
}

internal interface PreparedWechatReply
internal enum class SecondaryWechatSubmit { SUBMITTED, CHANGED, UNCERTAIN }
internal enum class SecondaryWechatResult {
    SUBMITTED, UNVERIFIED, DUPLICATE, EXPIRED, CHANGED, MODEL_TIMEOUT, FAILED, UNCERTAIN
}

/**
 * Implementations operate exclusively on the owned secondary display. Preparation must
 * verify the input was written; submit must check the same window, contact, message,
 * and input immediately before issuing its one send action.
 */
internal interface SecondaryWechatUiDriver {
    suspend fun openAndVerify(rule: WechatReplyRule, signal: SecondaryWechatSignal): VerifiedWechatMessage?
    suspend fun openUnanswered(rule: WechatReplyRule): VerifiedWechatMessage? = null
    suspend fun prepareReply(message: VerifiedWechatMessage, reply: String): PreparedWechatReply?
    fun validateAndSubmit(prepared: PreparedWechatReply): SecondaryWechatSubmit
    /** Reads the result of the single dispatch. This method cannot submit or retry the reply. */
    suspend fun confirmSubmission(prepared: PreparedWechatReply): Boolean
    suspend fun close()
}

/** Platform dependencies include atomic rule+notification revalidation during submission. */
internal interface SecondaryWechatRuntime {
    fun now(): Long
    suspend fun isCurrent(signal: SecondaryWechatSignal): Boolean
    suspend fun isRuleCurrent(rule: WechatReplyRule): Boolean
    suspend fun acceptVerifiedRead(signal: SecondaryWechatSignal): Boolean
    suspend fun claim(rule: WechatReplyRule, signal: SecondaryWechatSignal, message: VerifiedWechatMessage): Boolean
    suspend fun generate(rule: WechatReplyRule, message: String): String
    suspend fun submitIfCurrent(rule: WechatReplyRule, signal: SecondaryWechatSignal,
                                prepared: PreparedWechatReply, driver: SecondaryWechatUiDriver): SecondaryWechatSubmit
    suspend fun submitBacklogIfCurrent(rule: WechatReplyRule,
                                       prepared: PreparedWechatReply, driver: SecondaryWechatUiDriver): SecondaryWechatSubmit =
        SecondaryWechatSubmit.CHANGED
}

/** One instance is owned by the listener's serial worker. */
internal class SecondaryWechatReplyRunner(
    private val runtime: SecondaryWechatRuntime,
    private val logStage: (String) -> Unit = {},
) {
    suspend fun process(rule: WechatReplyRule, signal: SecondaryWechatSignal,
                        driver: SecondaryWechatUiDriver): SecondaryWechatResult = runReply(rule, signal, driver)

    suspend fun processBacklog(rule: WechatReplyRule, driver: SecondaryWechatUiDriver): SecondaryWechatResult =
        runReply(rule, null, driver)

    private suspend fun runReply(rule: WechatReplyRule, signal: SecondaryWechatSignal?,
                                 driver: SecondaryWechatUiDriver): SecondaryWechatResult {
        var submitting = false
        fun eligibleNow() = if (signal == null) wechatBacklogEligible(rule, runtime.now()) else eligible(rule, signal, runtime.now())
        try {
            if (!eligibleNow()) return SecondaryWechatResult.EXPIRED
            if (signal != null && !runtime.isCurrent(signal)) return changed("notification_before_read")
            if (!runtime.isRuleCurrent(rule)) return changed("rule_before_read")
            val message = (if (signal == null) driver.openUnanswered(rule) else driver.openAndVerify(rule, signal))
                ?: return SecondaryWechatResult.UNVERIFIED
            if (!matches(rule, signal, message)) {
                logStage("verified_message_mismatch")
                return SecondaryWechatResult.UNVERIFIED
            }
            if (!eligibleNow()) return SecondaryWechatResult.EXPIRED
            if (signal != null && !runtime.acceptVerifiedRead(signal)) return changed("read_no_longer_current")
            if (signal != null && !runtime.isCurrent(signal)) return changed("notification_after_read")
            if (!runtime.isRuleCurrent(rule)) return changed("rule_after_read")
            if (signal != null && !runtime.claim(rule, signal, message)) return SecondaryWechatResult.DUPLICATE
            val reply = try {
                runtime.generate(rule, message.text).trim()
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                logStage("model_timeout")
                return SecondaryWechatResult.MODEL_TIMEOUT
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                logStage("model_failed")
                return SecondaryWechatResult.FAILED
            }
            if (reply.isEmpty() || reply.length > 2_000) {
                logStage("model_invalid_reply")
                return SecondaryWechatResult.FAILED
            }
            if (!eligibleNow()) return SecondaryWechatResult.EXPIRED
            if (signal != null && !runtime.isCurrent(signal)) return changed("notification_after_generation")
            if (!runtime.isRuleCurrent(rule)) return changed("rule_after_generation")
            val prepared = driver.prepareReply(message, reply) ?: return SecondaryWechatResult.UNVERIFIED
            if (!eligibleNow()) return SecondaryWechatResult.EXPIRED
            submitting = true
            val submitted = if (signal == null) runtime.submitBacklogIfCurrent(rule, prepared, driver)
                else runtime.submitIfCurrent(rule, signal, prepared, driver)
            return when (submitted) {
                SecondaryWechatSubmit.SUBMITTED -> if (driver.confirmSubmission(prepared)) {
                    SecondaryWechatResult.SUBMITTED
                } else {
                    SecondaryWechatResult.UNCERTAIN
                }
                SecondaryWechatSubmit.CHANGED -> SecondaryWechatResult.CHANGED
                SecondaryWechatSubmit.UNCERTAIN -> SecondaryWechatResult.UNCERTAIN
            }
        } catch (_: TimeoutCancellationException) {
            // A timeout inside a step must not stop the serial worker. Honour cancellation of the worker itself.
            currentCoroutineContext().ensureActive()
            return if (submitting) SecondaryWechatResult.UNCERTAIN else SecondaryWechatResult.FAILED
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return if (submitting) SecondaryWechatResult.UNCERTAIN else SecondaryWechatResult.FAILED
        } finally {
            withContext(NonCancellable) { runCatching { driver.close() } }
        }
    }

    private fun changed(stage: String): SecondaryWechatResult {
        logStage(stage)
        return SecondaryWechatResult.CHANGED
    }

    private fun eligible(rule: WechatReplyRule, signal: SecondaryWechatSignal, now: Long): Boolean =
        rule.isSecondary && rule.enabled && rule.isBound && rule.enabledAt > 0 &&
            signal.key.isNotBlank() && signal.postedAt > rule.enabledAt &&
            now >= signal.postedAt && now - signal.postedAt <= 120_000L

    private fun matches(rule: WechatReplyRule, signal: SecondaryWechatSignal?, message: VerifiedWechatMessage): Boolean =
        message.privateChat && message.incoming && message.notificationTargetVerified && message.singleIncomingMessage &&
            message.wechatId == rule.secondaryWechatId &&
            message.screenToken.isNotBlank() && message.text.isNotBlank() && message.text.length <= 4_000 &&
            (signal == null || secondaryWechatTextHash(message.text) == signal.textHash)
}

internal fun wechatBacklogEligible(rule: WechatReplyRule, now: Long): Boolean =
    rule.isSecondary && rule.appPackage == WeChatNotificationParser.PACKAGE_NAME && rule.enabled && rule.isBound &&
        rule.secondaryConsentGranted && rule.enabledAt > 0 && now - rule.enabledAt in 0..120_000L

internal fun secondaryWechatTextHash(text: String): String = MessageDigest.getInstance("SHA-256")
    .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
