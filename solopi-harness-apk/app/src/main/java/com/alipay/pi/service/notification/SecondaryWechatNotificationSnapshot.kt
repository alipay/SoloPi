package com.alipay.pi.service.notification

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.service.notification.StatusBarNotification

/** Transient trigger only; it does not establish the destination or the sender's identity. */
internal class SecondaryWechatNotificationSnapshot(
    val signal: SecondaryWechatSignal,
    /** A transient routing hint. Identity is established independently on the owned display. */
    val title: String,
) {
    override fun toString(): String = "SecondaryWechatNotificationSnapshot(redacted)"
}

/** A lossy Android notification is not assumed to describe a private or unique conversation. */
internal object SecondaryWechatNotificationParser {
    fun snapshot(sbn: StatusBarNotification, connection: Long, revision: Long): SecondaryWechatNotificationSnapshot? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            val title = sbn.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
                ?.takeIf { it.length in 1..200 && it.none(Char::isISOControl) } ?: return null
            val text = SecondaryWechatNotificationSelection.select(fields(sbn, connection, revision)) ?: return null
            SecondaryWechatNotificationSnapshot(text, title)
        }.getOrNull()
    }

    /** Only fixed categories survive this call; no notification content or identity is retained. */
    fun diagnose(sbn: StatusBarNotification): SecondaryWechatNotificationDiagnostic? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return runCatching {
            val fields = fields(sbn, 1, 1)
            SecondaryWechatNotificationDiagnostic.from(fields)
        }.getOrNull()
    }

    private fun fields(sbn: StatusBarNotification, connection: Long, revision: Long): SecondaryWechatNotificationFields {
        val notification = requireNotNull(sbn.notification)
        val extras = requireNotNull(notification.extras)
        val intent = notification.contentIntent
        return SecondaryWechatNotificationFields(
            packageName = sbn.packageName,
            currentUser = sbn.user == Process.myUserHandle(),
            intentCreatorPackage = intent?.creatorPackage,
            intentCreatorCurrentUser = intent?.creatorUserHandle == Process.myUserHandle(),
            intentIsActivity = intent?.isActivity == true,
            key = sbn.key,
            postedAt = sbn.postTime,
            now = System.currentTimeMillis(),
            connection = connection,
            revision = revision,
            groupSummary = notification.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            grouped = !notification.group.isNullOrBlank(),
            groupConversation = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false),
            count = notification.number,
            template = extras.getString(Notification.EXTRA_TEMPLATE),
            hasMessages = extras.containsKey(Notification.EXTRA_MESSAGES),
            hasLines = extras.containsKey(Notification.EXTRA_TEXT_LINES),
            hasSummary = !extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT).isNullOrBlank(),
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            hasContentIntent = intent != null,
            historicMessagesForm = historyForm(extras, Notification.EXTRA_HISTORIC_MESSAGES) { it is Bundle },
            remoteInputHistoryForm = historyForm(extras, Notification.EXTRA_REMOTE_INPUT_HISTORY) { it is CharSequence },
        )
    }
}

/** These categories do not establish a sender, private chat, or launch destination. */
internal data class SecondaryWechatNotificationDiagnostic(
    val currentUser: Boolean,
    val contentIntentPresent: Boolean,
    val intentCreatorWechat: Boolean,
    val intentCreatorCurrentUser: Boolean,
    val intentActivity: Boolean,
    val grouped: Boolean,
    val messageArray: Boolean,
    val history: Boolean,
    val textLines: Boolean,
    val summary: Boolean,
    val multipleCount: Boolean,
    val textForm: TextForm,
    val bigTextForm: BigTextForm,
    val templateForm: TemplateForm,
    val recent: Boolean,
    val preliminaryEligible: Boolean,
    val historicMessagesForm: HistoryForm = HistoryForm.UNAVAILABLE,
    val remoteInputHistoryForm: HistoryForm = HistoryForm.UNAVAILABLE,
    val numberForm: NumberForm = NumberForm.ZERO,
) {
    enum class TextForm { MISSING, BLANK, TOO_LONG, MULTILINE, SINGLE_LINE }
    enum class BigTextForm { MISSING, SAME, DIFFERENT }
    enum class TemplateForm { DEFAULT, BIG_TEXT, OTHER }
    enum class HistoryForm { ABSENT, NULL, EMPTY, SINGLE, MULTIPLE, OVERSIZED, INVALID, UNAVAILABLE }
    enum class NumberForm { NEGATIVE, ZERO, ONE, MULTIPLE }

    companion object {
        fun from(fields: SecondaryWechatNotificationFields): SecondaryWechatNotificationDiagnostic {
            val text = fields.text
            val textForm = when {
                text == null -> TextForm.MISSING
                text.isBlank() -> TextForm.BLANK
                text.length > 4_000 -> TextForm.TOO_LONG
                '\n' in text || '\r' in text -> TextForm.MULTILINE
                else -> TextForm.SINGLE_LINE
            }
            return SecondaryWechatNotificationDiagnostic(
                currentUser = fields.currentUser,
                contentIntentPresent = fields.hasContentIntent,
                intentCreatorWechat = fields.intentCreatorPackage == WeChatNotificationParser.PACKAGE_NAME,
                intentCreatorCurrentUser = fields.intentCreatorCurrentUser,
                intentActivity = fields.intentIsActivity,
                grouped = fields.groupSummary || fields.grouped || fields.groupConversation,
                messageArray = fields.hasMessages,
                history = fields.hasHistory,
                textLines = fields.hasLines,
                summary = fields.hasSummary,
                multipleCount = fields.count < 0 || fields.count > 1,
                textForm = textForm,
                bigTextForm = when { fields.bigText == null -> BigTextForm.MISSING; fields.bigText == text -> BigTextForm.SAME; else -> BigTextForm.DIFFERENT },
                templateForm = when { fields.template.isNullOrBlank() -> TemplateForm.DEFAULT; fields.template == SecondaryWechatNotificationSelection.BIG_TEXT_TEMPLATE -> TemplateForm.BIG_TEXT; else -> TemplateForm.OTHER },
                recent = fields.postedAt > 0 && fields.now >= fields.postedAt && fields.now - fields.postedAt <= SecondaryWechatNotificationSelection.MAX_AGE_MS,
                preliminaryEligible = SecondaryWechatNotificationSelection.eligible(fields),
                historicMessagesForm = fields.historicMessagesForm,
                remoteInputHistoryForm = fields.remoteInputHistoryForm,
                numberForm = when { fields.count < 0 -> NumberForm.NEGATIVE; fields.count == 0 -> NumberForm.ZERO; fields.count == 1 -> NumberForm.ONE; else -> NumberForm.MULTIPLE },
            )
        }
    }
}

/** No raw notification contents are retained by the selected signal. */
internal class SecondaryWechatNotificationFields(
    val packageName: String,
    val currentUser: Boolean,
    val intentCreatorPackage: String?,
    val intentCreatorCurrentUser: Boolean,
    val intentIsActivity: Boolean,
    val key: String,
    val postedAt: Long,
    val now: Long,
    val connection: Long,
    val revision: Long,
    val groupSummary: Boolean,
    val grouped: Boolean,
    val groupConversation: Boolean,
    val count: Int,
    val template: String?,
    val hasMessages: Boolean,
    val hasLines: Boolean,
    val hasSummary: Boolean,
    val text: String?,
    val bigText: String?,
    val hasContentIntent: Boolean = true,
    val historicMessagesForm: SecondaryWechatNotificationDiagnostic.HistoryForm,
    val remoteInputHistoryForm: SecondaryWechatNotificationDiagnostic.HistoryForm,
) {
    val hasHistory: Boolean get() = historicMessagesForm.blocksSingleMessage || remoteInputHistoryForm.blocksSingleMessage

    override fun toString(): String = "SecondaryWechatNotificationFields(redacted)"
}

private val SecondaryWechatNotificationDiagnostic.HistoryForm.blocksSingleMessage: Boolean
    get() = when (this) {
        SecondaryWechatNotificationDiagnostic.HistoryForm.ABSENT,
        SecondaryWechatNotificationDiagnostic.HistoryForm.NULL,
        SecondaryWechatNotificationDiagnostic.HistoryForm.EMPTY -> false
        else -> true
    }

@Suppress("DEPRECATION")
private fun historyForm(extras: Bundle, key: String, itemValid: (Any?) -> Boolean): SecondaryWechatNotificationDiagnostic.HistoryForm =
    runCatching { classifyHistoryArray(extras.containsKey(key), extras.get(key), itemValid) }
        .getOrDefault(SecondaryWechatNotificationDiagnostic.HistoryForm.UNAVAILABLE)

/** The classification retains no array elements or exact count. */
internal fun classifyHistoryArray(present: Boolean, value: Any?, itemValid: (Any?) -> Boolean): SecondaryWechatNotificationDiagnostic.HistoryForm {
    if (!present) return SecondaryWechatNotificationDiagnostic.HistoryForm.ABSENT
    if (value == null) return SecondaryWechatNotificationDiagnostic.HistoryForm.NULL
    if (value !is Array<*>) return SecondaryWechatNotificationDiagnostic.HistoryForm.INVALID
    if (value.isEmpty()) return SecondaryWechatNotificationDiagnostic.HistoryForm.EMPTY
    if (value.size > 32) return SecondaryWechatNotificationDiagnostic.HistoryForm.OVERSIZED
    if (!value.all(itemValid)) return SecondaryWechatNotificationDiagnostic.HistoryForm.INVALID
    return if (value.size == 1) SecondaryWechatNotificationDiagnostic.HistoryForm.SINGLE
        else SecondaryWechatNotificationDiagnostic.HistoryForm.MULTIPLE
}

internal object SecondaryWechatNotificationSelection {
    fun select(fields: SecondaryWechatNotificationFields): SecondaryWechatSignal? {
        if (!eligible(fields)) return null
        return SecondaryWechatSignal(fields.key, fields.postedAt, secondaryWechatTextHash(requireNotNull(fields.text)), fields.connection, fields.revision)
    }

    fun eligible(fields: SecondaryWechatNotificationFields): Boolean {
        // WeChat's number can be an unread badge count even when the notification carries only one preview.
        if (fields.packageName != WeChatNotificationParser.PACKAGE_NAME || !fields.currentUser ||
            fields.intentCreatorPackage != WeChatNotificationParser.PACKAGE_NAME || !fields.intentCreatorCurrentUser ||
            !fields.intentIsActivity || fields.key.isBlank() || fields.key.length > 1024 || fields.postedAt <= 0 ||
            fields.now < fields.postedAt || fields.now - fields.postedAt > MAX_AGE_MS ||
            fields.connection <= 0 || fields.revision <= 0 || fields.groupSummary || fields.grouped ||
            fields.groupConversation || fields.count < 0 || fields.hasMessages ||
            fields.hasHistory || fields.hasLines || fields.hasSummary ||
            (!fields.template.isNullOrBlank() && fields.template != BIG_TEXT_TEMPLATE)) return false
        val text = fields.text?.takeIf { it.isNotBlank() && it.length <= 4_000 && '\n' !in it && '\r' !in it }
            ?: return false
        return fields.bigText == null || fields.bigText == text
    }

    const val MAX_AGE_MS = 120_000L
    const val BIG_TEXT_TEMPLATE = "android.app.Notification\$BigTextStyle"
}
