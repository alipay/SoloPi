package com.alipay.pi.service.notification

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.app.RemoteInput
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.alipay.pi.agent.AgentTextReplyService
import com.alipay.pi.memory.MessagingArchive
import com.alipay.pi.memory.MessagingRecordKind
import com.alipay.pi.memory.messagingDigest
import com.alipay.pi.wechat.matchesConversation
import com.alipay.pi.wechat.WechatReplyCandidates
import com.alipay.pi.wechat.WechatReplyRuleRepository
import com.alipay.pi.wechat.WechatReplyRule
import com.alipay.pi.wechat.WechatReplyRuntimeState
import com.alipay.pi.wechat.WechatReplyStatus
import com.alipay.pi.wechat.WechatNotificationCompatibility
import com.alipay.pi.wechat.SecondaryWechatDiagnosticState
import com.alipay.pi.notificationdaily.DailyNotificationCollector
import com.alipay.pi.ui.chat.matchWechatReplyContact
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.inject.Inject

/**
 * Notification listener service for reading device notifications.
 *
 * Must be declared in AndroidManifest with BIND_NOTIFICATION_LISTENER_SERVICE permission
 * so that the app appears in the system "Notification access" settings page.
 *
 * Only explicitly bound private conversations are eligible for archiving or automated replies.
 */
@AndroidEntryPoint
class NotificationListenerService : NotificationListenerService() {
    @Inject lateinit var rules: WechatReplyRuleRepository
    @Inject lateinit var candidates: WechatReplyCandidates
    @Inject lateinit var replyGenerator: AgentTextReplyService
    @Inject lateinit var replyStatus: WechatReplyStatus
    @Inject lateinit var dailyCollector: DailyNotificationCollector
    @Inject lateinit var archive: MessagingArchive
    @Inject internal lateinit var secondaryDevice: SecondaryWechatDeviceReply

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class PendingReply(val candidate: WeChatReplyCandidate, val connection: Long, val revision: Long)
    private data class NotificationState(val revision: Long, val shortcutId: String, val personKey: String,
                                         val timestamp: Long, val fingerprint: String, val packageName: String) {
        fun matches(candidate: WeChatReplyCandidate) = packageName == candidate.packageName && shortcutId == candidate.shortcutId && personKey == candidate.personKey &&
            timestamp == candidate.messageTimestamp && fingerprint == candidate.messageFingerprint
    }
    private data class PendingArchive(val packageName: String, val postedAt: Long, val conversation: ObservedMessagingConversation)
    private sealed interface SecondaryWork {
        data class Live(val snapshot: SecondaryWechatNotificationSnapshot) : SecondaryWork
        class Backlog(val rule: WechatReplyRule, val connection: Long) : SecondaryWork
    }
    private val pendingReplies = Channel<PendingReply>(capacity = 32)
    private val pendingArchive = Channel<PendingArchive>(capacity = 128)
    private val pendingSecondary = Channel<SecondaryWork>(capacity = 16)
    private val secondaryTracker = SecondaryWechatNotificationTracker()
    // Listener callbacks and final validation run on the main thread.
    private var connection = 0L
    private var nextRevision = 0L
    private val notificationRevisions = mutableMapOf<String, NotificationState>()
    private var replyWorker: Job? = null
    private var archiveWorker: Job? = null
    private var secondaryWorker: Job? = null
    private var secondaryEnableObserver: Job? = null
    private var secondaryConnection = 0L

    companion object {
        private const val TAG = "NotificationListener"
        private val secondaryHistoryLock = Any()

        /** Whether the service is currently connected */
        @Volatile
        var isConnected: Boolean = false
            private set

        private val _connectionState = MutableStateFlow(false)
        val connectionState = _connectionState.asStateFlow()

        /**
         * Check if notification listener permission is enabled for this app.
         */
        fun isNotificationListenerEnabled(context: Context): Boolean {
            val cn = ComponentName(context, "com.alipay.pi.service.notification.NotificationListenerService")
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            )
            if (enabledListeners.isNullOrBlank()) return false
            return enabledListeners.split(':').any { ComponentName.unflattenFromString(it) == cn }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        AgentNotificationWake.counter.connected()
        connection++
        notificationRevisions.clear()
        replyStatus.setCompatibility(WechatNotificationCompatibility.NO_NOTIFICATION)
        replyStatus.clearSecondaryDiagnostic()
        isConnected = true
        _connectionState.value = true
        replyWorker?.cancel()
        while (pendingReplies.tryReceive().isSuccess) Unit
        replyWorker = serviceScope.launch {
            for (candidate in pendingReplies) processReply(candidate)
        }
        archiveWorker?.cancel()
        while (pendingArchive.tryReceive().isSuccess) Unit
        archiveWorker = serviceScope.launch {
            for (event in pendingArchive) archiveConversation(event)
        }
        secondaryWorker?.cancel()
        secondaryEnableObserver?.cancel()
        while (pendingSecondary.tryReceive().isSuccess) Unit
        secondaryConnection = secondaryTracker.connect()
        val generation = secondaryConnection
        secondaryEnableObserver = serviceScope.launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
            rules.secondaryEnables.collect { rule ->
                if (isConnected && generation == secondaryConnection &&
                    pendingSecondary.trySend(SecondaryWork.Backlog(rule, generation)).isFailure) {
                    Log.i("SecondaryWechatReply", "backlog_stage=queue_full")
                    replyStatus.set(WechatReplyRuntimeState.FAILED)
                }
            }
        }
        secondaryWorker = serviceScope.launch {
            val runner = SecondaryWechatReplyRunner(secondaryRuntime) { stage ->
                Log.i("SecondaryWechatReply", "runner_stage=$stage")
            }
            for (event in pendingSecondary) when (event) {
                is SecondaryWork.Live -> processSecondary(event.snapshot, runner)
                is SecondaryWork.Backlog -> processBacklog(event)
            }
        }
        Log.i(TAG, "Notification listener connected")
        runCatching { activeNotifications.orEmpty() }.getOrDefault(emptyArray())
            .sortedBy { it.postTime }.forEach { inspect(it) }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        AgentNotificationWake.counter.disconnected()
        isConnected = false
        _connectionState.value = false
        connection++
        notificationRevisions.clear()
        replyWorker?.cancel()
        replyWorker = null
        archiveWorker?.cancel()
        archiveWorker = null
        secondaryTracker.disconnect(secondaryConnection)
        secondaryEnableObserver?.cancel()
        secondaryEnableObserver = null
        secondaryWorker?.cancel()
        secondaryWorker = null
        while (pendingSecondary.tryReceive().isSuccess) Unit
        while (pendingArchive.tryReceive().isSuccess) Unit
        while (pendingReplies.tryReceive().isSuccess) Unit
        candidates.clear()
        replyStatus.clearPackages()
        dailyCollector.clearActive()
        replyStatus.setCompatibility(WechatNotificationCompatibility.NO_NOTIFICATION)
        replyStatus.clearSecondaryDiagnostic()
        replyStatus.set(WechatReplyRuntimeState.IDLE)
        Log.i(TAG, "Notification listener disconnected")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        sbn ?: return
        if (!isConnected) return
        AgentNotificationWake.counter.posted(sbn.packageName)
        val dailyCapture = runCatching { dailyCollector.snapshot(sbn) }.getOrNull()
        if (dailyCapture != null) serviceScope.launch { runCatching { dailyCollector.save(dailyCapture) } }
        val inspection = inspect(sbn)
        if (sbn.packageName == WeChatNotificationParser.PACKAGE_NAME) {
            observeSecondaryReply(sbn, inspection.candidate == null)
        }
        inspection.conversation?.let {
            if (!pendingArchive.trySend(PendingArchive(sbn.packageName, sbn.postTime, it)).isSuccess) {
                replyStatus.set(WechatReplyRuntimeState.FAILED)
            }
        }
        val candidate = inspection.candidate ?: run {
            notificationRevisions.remove(sbn.key)
            return
        }
        val previous = notificationRevisions[sbn.key]
        val unchanged = previous?.matches(candidate) == true
        val state = previous?.takeIf { unchanged } ?: NotificationState(
            ++nextRevision, candidate.shortcutId, candidate.personKey, candidate.messageTimestamp, candidate.messageFingerprint, candidate.packageName
        ).also { notificationRevisions[sbn.key] = it }
        if (unchanged) return
        if (!pendingReplies.trySend(PendingReply(candidate, connection, state.revision)).isSuccess) replyStatus.set(WechatReplyRuntimeState.FAILED)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) = handleNotificationRemoved(sbn, false)

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int,
    ) = handleNotificationRemoved(sbn, reason == REASON_APP_CANCEL)

    private fun handleNotificationRemoved(sbn: StatusBarNotification?, canceledByApp: Boolean) {
        sbn ?: return
        dailyCollector.removed(sbn.key)
        notificationRevisions.remove(sbn.key)
        if (sbn.packageName == WeChatNotificationParser.PACKAGE_NAME) {
            replyStatus.removeSecondaryDiagnostic(sbn.key)
            secondaryTracker.removed(secondaryConnection, sbn.key, sbn.postTime,
                canceledByApp && sbn.user == Process.myUserHandle(), SystemClock.elapsedRealtime())
        }
    }

    override fun onDestroy() {
        AgentNotificationWake.counter.disconnected()
        isConnected = false
        _connectionState.value = false
        candidates.clear()
        replyStatus.clearPackages()
        dailyCollector.clearActive()
        replyStatus.setCompatibility(WechatNotificationCompatibility.NO_NOTIFICATION)
        replyStatus.clearSecondaryDiagnostic()
        replyStatus.set(WechatReplyRuntimeState.IDLE)
        replyWorker?.cancel()
        secondaryTracker.disconnect(secondaryConnection)
        secondaryEnableObserver?.cancel()
        secondaryWorker?.cancel()
        pendingReplies.cancel()
        pendingArchive.cancel()
        pendingSecondary.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun inspect(sbn: StatusBarNotification): WeChatNotificationInspection {
        val inspection = WeChatNotificationParser.inspectMessaging(sbn)
        val packageName = sbn.packageName
        replyStatus.updatePackage(packageName, inspection.compatibility)
        if (packageName == WeChatNotificationParser.PACKAGE_NAME) {
            replyStatus.setCompatibility(inspection.compatibility)
            observeSecondaryDiagnostic(sbn)
        }
        inspection.conversation?.let { conversation ->
            candidates.observe(conversation.shortcutId, conversation.personKey, conversation.displayName,
                packageName, inspection.hasReplyAction)
        }
        return inspection
    }

    private suspend fun archiveConversation(event: PendingArchive) {
        try {
            val conversation = event.conversation
            val rule = rules.rules.first().singleOrNull {
                it.archiveSince > 0 && event.postedAt > it.archiveSince &&
                    it.matchesConversation(event.packageName, conversation.shortcutId, conversation.personKey)
            } ?: return
            val records = conversation.messages.filter { it.timestamp > rule.archiveSince &&
                event.postedAt - it.timestamp in 0..120_000L }.sortedBy { it.timestamp }
            if (records.isEmpty()) return
            rules.withArchiveRule(rule) { current ->
                for (message in records) {
                    val kind = if (message.incoming) MessagingRecordKind.INCOMING else MessagingRecordKind.OBSERVED_OUTGOING
                    val id = messagingDigest(event.packageName, conversation.shortcutId, conversation.personKey,
                        message.timestamp.toString(), message.text)
                    archive.record(current, id, message.timestamp, kind, message.text)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(TAG, "Messaging archive write failed: ${error.javaClass.simpleName}")
            replyStatus.set(WechatReplyRuntimeState.FAILED)
        }
    }

    private fun observeSecondaryDiagnostic(sbn: StatusBarNotification) {
        val diagnostic = SecondaryWechatNotificationParser.diagnose(sbn)
        replyStatus.observeSecondaryDiagnostic(sbn.key, diagnostic?.let { SecondaryWechatDiagnosticState.Observed(it) }
            ?: SecondaryWechatDiagnosticState.Unavailable)
    }

    private fun observeSecondaryReply(sbn: StatusBarNotification, eligibleForFallback: Boolean) {
        val snapshot = if (eligibleForFallback) {
            SecondaryWechatNotificationParser.snapshot(sbn, secondaryConnection, 1)
        } else null
        if (snapshot == null) {
            secondaryTracker.invalidate(secondaryConnection, sbn.key)
            return
        }
        val observed = secondaryTracker.observe(secondaryConnection, sbn.key, sbn.postTime, snapshot.signal.textHash,
            secondaryWechatTextHash(snapshot.title))
        if (observed is SecondaryWechatNotificationTracker.Observation.New) {
            pendingSecondary.trySend(SecondaryWork.Live(SecondaryWechatNotificationSnapshot(observed.signal, snapshot.title)))
        }
    }

    private suspend fun processSecondary(event: SecondaryWechatNotificationSnapshot, runner: SecondaryWechatReplyRunner) {
        try {
            if (!secondaryTracker.isCurrent(event.signal)) return
            val rule = secondaryReplyRule(rules.rules.first(), event.title, event.signal.postedAt) ?: return
            replyStatus.set(WechatReplyRuntimeState.PROCESSING)
            val result = runner.process(rule, event.signal, secondaryDevice.driver { signal ->
                withContext(Dispatchers.Main.immediate) {
                    signal != null && isCurrentSecondary(signal) && secondaryTracker.beginOwnedRead(signal, SystemClock.elapsedRealtime())
                }
            })
            Log.i("SecondaryWechatReply", "result=${result.name}")
            withContext(Dispatchers.Main.immediate) {
                if (!isConnected || event.signal.connection != secondaryConnection) return@withContext
                replyStatus.set(when (result) {
                    SecondaryWechatResult.SUBMITTED -> WechatReplyRuntimeState.SUBMITTED
                    SecondaryWechatResult.UNCERTAIN -> WechatReplyRuntimeState.UNCERTAIN
                    SecondaryWechatResult.MODEL_TIMEOUT -> WechatReplyRuntimeState.MODEL_TIMEOUT
                    else -> WechatReplyRuntimeState.FAILED
                })
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            withContext(Dispatchers.Main.immediate) {
                if (isConnected && event.signal.connection == secondaryConnection) replyStatus.set(WechatReplyRuntimeState.FAILED)
            }
        } finally {
            secondaryTracker.endOwnedRead(event.signal)
        }
    }

    private suspend fun processBacklog(work: SecondaryWork.Backlog) {
        val rule = work.rule
        fun connectedToOriginalListener() = isConnected && work.connection == secondaryConnection
        val runtime = object : SecondaryWechatRuntime by secondaryRuntime {
            override suspend fun isRuleCurrent(rule: WechatReplyRule): Boolean = withContext(Dispatchers.Main.immediate) {
                connectedToOriginalListener() && secondaryRuntime.isRuleCurrent(rule)
            }

            override suspend fun submitBacklogIfCurrent(rule: WechatReplyRule, prepared: PreparedWechatReply,
                                                        driver: SecondaryWechatUiDriver): SecondaryWechatSubmit =
                withContext(Dispatchers.Main.immediate) {
                    var result = SecondaryWechatSubmit.CHANGED
                    rules.withExactEnabledSecondaryRule(rule) {
                        if (connectedToOriginalListener() && wechatBacklogEligible(rule, now())) {
                            result = driver.validateAndSubmit(prepared)
                        }
                    }
                    result
                }
        }
        if (!runtime.isRuleCurrent(rule) || !wechatBacklogEligible(rule, runtime.now())) return
        replyStatus.set(WechatReplyRuntimeState.PROCESSING)
        val runner = SecondaryWechatReplyRunner(runtime) { Log.i("SecondaryWechatReply", "backlog_stage=$it") }
        val result = runner.processBacklog(rule, secondaryDevice.driver { runtime.isRuleCurrent(rule) })
        Log.i("SecondaryWechatReply", "backlog_result=${result.name}")
        withContext(Dispatchers.Main.immediate) {
            if (connectedToOriginalListener()) {
                replyStatus.set(when (result) {
                    SecondaryWechatResult.SUBMITTED -> WechatReplyRuntimeState.SUBMITTED
                    SecondaryWechatResult.UNCERTAIN -> WechatReplyRuntimeState.UNCERTAIN
                    SecondaryWechatResult.MODEL_TIMEOUT -> WechatReplyRuntimeState.MODEL_TIMEOUT
                    SecondaryWechatResult.FAILED -> WechatReplyRuntimeState.FAILED
                    else -> WechatReplyRuntimeState.IDLE
                })
            }
        }
    }

    private val secondaryRuntime = object : SecondaryWechatRuntime {
        override fun now() = System.currentTimeMillis()

        override suspend fun isCurrent(signal: SecondaryWechatSignal): Boolean = withContext(Dispatchers.Main.immediate) {
            isCurrentSecondary(signal)
        }

        override suspend fun isRuleCurrent(rule: WechatReplyRule): Boolean = rules.withExactEnabledSecondaryRule(rule) {}

        override suspend fun acceptVerifiedRead(signal: SecondaryWechatSignal): Boolean = withContext(Dispatchers.Main.immediate) {
            secondaryTracker.acceptVerifiedRead(signal, SystemClock.elapsedRealtime())
        }

        override suspend fun claim(rule: WechatReplyRule, signal: SecondaryWechatSignal, message: VerifiedWechatMessage): Boolean =
            synchronized(secondaryHistoryLock) {
                val prefs = getSharedPreferences("wechat_secondary_reply_history", Context.MODE_PRIVATE)
                val next = WechatReplyHistory.claim(prefs.getString("hashes", "").orEmpty(), now(),
                    signal.key, message.wechatId, signal.postedAt, signal.textHash) ?: return@synchronized false
                prefs.edit().putString("hashes", next).commit()
            }

        override suspend fun generate(rule: WechatReplyRule, message: String) =
            replyGenerator.generateForSecondary(rule, message)

        override suspend fun submitIfCurrent(
            rule: WechatReplyRule,
            signal: SecondaryWechatSignal,
            prepared: PreparedWechatReply,
            driver: SecondaryWechatUiDriver,
        ): SecondaryWechatSubmit = withContext(Dispatchers.Main.immediate) {
            var result = SecondaryWechatSubmit.CHANGED
            rules.withExactEnabledSecondaryRule(rule) {
                if (isCurrentSecondary(signal)) result = driver.validateAndSubmit(prepared)
            }
            result
        }
    }

    private fun isCurrentSecondary(signal: SecondaryWechatSignal): Boolean {
        fun changed(stage: String): Boolean {
            Log.i("SecondaryWechatReply", "notification_check=$stage")
            return false
        }
        if (!isConnected || !secondaryTracker.isCurrent(signal) || !isRecent(signal.postedAt)) return changed("state")
        val activeWithKey = runCatching { activeNotifications?.filter { it.key == signal.key } }.getOrNull()
            ?: return changed("unavailable")
        if (activeWithKey.isEmpty()) return secondaryTracker.wasVerifiedAfterRemoval(signal) || changed("absent")
        val active = activeWithKey.singleOrNull() ?: return changed("ambiguous")
        val event = SecondaryWechatNotificationParser.snapshot(active, signal.connection, signal.revision)
            ?: return changed("format")
        val matches = event.signal.postedAt == signal.postedAt && event.signal.textHash == signal.textHash &&
            secondaryWechatTextHash(event.title) == signal.titleHash
        return matches || changed("replaced")
    }

    private suspend fun processReply(pending: PendingReply) {
        val candidate = pending.candidate
        try {
            if (!isRecent(candidate.messageTimestamp) || !isCurrent(pending)) return
            val rule = rules.rules.first().singleOrNull {
                it.enabled && it.enabledAt > 0 && candidate.messageTimestamp > it.enabledAt &&
                    it.matchesConversation(candidate.packageName, candidate.shortcutId, candidate.personKey)
            } ?: return
            if (!claimMessage(candidate)) return
            replyStatus.set(WechatReplyRuntimeState.PROCESSING)
            val reply = replyGenerator.generateForMessaging(rule, candidate.text)
            if (!isRecent(candidate.messageTimestamp)) {
                replyStatus.set(WechatReplyRuntimeState.FAILED)
                return
            }
            var submittedAt: Long? = null
            withContext(Dispatchers.Main.immediate) {
                val permitted = rules.withEnabledRule(rule.id, rule.agentId, rule.enabledAt) {
                    val current = currentCandidate(pending)
                    if (current == null || !isRecent(candidate.messageTimestamp)) {
                        if (isConnected) replyStatus.set(WechatReplyRuntimeState.FAILED)
                    } else {
                        val result = Bundle().apply { putCharSequence(current.remoteInput.resultKey, reply) }
                        val intent = Intent()
                        RemoteInput.addResultsToIntent(arrayOf(current.remoteInput), intent, result)
                        try {
                            current.replyIntent.send(this@NotificationListenerService, 0, intent)
                            submittedAt = System.currentTimeMillis()
                            replyStatus.set(WechatReplyRuntimeState.SUBMITTED)
                        } catch (_: Exception) {
                            replyStatus.set(WechatReplyRuntimeState.UNCERTAIN)
                        }
                    }
                }
                if (!permitted && isConnected) replyStatus.set(WechatReplyRuntimeState.FAILED)
            }
            submittedAt?.let { timestamp ->
                if (rule.archiveSince > 0 && candidate.messageTimestamp > rule.archiveSince) {
                    withContext(NonCancellable) {
                        try {
                            archive.record(rule, messagingDigest(candidate.shortcutId, candidate.personKey,
                                candidate.messageTimestamp.toString(), candidate.messageFingerprint), timestamp,
                                MessagingRecordKind.REPLY_SUBMITTED, reply)
                        } catch (error: Exception) {
                            Log.w(TAG, "Submitted messaging reply could not be archived: ${error.javaClass.simpleName}")
                        }
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            withContext(Dispatchers.Main.immediate) {
                if (isConnected && connection == pending.connection) replyStatus.set(WechatReplyRuntimeState.FAILED)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Messaging reply processing failed: ${error.javaClass.simpleName}")
            withContext(Dispatchers.Main.immediate) {
                if (isConnected && connection == pending.connection) replyStatus.set(WechatReplyRuntimeState.FAILED)
            }
        }
    }

    private suspend fun isCurrent(pending: PendingReply): Boolean = withContext(Dispatchers.Main.immediate) {
        currentCandidate(pending) != null
    }

    private fun currentCandidate(pending: PendingReply): WeChatReplyCandidate? {
        val candidate = pending.candidate
        if (!WechatReplyHistory.isCurrent(isConnected, connection, pending.connection,
                notificationRevisions[candidate.notificationKey]?.revision, pending.revision)) return null
        val current = activeNotifications.orEmpty().firstOrNull { it.key == candidate.notificationKey }
            ?.let { WeChatNotificationParser.inspectMessaging(it).candidate } ?: return null
        return current.takeIf {
            it.packageName == candidate.packageName && it.shortcutId == candidate.shortcutId && it.personKey == candidate.personKey &&
                it.messageTimestamp == candidate.messageTimestamp && it.messageFingerprint == candidate.messageFingerprint
        }
    }

    private fun isRecent(timestamp: Long): Boolean {
        val age = System.currentTimeMillis() - timestamp
        return age in 0..120_000L
    }

    /** Records a hash before processing; uncertain sends are never retried automatically. */
    private fun claimMessage(candidate: WeChatReplyCandidate): Boolean {
        val prefs = getSharedPreferences("wechat_reply_history", Context.MODE_PRIVATE)
        val next = WechatReplyHistory.claim(prefs.getString("hashes", "").orEmpty(), System.currentTimeMillis(),
            candidate.shortcutId, candidate.personKey, candidate.messageTimestamp, candidate.messageFingerprint,
            candidate.packageName) ?: return false
        return prefs.edit().putString("hashes", next).commit()
    }
}

internal fun secondaryReplyRule(rules: List<WechatReplyRule>, title: String, postedAt: Long): WechatReplyRule? {
    val eligible = rules.filter {
        it.isSecondary && it.isBound && it.secondaryConsentGranted && it.enabled && it.enabledAt in 1 until postedAt &&
            it.appPackage == WeChatNotificationParser.PACKAGE_NAME
    }
    return matchWechatReplyContact(eligible, title, WechatReplyRule::displayName)
}

internal object WechatReplyHistory {
    fun isCurrent(connected: Boolean, currentConnection: Long, expectedConnection: Long,
                  currentRevision: Long?, expectedRevision: Long): Boolean =
        connected && currentConnection == expectedConnection && currentRevision == expectedRevision

    /** Fail closed when the recent history is full. Notification keys do not identify messages. */
    fun claim(encoded: String, now: Long, shortcut: String, person: String, timestamp: Long, fingerprint: String, appPackage: String = WeChatNotificationParser.PACKAGE_NAME): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        val parts = listOf(shortcut, person, timestamp.toString(), fingerprint)
        val namespace = if (appPackage == WeChatNotificationParser.PACKAGE_NAME) emptyList() else listOf(appPackage)
        (namespace + parts).forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        val history = encoded.split(',').mapNotNull { entry ->
            val separator = entry.indexOf(':')
            val time = if (separator > 0) entry.substring(0, separator).toLongOrNull() else null
            if (time != null && (time > now || now - time <= 120_000L)) time to entry.substring(separator + 1) else null
        }
        if (history.any { it.second == hash } || history.size >= 512) return null
        return (history + (now to hash)).joinToString(",") { "${it.first}:${it.second}" }
    }
}
