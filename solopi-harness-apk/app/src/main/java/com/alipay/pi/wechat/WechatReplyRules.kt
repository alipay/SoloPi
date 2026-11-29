package com.alipay.pi.wechat

import android.content.Context
import com.alipay.pi.service.notification.SecondaryWechatNotificationDiagnostic
import com.alipay.pi.service.notification.WeChatNotificationParser
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.wechatReplyDataStore: DataStore<Preferences> by preferencesDataStore(name = "wechat_reply_rules")

data class WechatReplyRule(
    val id: String = UUID.randomUUID().toString(),
    val shortcutId: String,
    val personKey: String,
    val displayName: String,
    val agentId: String,
    val enabled: Boolean = false,
    val enabledAt: Long = 0,
    /** Null is the original notification transport. */
    val route: String? = null,
    val secondaryWechatId: String? = null,
    val requestedReply: String? = null,
    val packageName: String? = null,
    val archiveSince: Long = 0,
    val secondaryConsentGranted: Boolean = false,
) {
    val appPackage: String get() = packageName ?: WeChatNotificationParser.PACKAGE_NAME
    val isSecondary: Boolean get() = route == SECONDARY_DISPLAY_ROUTE
    val isBound: Boolean get() = if (isSecondary) !secondaryWechatId.isNullOrBlank()
        else route == null && shortcutId.isNotBlank() && personKey.isNotBlank()
}

const val SECONDARY_DISPLAY_ROUTE = "secondary_display"

enum class MessagingMode { PAUSED, ARCHIVE, REPLY }

internal fun WechatReplyRule.matchesConversation(app: String, conversation: String, person: String): Boolean =
    !isSecondary && appPackage == app && shortcutId == conversation && personKey == person

internal fun configureMessagingRule(rule: WechatReplyRule, mode: MessagingMode, instruction: String?, now: Long): WechatReplyRule {
    require(rule.isBound && !rule.isSecondary)
    require(instruction == null || (instruction.isNotBlank() && instruction.length <= 2_000))
    val reply = mode == MessagingMode.REPLY
    val sameReply = rule.enabled && rule.requestedReply == instruction
    return rule.copy(
        archiveSince = if (mode == MessagingMode.PAUSED) 0 else rule.archiveSince.takeIf { it > 0 } ?: now,
        enabled = reply,
        enabledAt = if (!reply) 0 else if (sameReply) rule.enabledAt else now,
        requestedReply = instruction,
    )
}

class SecondaryRuleConflictException : IllegalStateException("A rule with this contact name already exists for another Agent or reply instruction")
class SecondaryRuleAmbiguousException : IllegalStateException("Multiple secondary rules have this contact name")

internal fun updateReplyRule(existing: WechatReplyRule?, requested: WechatReplyRule): WechatReplyRule {
    if (existing == null) return requested.copy(enabled = false, enabledAt = 0, archiveSince = 0)
    require(existing.id == requested.id && existing.route == requested.route &&
        existing.shortcutId == requested.shortcutId && existing.personKey == requested.personKey &&
        existing.appPackage == requested.appPackage && existing.secondaryWechatId == requested.secondaryWechatId &&
        existing.requestedReply == requested.requestedReply)
    val sameAgent = existing.agentId == requested.agentId
    return requested.copy(enabled = existing.enabled && sameAgent, enabledAt = if (sameAgent) existing.enabledAt else 0,
        archiveSince = if (sameAgent) existing.archiveSince else 0,
        secondaryConsentGranted = sameAgent && existing.secondaryConsentGranted)
}

internal fun enableReplyRule(rule: WechatReplyRule, enabled: Boolean, now: Long): WechatReplyRule = when {
    !enabled -> rule.copy(enabled = false, enabledAt = 0, secondaryConsentGranted = false)
    rule.isSecondary && !rule.secondaryConsentGranted -> rule.copy(enabled = false, enabledAt = 0)
    !rule.isBound -> rule.copy(enabled = false, enabledAt = 0)
    rule.enabled -> rule
    else -> rule.copy(enabled = true, enabledAt = now)
}

@Singleton
class WechatReplyRuleRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val gson: Gson,
) {
    private val key = stringPreferencesKey("rules")
    private val type = object : TypeToken<List<WechatReplyRule>>() {}.type
    private val mutationLock = Mutex()

    val rules: Flow<List<WechatReplyRule>> = context.wechatReplyDataStore.data.map { read(it) }
    private val newlyEnabled = MutableSharedFlow<WechatReplyRule>(extraBufferCapacity = 16)
    internal val secondaryEnables = newlyEnabled.asSharedFlow()

    suspend fun upsert(rule: WechatReplyRule) = mutationLock.withLock {
        require(rule.id.isNotBlank() && (rule.isBound || (rule.isSecondary && rule.secondaryWechatId == null)))
        require(rule.agentId.isNotBlank() && rule.displayName.isNotBlank())
        require(rule.shortcutId.length <= 512 && rule.personKey.length <= 512 && rule.displayName.length <= 200)
        context.wechatReplyDataStore.edit { prefs ->
            val current = read(prefs)
            require(current.none { !rule.isSecondary && it.id != rule.id && it.matchesConversation(rule.appPackage, rule.shortcutId, rule.personKey) }) {
                "Conversation is already bound"
            }
            val existing = current.firstOrNull { it.id == rule.id }
            require(!rule.isSecondary || existing != null) { "Use the secondary draft and verification flow" }
            val updated = updateReplyRule(existing, rule)
            val next = if (existing != null) current.map { if (it.id == rule.id) updated else it }
                else current + updated
            prefs[key] = gson.toJson(next)
        }
    }

    /** Creates a disabled draft; a name supplied by a model is never a verified identity. */
    suspend fun createSecondaryDraft(name: String, agentId: String, reply: String?): WechatReplyRule = mutationLock.withLock {
        require(name.isNotBlank() && name.length <= 200 && agentId.isNotBlank() && agentId.length <= 512)
        require(reply == null || (reply.isNotBlank() && reply.length <= 2_000))
        var result: WechatReplyRule? = null
        context.wechatReplyDataStore.edit { prefs ->
            val current = read(prefs)
            val matches = current.filter { it.isSecondary && it.displayName == name }
            if (matches.size > 1) throw SecondaryRuleAmbiguousException()
            val existing = matches.singleOrNull()
            if (existing != null && (existing.agentId != agentId || existing.requestedReply != reply)) throw SecondaryRuleConflictException()
            result = existing ?: WechatReplyRule(shortcutId = "", personKey = "", displayName = name,
                agentId = agentId, route = SECONDARY_DISPLAY_ROUTE, requestedReply = reply)
            if (existing == null) prefs[key] = gson.toJson(current + requireNotNull(result))
        }
        requireNotNull(result)
    }

    /** Only the device identity-verification flow may call this after explicit user confirmation. */
    internal suspend fun bindSecondaryVerified(expected: WechatReplyRule, wechatId: String): WechatReplyRule = mutationLock.withLock {
        require(wechatId.isNotBlank() && wechatId.length <= 512 && wechatId == wechatId.trim())
        var result: WechatReplyRule? = null
        context.wechatReplyDataStore.edit { prefs ->
            val current = read(prefs)
            val rule = current.singleOrNull { it.id == expected.id && it.isSecondary } ?: error("Secondary rule not found")
            require(rule == expected && !rule.enabled && rule.secondaryWechatId == null) { "Secondary rule changed" }
            require(rule.secondaryWechatId == null || rule.secondaryWechatId == wechatId) { "Identity already bound" }
            require(current.none { it.id != rule.id && it.isSecondary && it.secondaryWechatId == wechatId }) {
                "Conversation is already bound"
            }
            result = rule.copy(secondaryWechatId = wechatId, enabled = false, enabledAt = 0)
            prefs[key] = gson.toJson(current.map { if (it.id == rule.id) requireNotNull(result) else it })
        }
        requireNotNull(result)
    }

    /** Only the local settings confirmation may activate this route. */
    internal suspend fun setSecondaryEnabled(expected: WechatReplyRule, enabled: Boolean) = mutationLock.withLock {
        var enabledRule: WechatReplyRule? = null
        context.wechatReplyDataStore.edit { prefs ->
            val current = read(prefs)
            val rule = current.single { it.id == expected.id }
            require(rule == expected && rule.isSecondary && rule.isBound && rule.appPackage == WeChatNotificationParser.PACKAGE_NAME)
            val next = enableReplyRule(rule.copy(secondaryConsentGranted = enabled), enabled, System.currentTimeMillis())
            prefs[key] = gson.toJson(current.map { if (it.id == next.id) next else it })
            if (next.enabled && !rule.enabled) enabledRule = next
        }
        // An enable is a one-time local action. Persisted rules are not replayed on reconnect.
        enabledRule?.let { newlyEnabled.tryEmit(it) }
        Unit
    }

    internal suspend fun withExactEnabledSecondaryRule(expected: WechatReplyRule, action: () -> Unit): Boolean =
        mutationLock.withLock {
            val current = rules.first().singleOrNull { it.id == expected.id } ?: return@withLock false
            if (current != expected || !current.isSecondary || !current.isBound || !current.enabled ||
                !current.secondaryConsentGranted || current.enabledAt <= 0) return@withLock false
            action()
            true
        }

    suspend fun configureMessaging(id: String, agentId: String, mode: MessagingMode, instruction: String?) = mutationLock.withLock {
        context.wechatReplyDataStore.edit { prefs ->
            val current = read(prefs)
            val rule = current.single { it.id == id && it.agentId == agentId }
            val updated = configureMessagingRule(rule, mode, instruction, System.currentTimeMillis())
            prefs[key] = gson.toJson(current.map { if (it.id == updated.id) updated else it })
        }
    }

    internal suspend fun withArchiveRule(expected: WechatReplyRule, block: suspend (WechatReplyRule) -> Unit): Boolean = mutationLock.withLock {
        val rule = rules.first().singleOrNull { it.id == expected.id } ?: return@withLock false
        if (rule.agentId != expected.agentId || rule.archiveSince <= 0 || rule.archiveSince != expected.archiveSince) {
            return@withLock false
        }
        block(rule)
        true
    }

    suspend fun delete(id: String) = mutationLock.withLock {
        context.wechatReplyDataStore.edit { prefs ->
            prefs[key] = gson.toJson(read(prefs).filterNot { it.id == id })
        }
    }

    suspend fun withEnabledRule(id: String, agentId: String, enabledAt: Long, block: () -> Unit): Boolean = mutationLock.withLock {
        val rule = rules.first().firstOrNull { it.id == id } ?: return@withLock false
        if (!rule.enabled || rule.agentId != agentId || rule.enabledAt != enabledAt || enabledAt <= 0) return@withLock false
        block()
        true
    }

    private fun read(prefs: Preferences): List<WechatReplyRule> {
        val json = prefs[key] ?: return emptyList()
        return runCatching {
            gson.fromJson<List<WechatReplyRule>>(json, type).orEmpty()
                .filter { it.id.isNotBlank() && it.agentId.isNotBlank() && it.displayName.isNotBlank() &&
                    (it.isBound || (it.isSecondary && it.secondaryWechatId == null)) }
                .map {
                    if (it.enabled && (it.enabledAt <= 0 || !it.isBound || (it.isSecondary && !it.secondaryConsentGranted))) {
                        it.copy(enabled = false, enabledAt = 0, secondaryConsentGranted = false)
                    } else it
                }
        }.getOrDefault(emptyList())
    }
}

data class WechatReplyCandidate(
    val shortcutId: String,
    val personKey: String,
    val displayName: String,
    val packageName: String = WeChatNotificationParser.PACKAGE_NAME,
    val canReply: Boolean = true,
)

/** Session candidates are kept only in memory and contain no notification text or reply action. */
@Singleton
class WechatReplyCandidates @Inject constructor() {
    private val mutable = MutableStateFlow<List<WechatReplyCandidate>>(emptyList())
    val candidates: StateFlow<List<WechatReplyCandidate>> = mutable.asStateFlow()

    @Synchronized
    fun observe(shortcutId: String, personKey: String, displayName: String, packageName: String, canReply: Boolean) {
        if (shortcutId.isBlank() || personKey.isBlank() || displayName.isBlank() ||
            shortcutId.length > 512 || personKey.length > 512 || displayName.length > 200) return
        val candidate = WechatReplyCandidate(shortcutId, personKey, displayName, packageName, canReply)
        mutable.value = (listOf(candidate) + mutable.value.filterNot {
            it.packageName == packageName && it.shortcutId == shortcutId && it.personKey == personKey
        }).take(100)
    }

    @Synchronized fun clear() { mutable.value = emptyList() }
}

enum class WechatReplyRuntimeState { IDLE, PROCESSING, SUBMITTED, MODEL_TIMEOUT, FAILED, UNCERTAIN }

/** Compatibility of the most recently observed WeChat notification, without message or identity data. */
enum class WechatNotificationCompatibility {
    NO_NOTIFICATION, SUPPORTED, UNSUPPORTED_FORMAT, MISSING_IDENTITY, NO_REPLY_ACTION, AMBIGUOUS_MESSAGE
}

internal sealed class SecondaryWechatDiagnosticState {
    data object NotObserved : SecondaryWechatDiagnosticState()
    data object Unavailable : SecondaryWechatDiagnosticState()
    data class Observed(val diagnostic: SecondaryWechatNotificationDiagnostic) : SecondaryWechatDiagnosticState()
}

@Singleton
class WechatReplyStatus @Inject constructor() {
    private val mutable = MutableStateFlow(WechatReplyRuntimeState.IDLE)
    val state: StateFlow<WechatReplyRuntimeState> = mutable.asStateFlow()
    private val mutablePackageCompatibility = MutableStateFlow<Map<String, WechatNotificationCompatibility>>(emptyMap())
    val packageCompatibility = mutablePackageCompatibility.asStateFlow()
    fun updatePackage(packageName: String, value: WechatNotificationCompatibility) {
        mutablePackageCompatibility.value = (mutablePackageCompatibility.value - packageName + (packageName to value))
            .entries.toList().takeLast(100).associate { it.key to it.value }
    }
    fun clearPackages() { mutablePackageCompatibility.value = emptyMap() }

    private val mutableCompatibility = MutableStateFlow(WechatNotificationCompatibility.NO_NOTIFICATION)
    val compatibility: StateFlow<WechatNotificationCompatibility> = mutableCompatibility.asStateFlow()
    private val mutableSecondaryDiagnostic = MutableStateFlow<SecondaryWechatDiagnosticState>(SecondaryWechatDiagnosticState.NotObserved)
    internal val secondaryDiagnostic: StateFlow<SecondaryWechatDiagnosticState> = mutableSecondaryDiagnostic.asStateFlow()
    private var secondaryDiagnosticKey: String? = null
    fun set(state: WechatReplyRuntimeState) { mutable.value = state }
    fun setCompatibility(value: WechatNotificationCompatibility) { mutableCompatibility.value = value }
    @Synchronized internal fun observeSecondaryDiagnostic(key: String, value: SecondaryWechatDiagnosticState) {
        secondaryDiagnosticKey = key
        mutableSecondaryDiagnostic.value = value
    }
    @Synchronized internal fun removeSecondaryDiagnostic(key: String) {
        if (secondaryDiagnosticKey == key) clearSecondaryDiagnostic()
    }
    @Synchronized internal fun clearSecondaryDiagnostic() {
        secondaryDiagnosticKey = null
        mutableSecondaryDiagnostic.value = SecondaryWechatDiagnosticState.NotObserved
    }
}
