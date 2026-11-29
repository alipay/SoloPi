package com.alipay.pi.wechat

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Device observation is never supplied by a tool call or ordinary notification. */
internal interface SecondaryWechatContactObserver {
    suspend fun observe(rule: WechatReplyRule): ObservedWechatContact?
}

internal data class ObservedWechatContact(
    val displayName: String,
    val wechatId: String,
    val profileDisplayName: String? = null,
) {
    override fun toString(): String = "ObservedWechatContact(redacted)"
}

sealed class SecondaryWechatBindingState {
    data object Idle : SecondaryWechatBindingState()
    data class Unavailable(val ruleId: String) : SecondaryWechatBindingState()
    data class NeedsConfirmation(
        val ruleId: String,
        val displayName: String,
        val wechatId: String,
        val profileDisplayName: String? = null,
    ) : SecondaryWechatBindingState() {
        override fun toString(): String = "NeedsConfirmation(redacted)"
    }
    data class Bound(val ruleId: String) : SecondaryWechatBindingState()
    data class Failed(val ruleId: String) : SecondaryWechatBindingState()
}

@Singleton
class SecondaryWechatBindingCoordinator internal constructor(
    private val getRule: suspend (String) -> WechatReplyRule?,
    private val saveBinding: suspend (WechatReplyRule, String) -> Unit,
    private val observer: SecondaryWechatContactObserver,
    private val now: () -> Long,
) {
    @Inject internal constructor(
        rules: WechatReplyRuleRepository,
        observer: SecondaryWechatDeviceContactObserver,
    ) : this(
        { id -> rules.rules.first().singleOrNull { it.id == id } },
        { rule, identity -> rules.bindSecondaryVerified(rule, identity); Unit },
        observer,
        SystemClock::elapsedRealtime,
    )

    private data class Pending(val rule: WechatReplyRule, val contact: ObservedWechatContact, val expiresAt: Long)
    private val mutex = Mutex()
    private var pending: Pending? = null
    private val mutableState = MutableStateFlow<SecondaryWechatBindingState>(SecondaryWechatBindingState.Idle)
    val state: StateFlow<SecondaryWechatBindingState> = mutableState.asStateFlow()

    /** A null observation means no verified device observation is available. */
    suspend fun start(ruleId: String): SecondaryWechatBindingState = mutex.withLock {
        pending = null
        set(SecondaryWechatBindingState.Idle)
        val rule = getRule(ruleId)
        if (rule == null || !rule.isSecondary || rule.isBound || rule.enabled) {
            return@withLock set(SecondaryWechatBindingState.Failed(ruleId))
        }
        val observed = try { observer.observe(rule) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { return@withLock set(SecondaryWechatBindingState.Failed(ruleId)) }
            ?: return@withLock set(SecondaryWechatBindingState.Unavailable(ruleId))
        if (!validObservation(rule, observed)) return@withLock set(SecondaryWechatBindingState.Failed(ruleId))
        pending = Pending(rule, observed, now() + CONFIRMATION_WINDOW_MS)
        set(SecondaryWechatBindingState.NeedsConfirmation(ruleId, observed.displayName, observed.wechatId, observed.profileDisplayName))
    }

    /** Called only by the settings confirmation UI; a tool cannot submit an identity or confirmation. */
    suspend fun confirm(ruleId: String): SecondaryWechatBindingState = mutex.withLock {
        val candidate = pending
        pending = null
        if (candidate == null || candidate.rule.id != ruleId || now() >= candidate.expiresAt ||
            getRule(ruleId) != candidate.rule) return@withLock set(SecondaryWechatBindingState.Failed(ruleId))
        val again = try { observer.observe(candidate.rule) } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { return@withLock set(SecondaryWechatBindingState.Failed(ruleId)) }
        if (again == null || again != candidate.contact || !validObservation(candidate.rule, again) ||
            now() >= candidate.expiresAt) {
            return@withLock set(SecondaryWechatBindingState.Failed(ruleId))
        }
        try {
            saveBinding(candidate.rule, again.wechatId)
            val saved = getRule(ruleId)
            if (saved == null || !saved.isSecondary || saved.secondaryWechatId != again.wechatId || saved.enabled) {
                return@withLock set(SecondaryWechatBindingState.Failed(ruleId))
            }
            set(SecondaryWechatBindingState.Bound(ruleId))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            set(SecondaryWechatBindingState.Failed(ruleId))
        }
    }

    suspend fun cancel() = mutex.withLock {
        pending = null
        set(SecondaryWechatBindingState.Idle)
    }

    private fun validObservation(rule: WechatReplyRule, contact: ObservedWechatContact?): Boolean =
        contact != null && contact.displayName == rule.displayName && contact.wechatId.isNotBlank() &&
            contact.wechatId.length <= 512 && contact.wechatId == contact.wechatId.trim()

    private fun set(value: SecondaryWechatBindingState): SecondaryWechatBindingState {
        mutableState.value = value
        return value
    }

    companion object { internal const val CONFIRMATION_WINDOW_MS = 120_000L }
}
