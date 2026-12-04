package com.alipay.pi.service.accessibility

import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.security.MessageDigest

internal data class OcrWindowObservation(
    val signature: String,
    val windowSignature: String,
    val topApplicationBounds: Rect,
    val protectedBounds: List<Rect>,
    val imeBounds: List<Rect>,
    val nodeFingerprint: List<Byte>,
)
internal data class OcrWindowInspection(val observation: OcrWindowObservation?, val reason: String?)

/** Fail closed when window or password-node bounds cannot be inspected completely. */
internal fun observeOcrWindows(displayId: Int): OcrWindowObservation? = inspectOcrWindows(displayId).observation

internal fun inspectOcrWindows(displayId: Int): OcrWindowInspection {
    fun unavailable(reason: String): OcrWindowInspection {
        Log.d("OcrWindowObservation", "Window inspection unavailable: $reason")
        return OcrWindowInspection(null, reason)
    }
    if (Build.VERSION.SDK_INT < 30) return unavailable("unsupported_api")
    val service = AccessibilityCoreService.instance ?: return unavailable("service_disconnected")
    val windows = service.windowsOnAllDisplays[displayId]?.toList().orEmpty()
    if (windows.isEmpty()) return unavailable("no_windows")
    val signature = StringBuilder()
    val windowSignature = StringBuilder()
    val protected = mutableListOf<Rect>()
    val imeBounds = mutableListOf<Rect>()
    val fingerprint = OcrNodeFingerprint()
    var visited = 0
    var topApplicationBounds: Rect? = null
    var failure: String? = null
    fun collect(node: AccessibilityNodeInfo, depth: Int, privateAncestor: Boolean = false): Boolean {
        if (++visited > 1_500 || depth > 40) {
            failure = "node_limit"
            return false
        }
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val password = node.isPassword
        val private = privateAncestor || password
        if (password) {
            if (bounds.isEmpty) {
                failure = "password_bounds_empty"
                return false
            }
            protected.add(bounds)
        }
        val childCount = node.childCount
        fingerprint.record(depth.toString(), childCount.toString(), bounds.toShortString(), node.className,
            node.viewIdResourceName, node.isVisibleToUser.toString(), node.isClickable.toString(),
            node.isEnabled.toString(), node.isScrollable.toString(), password.toString(),
            if (private) null else node.text, if (private) null else node.contentDescription)
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: run {
                failure = "child_unavailable"
                return false
            }
            val valid = try { collect(child, depth + 1, private) } finally { @Suppress("DEPRECATION") child.recycle() }
            if (!valid) return false
        }
        return true
    }
    for (window in windows.sortedBy { it.layer }) {
        val bounds = Rect().also { window.getBoundsInScreen(it) }
        if (bounds.isEmpty) return unavailable("window_bounds_empty")
        val windowIdentity = "${window.id}:${window.type}:${window.layer}:${bounds.toShortString()}"
        signature.append(windowIdentity).append('\n')
        windowSignature.append(windowIdentity).append('\n')
        if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) {
            protected.add(bounds)
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) imeBounds.add(bounds)
            continue
        }
        val root = window.root ?: return unavailable("application_root_unavailable")
        try {
            val packageName = root.packageName?.toString()?.takeIf { it.isNotBlank() }
                ?: return unavailable("application_package_unavailable")
            windowSignature.append(packageName).append('\n')
            if (!collect(root, 0)) return unavailable(failure ?: "node_unavailable")
            signature.append(UiTreeExtractor().extractRoot(root))
            topApplicationBounds = bounds
        } finally { @Suppress("DEPRECATION") root.recycle() }
    }
    val topBounds = topApplicationBounds ?: return unavailable("no_application_window")
    return OcrWindowInspection(OcrWindowObservation(signature.toString(), windowSignature.toString(), topBounds, protected, imeBounds,
        fingerprint.finish()), null)
}

internal class OcrNodeFingerprint {
    private val digest = MessageDigest.getInstance("SHA-256")

    fun record(vararg fields: CharSequence?) {
        for (field in fields) {
            val bytes = field?.toString()?.toByteArray(Charsets.UTF_8)
            digest.update("${bytes?.size ?: -1}:".toByteArray(Charsets.UTF_8))
            if (bytes != null) digest.update(bytes)
        }
    }

    fun finish(): List<Byte> = digest.digest().toList()
}
