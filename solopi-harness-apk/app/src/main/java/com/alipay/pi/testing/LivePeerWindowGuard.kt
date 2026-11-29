package com.alipay.pi.testing

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Rect
import android.os.HandlerThread
import android.os.Looper
import android.view.accessibility.AccessibilityWindowInfo
import java.io.Closeable

/** Temporary shell-side window observation for a live-control peer. */
internal class LivePeerWindowGuard private constructor(
    private val target: String,
    private val automation: UiAutomation,
    private val thread: HandlerThread,
    private val rejectEditableWindows: Boolean
) : Closeable {
    fun permits(points: List<RawTouchParser.Point>): Boolean = runCatching {
        val windows = automation.windows ?: return false
        try {
            if (windows.isEmpty() || windows.size > MAX_WINDOWS) return false
            val active = windows.singleOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return false
            val root = active.root ?: return false
            val belongs = try {
                if (rejectEditableWindows) RawTouchWindowSafety.treePermits(root, target, active.id)
                else root.windowId == active.id && root.packageName?.toString() == target
            } finally { root.recycle() }
            if (!belongs) return false
            val snapshots = windows.map { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                RawTouchWindowGuard.Window(window.id, window.layer, window.isActive,
                    window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                    RawTouchWindowGuard.Bounds(bounds.left, bounds.top, bounds.right, bounds.bottom))
            }
            RawTouchWindowGuard.permits(snapshots, points)
        } finally { windows.forEach { it.recycle() } }
    }.getOrDefault(false)

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    override fun close() {
        runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
        thread.quitSafely()
    }

    companion object {
        private const val MAX_WINDOWS = 64

        @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
        fun open(target: String, rejectEditableWindows: Boolean = true): LivePeerWindowGuard? {
            // Code security: use the platform's no-suppression flag and reject failed registration.
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val thread = HandlerThread("live-peer-window-observer").apply { start() }
            var automation: UiAutomation? = null
            var connected = false
            return try {
                val connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance()
                val connectionType = Class.forName("android.app.IUiAutomationConnection")
                automation = UiAutomation::class.java.getConstructor(Looper::class.java, connectionType)
                    .newInstance(thread.looper, connection)
                UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType).invoke(automation, 1)
                connected = true
                val info = automation.serviceInfo ?: error("Window observer unavailable")
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                automation.serviceInfo = info
                LivePeerWindowGuard(target, automation, thread, rejectEditableWindows)
            } catch (_: Exception) {
                if (connected) runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
                thread.quitSafely()
                null
            }
        }
    }
}
