package com.alipay.pi.service.display

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import android.os.Process
import java.util.UUID

/** Accesses the clipboard as the authenticated shell helper, not as the target app. */
@SuppressLint("PrivateApi")
internal class SecondaryClipboard(private val context: Context) {
    private val manager: ClipboardManager by lazy {
        ClipboardManager::class.java.getDeclaredConstructor(Context::class.java, Handler::class.java)
            .apply { isAccessible = true }.newInstance(context, Handler(Looper.getMainLooper()))
    }
    private val service: Any by lazy {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "clipboard") as IBinder
        Class.forName("android.content.IClipboard\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }
    private data class CopyCheck(val packageName: String, val startedAt: Long)
    private data class Saved(val original: ClipData?, val label: String, val text: String, var copyCheck: CopyCheck? = null)
    private var saved: Saved? = null

    private fun read(name: String): Any? {
        val method = Class.forName("android.content.IClipboard").getMethod(name, String::class.java,
            String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        return method.invoke(service, "com.android.shell", null, Process.myUid() / 100_000, 0)
    }

    private fun allowed(): Boolean {
        val granted = context.checkPermission("android.permission.READ_CLIPBOARD_IN_BACKGROUND", Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED
        val ops = context.getSystemService(AppOpsManager::class.java)
        return granted && ops.unsafeCheckOpNoThrow("android:read_clipboard", Process.myUid(), "com.android.shell") == AppOpsManager.MODE_ALLOWED
    }

    /** Returns false only when nothing has been changed. */
    fun begin(text: String): Boolean {
        check(saved == null)
        if (!allowed()) return false
        val original = read("getPrimaryClip") as ClipData?
        val has = read("hasPrimaryClip") as Boolean
        val description = read("getPrimaryClipDescription") as ClipDescription?
        if (original == null && (has || description != null)) return false
        if (original != null && !isPlainSingleText(original)) return false
        val label = "solopi-${UUID.randomUUID()}"
        saved = Saved(original?.let(::ClipData), label, text)
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
            putBoolean("com.android.systemui.SUPPRESS_CLIPBOARD_OVERLAY", true)
        }
        manager.setPrimaryClip(clip)
        return true
    }

    /** A changed or unreadable clipboard must never be treated as our pending text. */
    fun stillOurs(): Boolean = runCatching {
        val prior = saved ?: return false
        val current = read("getPrimaryClip") as? ClipData ?: return false
        current.description.label?.toString() == prior.label && current.itemCount == 1 &&
            current.getItemAt(0).text?.toString() == prior.text
    }.getOrDefault(false)

    fun expectCopyFrom(packageName: String): Boolean {
        val prior = saved ?: return false
        val canReadSource = context.checkPermission("android.permission.SET_CLIP_SOURCE", Process.myPid(),
            Process.myUid()) == PackageManager.PERMISSION_GRANTED
        if (prior.copyCheck != null || !canReadSource || !stillOurs() ||
            read("getPrimaryClipSource") != "com.android.shell") return false
        prior.copyCheck = CopyCheck(packageName, System.currentTimeMillis())
        return true
    }

    fun copiedTextMatches(expected: String): Boolean? {
        val copy = saved?.copyCheck ?: return null
        val clip = read("getPrimaryClip") as? ClipData ?: return null
        if (!isExpectedCopy(clip, copy)) return null
        return isPlainSingleText(clip, requireUnstyled = false) &&
            clip.getItemAt(0).text?.toString() == expected
    }

    private fun isExpectedCopy(clip: ClipData, copy: CopyCheck): Boolean {
        val timestamp = clip.description.timestamp
        return timestamp in copy.startedAt..System.currentTimeMillis() &&
            read("getPrimaryClipSource") == copy.packageName &&
            (read("getPrimaryClipDescription") as? ClipDescription)?.timestamp == timestamp
    }

    /** Never replaces a clipboard value that no longer matches this operation. */
    fun restore(): Boolean {
        val prior = saved ?: return true
        return try {
            val current = read("getPrimaryClip") as ClipData?
            val has = read("hasPrimaryClip") as Boolean
            val description = read("getPrimaryClipDescription") as ClipDescription?
            val observation = when {
                current == null && (has || description != null) -> ClipboardObservation.UNREADABLE
                current == null -> ClipboardObservation.EMPTY
                current.description.label?.toString() == prior.label && current.itemCount == 1 &&
                    current.getItemAt(0).text?.toString() == prior.text -> ClipboardObservation.OURS
                prior.copyCheck?.let {
                    isExpectedCopy(current, it) && isPlainSingleText(current, requireUnstyled = false) &&
                        current.getItemAt(0).text?.toString() == prior.text
                } == true -> ClipboardObservation.OURS
                else -> ClipboardObservation.OTHER
            }
            when (secondaryClipboardRestoreAction(prior.original == null, observation)) {
                ClipboardRestoreAction.UNCONFIRMED -> false
                ClipboardRestoreAction.LEAVE -> true
                ClipboardRestoreAction.CLEAR -> {
                    manager.clearPrimaryClip()
                    read("getPrimaryClip") == null && read("hasPrimaryClip") == false && read("getPrimaryClipDescription") == null
                }
                ClipboardRestoreAction.RESTORE -> {
                    val original = requireNotNull(prior.original)
                    manager.setPrimaryClip(original)
                    matchesOriginal(original)
                }
            }
        } catch (_: Exception) {
            false
        } finally {
            saved = null
        }
    }

    private fun matchesOriginal(original: ClipData): Boolean {
        val actual = read("getPrimaryClip") as ClipData? ?: return false
        return isPlainSingleText(actual) && actual.description.label?.toString() == original.description.label?.toString() &&
            actual.getItemAt(0).text?.toString() == original.getItemAt(0).text?.toString()
    }

    private fun isPlainSingleText(clip: ClipData, requireUnstyled: Boolean = true): Boolean {
        if (clip.itemCount != 1 || clip.description.mimeTypeCount != 1 ||
            clip.description.getMimeType(0) != ClipDescription.MIMETYPE_TEXT_PLAIN) return false
        val item = clip.getItemAt(0)
        return item.text != null && (!requireUnstyled || item.text is String) &&
            item.htmlText == null && item.uri == null && item.intent == null
    }
}
