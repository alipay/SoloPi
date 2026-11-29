package com.alipay.pi.service.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.os.Build
import android.os.Process
import android.service.notification.StatusBarNotification
import com.alipay.pi.wechat.WechatNotificationCompatibility
import java.security.MessageDigest

/** A transient reply target. Only explicitly enrolled conversations may archive verified text. */
class WeChatReplyCandidate internal constructor(
    val notificationKey: String,
    val shortcutId: String,
    /** Namespaced as `key:` or `uri:` so unlike identity forms cannot collide. */
    val personKey: String,
    val senderDisplayName: String,
    val messageTimestamp: Long,
    val messageFingerprint: String,
    val text: String,
    val replyIntent: PendingIntent,
    val remoteInput: RemoteInput,
    val packageName: String = WeChatNotificationParser.PACKAGE_NAME,
) {
    override fun toString(): String = "WeChatReplyCandidate(redacted)"
}

/** Metadata safe to pass to a picker. Does not retain message content or reply capabilities. */
data class WeChatCandidateIdentity(
    val notificationKey: String,
    val shortcutId: String,
    val personKey: String,
    val senderDisplayName: String
)

fun WeChatReplyCandidate.identity(): WeChatCandidateIdentity = WeChatCandidateIdentity(
    notificationKey, shortcutId, personKey, senderDisplayName
)

object WeChatNotificationParser {
    const val PACKAGE_NAME = "com.tencent.mm"

    /** Unsupported or ambiguous notifications are intentionally ignored. */
    fun parse(sbn: StatusBarNotification): WeChatReplyCandidate? = inspect(sbn).candidate

    internal fun inspect(sbn: StatusBarNotification): WeChatNotificationInspection {
        if (sbn.packageName != PACKAGE_NAME) return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        return inspectMessaging(sbn)
    }

    internal fun inspectMessaging(sbn: StatusBarNotification): WeChatNotificationInspection {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || sbn.user != Process.myUserHandle()) {
            return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        }
        return runCatching { parseApi28(sbn) }
            .getOrElse { rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT) }
    }

    @Suppress("DEPRECATION")
    private fun parseApi28(sbn: StatusBarNotification): WeChatNotificationInspection {
        val notification = sbn.notification ?: return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        val extras = notification.extras ?: return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        if (extras.getString(Notification.EXTRA_TEMPLATE) != "android.app.Notification\$MessagingStyle") return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        if (!extras.containsKey(Notification.EXTRA_IS_GROUP_CONVERSATION) ||
            extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)) return rejected(WechatNotificationCompatibility.UNSUPPORTED_FORMAT)
        val shortcut = notification.shortcutId?.takeIf { it.isNotBlank() } ?: return rejected(WechatNotificationCompatibility.MISSING_IDENTITY)
        val user = extras.getParcelable<Person>(Notification.EXTRA_MESSAGING_PERSON) ?: return rejected(WechatNotificationCompatibility.MISSING_IDENTITY)
        val bundles = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return rejected(WechatNotificationCompatibility.AMBIGUOUS_MESSAGE)
        val messages = Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles)
        if (messages.isEmpty()) return rejected(WechatNotificationCompatibility.AMBIGUOUS_MESSAGE)

        val eligibleActions = notification.actions.orEmpty().mapNotNull { action ->
            if (action.semanticAction != Notification.Action.SEMANTIC_ACTION_REPLY) return@mapNotNull null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && action.isAuthenticationRequired) return@mapNotNull null
            val pending = action.actionIntent ?: return@mapNotNull null
            if (pending.creatorPackage != sbn.packageName || pending.creatorUserHandle != sbn.user ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && pending.isImmutable)) return@mapNotNull null
            val inputs = action.remoteInputs.orEmpty().filter { it.allowFreeFormInput && it.resultKey.isNotBlank() }
            if (inputs.size != 1 || action.remoteInputs.orEmpty().size != 1 || !action.dataOnlyRemoteInputs.isNullOrEmpty()) return@mapNotNull null
            pending to inputs.single()
        }

        val snapshot = MessageSnapshot(
            notificationKey = sbn.key,
            shortcutId = shortcut,
            isGroup = false,
            self = user.asIdentity(),
            messages = messages.map { message ->
                IncomingMessage(
                    person = message.senderPerson?.asIdentity(),
                    text = message.text?.toString(),
                    timestamp = message.timestamp,
                    isAttachment = message.dataUri != null || message.dataMimeType != null
                )
            }
        )
        val conversation = WeChatMessageSelection.conversation(snapshot)
        val (pending, remoteInput) = eligibleActions.singleOrNull()
            ?: return WeChatNotificationInspection(WechatNotificationCompatibility.NO_REPLY_ACTION, null, conversation)
        val selected = WeChatMessageSelection.select(snapshot)
            ?: return WeChatNotificationInspection(WechatNotificationCompatibility.AMBIGUOUS_MESSAGE, null, conversation, true)
        val candidate = WeChatReplyCandidate(
            notificationKey = sbn.key,
            shortcutId = shortcut,
            personKey = selected.personKey,
            senderDisplayName = selected.senderDisplayName,
            messageTimestamp = selected.timestamp,
            messageFingerprint = selected.fingerprint,
            text = selected.text,
            replyIntent = pending,
            remoteInput = remoteInput,
            packageName = sbn.packageName,
        )
        return WeChatNotificationInspection(WechatNotificationCompatibility.SUPPORTED, candidate, conversation, true)
    }

    private fun rejected(reason: WechatNotificationCompatibility) = WeChatNotificationInspection(reason, null)

    private fun Person.asIdentity() = PersonIdentity(key, uri, name?.toString())
}

internal class WeChatNotificationInspection(
    val compatibility: WechatNotificationCompatibility,
    val candidate: WeChatReplyCandidate?,
    val conversation: ObservedMessagingConversation? = null,
    val hasReplyAction: Boolean = false,
) {
    override fun toString() = "WeChatNotificationInspection($compatibility)"
}

internal data class PersonIdentity(val key: String?, val uri: String?, val name: String?) {
    fun stableId(): String? = key?.takeIf(String::isNotBlank)?.let { "key:$it" }
        ?: uri?.takeIf(String::isNotBlank)?.let { "uri:$it" }

    fun sameAs(other: PersonIdentity): Boolean {
        if (!comparableTo(other)) return false
        if (!key.isNullOrBlank() && !other.key.isNullOrBlank() && key != other.key) return false
        if (!uri.isNullOrBlank() && !other.uri.isNullOrBlank() && uri != other.uri) return false
        return true
    }

    fun comparableTo(other: PersonIdentity): Boolean =
        (!key.isNullOrBlank() && !other.key.isNullOrBlank()) || (!uri.isNullOrBlank() && !other.uri.isNullOrBlank())

    fun conflictsWith(other: PersonIdentity): Boolean {
        if (key.isNullOrBlank() || other.key.isNullOrBlank() || uri.isNullOrBlank() || other.uri.isNullOrBlank()) return false
        return (key == other.key) != (uri == other.uri)
    }
}

internal class IncomingMessage(
    val person: PersonIdentity?,
    val text: String?,
    val timestamp: Long,
    val isAttachment: Boolean = false
) {
    override fun toString() = "IncomingMessage(redacted)"
}

internal class MessageSnapshot(
    val notificationKey: String,
    val shortcutId: String,
    val isGroup: Boolean,
    val self: PersonIdentity?,
    val messages: List<IncomingMessage>
)

internal class SelectedMessage(
    val personKey: String,
    val senderDisplayName: String,
    val text: String,
    val timestamp: Long,
    val fingerprint: String
) {
    override fun toString() = "SelectedMessage(redacted)"
}

internal class ObservedMessagingConversation(
    val shortcutId: String,
    val personKey: String,
    val displayName: String,
    val messages: List<ObservedMessagingText>,
) {
    override fun toString() = "ObservedMessagingConversation(redacted)"
}

internal class ObservedMessagingText(val timestamp: Long, val text: String, val incoming: Boolean) {
    override fun toString() = "ObservedMessagingText(redacted)"
}

/** Pure selection logic shared with JVM tests. */
internal object WeChatMessageSelection {
    fun conversation(snapshot: MessageSnapshot): ObservedMessagingConversation? {
        if (snapshot.isGroup || snapshot.shortcutId.isBlank() || snapshot.shortcutId.length > 512) return null
        val self = snapshot.self ?: return null
        if (self.stableId() == null) return null
        val peers = snapshot.messages.mapNotNull { it.person }.filterNot { it.sameAs(self) }
        val peer = peers.lastOrNull() ?: return null
        if (peers.any { !it.comparableTo(self) || it.conflictsWith(self) || !it.sameAs(peer) || it.conflictsWith(peer) }) return null
        val personKey = peer.stableId()?.takeIf { it.length <= 512 } ?: return null
        val displayName = peer.name?.trim()?.takeIf { it.length in 1..200 } ?: return null
        val messages = snapshot.messages.mapNotNull { message ->
            val text = message.text ?: return@mapNotNull null
            if (message.isAttachment || message.timestamp <= 0 || text.isBlank() || text.length > 8_000) return@mapNotNull null
            ObservedMessagingText(message.timestamp, text, message.person?.sameAs(peer) == true)
        }
        return ObservedMessagingConversation(snapshot.shortcutId, personKey, displayName, messages)
    }

    fun select(snapshot: MessageSnapshot): SelectedMessage? {
        if (snapshot.isGroup || snapshot.notificationKey.isBlank() || snapshot.shortcutId.isBlank()) return null
        val self = snapshot.self ?: return null
        if (self.stableId() == null || snapshot.messages.isEmpty()) return null
        val latestTime = snapshot.messages.maxOf { it.timestamp }
        if (latestTime <= 0) return null
        val latest = snapshot.messages.filter { it.timestamp == latestTime }.singleOrNull() ?: return null
        val sender = latest.person ?: return null
        if (sender.stableId() == null || !sender.comparableTo(self) || sender.conflictsWith(self) || sender.sameAs(self)) return null
        val senderName = sender.name?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val identity = sender.stableId() ?: return null
        val text = latest.text?.takeIf { it.isNotBlank() && it.length <= 8_000 } ?: return null
        if (latest.isAttachment) return null

        // Every non-self sender must resolve to the same contact in a one-to-one conversation.
        if (snapshot.messages.any { message ->
                val person = message.person
                person != null && (!person.comparableTo(self) || person.conflictsWith(self) ||
                    (!person.sameAs(self) && (!person.comparableTo(sender) || person.conflictsWith(sender) || !person.sameAs(sender))))
            }) return null
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return SelectedMessage(identity, senderName, text, latest.timestamp, fingerprint)
    }
}
