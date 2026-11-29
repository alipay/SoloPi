package com.alipay.pi.notificationdaily

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Process
import android.service.notification.StatusBarNotification
import dagger.hilt.android.qualifiers.ApplicationContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

internal data class CapturedNotificationPart(val timestamp: Long, val title: String, val text: String, val kind: String)

/** Snapshot extraction occurs on the listener thread; persistence runs separately on IO. */
@Singleton
class DailyNotificationCollector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: DailyNotificationSettingsRepository,
    private val repository: DailyNotificationRepository,
) {
    private val active = DailyNotificationEventTracker()

    internal data class Capture(val packageName: String, val appName: String, val parts: List<DailyNotificationEntity>)

    @Synchronized
    internal fun snapshot(sbn: StatusBarNotification): Capture? {
        if (sbn.user != Process.myUserHandle()) return null
        val n = sbn.notification ?: return null
        if (sbn.packageName == context.packageName && n.channelId == DAILY_SUMMARY_CHANNEL) return null
        val extras = n.extras ?: return null
        val title = boundedText(extras.getCharSequence(Notification.EXTRA_TITLE))
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n")
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: lines ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.let(::boundedText).orEmpty()
        val summary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0
        val messages = runCatching { messageParts(n) }.getOrDefault(emptyList())
        val parts = if (messages.isNotEmpty() && !summary) messages else listOf(
            CapturedNotificationPart(sbn.postTime, title, text, if (summary) "group_summary" else "notification")
        )
        val sig = eventHash(parts.flatMap { listOf(it.title, it.text, it.kind, if (it.kind == "message") it.timestamp.toString() else "") })
        if (!active.observe(sbn.key, sig)) return null
        val appName = runCatching {
            val info = context.packageManager.getApplicationInfo(sbn.packageName, 0)
            context.packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(sbn.packageName).take(200)
        val result = parts.map { part ->
            val eventTime = part.timestamp
            val id = eventHash(listOf(sbn.packageName, sbn.key, eventTime.toString(), part.title, part.text, part.kind))
            DailyNotificationEntity(id, sbn.packageName, appName, part.timestamp, part.title, part.text, part.kind)
        }
        return Capture(sbn.packageName, appName, result)
    }

    @Synchronized fun removed(key: String) { active.remove(key) }
    @Synchronized fun clearActive() { active.clear() }

    internal suspend fun save(capture: Capture) {
        val prefs = settings.settings.first()
        if (!prefs.enabled || capture.packageName in prefs.excludedPackages) return
        capture.parts.forEach { repository.insert(it) }
    }

    @Suppress("DEPRECATION")
    private fun messageParts(n: Notification): List<CapturedNotificationPart> {
        val bundles = n.extras?.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
        return Notification.MessagingStyle.Message.getMessagesFromBundleArray(bundles).mapNotNull { message ->
            val body = message.text?.let(::boundedText) ?: return@mapNotNull null
            val sender = if (Build.VERSION.SDK_INT >= 28) message.senderPerson?.name?.toString() else message.sender?.toString()
            val time = message.timestamp.takeIf { it > 0 } ?: return@mapNotNull null
            CapturedNotificationPart(time, boundedText(sender), body, "message")
        }
    }

    companion object {
        const val DAILY_SUMMARY_CHANNEL = "daily_notification_summary"
    }
}

internal class DailyNotificationEventTracker {
    private val entries = mutableMapOf<String, String>()

    fun observe(key: String, fingerprint: String): Boolean {
        if (entries[key] == fingerprint) return false
        entries[key] = fingerprint
        return true
    }

    fun remove(key: String) { entries.remove(key) }
    fun clear() { entries.clear() }
}

private fun boundedText(value: CharSequence?): String {
    val text = value?.toString().orEmpty()
    return if (text.length <= 8_000) text else text.take(8_000) + " [truncated]"
}

internal fun eventHash(parts: List<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    parts.forEach { part ->
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
