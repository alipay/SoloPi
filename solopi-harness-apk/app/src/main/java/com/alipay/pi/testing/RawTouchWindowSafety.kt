package com.alipay.pi.testing

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.alipay.pi.service.accessibility.AccessibilityCoreService

/** Shared conservative window and editable-node check for captured touch coordinates. */
internal object RawTouchWindowSafety {
    fun permits(service: AccessibilityCoreService, target: String, points: List<RawTouchParser.Point>): Boolean {
        return permitsWindow(service, points) { root, windowId -> treePermits(root, target, windowId) }
    }

    /** Timestamp-only capture may accept an unrelated gesture on a page with an unfocused plain editor. */
    fun permitsManualTiming(service: AccessibilityCoreService, target: String, points: List<RawTouchParser.Point>): Boolean {
        return permitsWindow(service, points) { root, windowId -> manualTimingTreePermits(root, target, windowId, points) }
    }

    private inline fun permitsWindow(service: AccessibilityCoreService, points: List<RawTouchParser.Point>,
                                     treeCheck: (AccessibilityNodeInfo, Int) -> Boolean): Boolean {
        val windows = runCatching { service.windows }.getOrNull() ?: return false
        val activeWindowId = try {
            val snapshots = windows.map { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                RawTouchWindowGuard.Window(window.id, window.layer, window.isActive,
                    window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                    RawTouchWindowGuard.Bounds(bounds.left, bounds.top, bounds.right, bounds.bottom))
            }
            snapshots.singleOrNull { it.active }?.id?.takeIf { RawTouchWindowGuard.permits(snapshots, points) }
        } catch (_: Exception) { null } finally { windows.forEach { it.recycle() } }
        if (activeWindowId == null) return false
        val root = service.rootInActiveWindow ?: return false
        return try { treeCheck(root, activeWindowId) } finally { root.recycle() }
    }

    /** Only the gesture bounding box is examined; neither coordinates nor node contents are retained. */
    fun manualTimingTreePermits(root: AccessibilityNodeInfo, target: String, windowId: Int, points: List<RawTouchParser.Point>): Boolean {
        if (points.isEmpty()) return false
        val left = points.minOf { it.x }; val top = points.minOf { it.y }
        val right = points.maxOf { it.x }; val bottom = points.maxOf { it.y }
        var count = 0
        fun safe(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (++count > 500 || depth > 40 || node.isPassword) return false
            if (node.isEditable) {
                if (node.isFocused) return false
                val bounds = Rect().also(node::getBoundsInScreen)
                // Code security: do not accept uncertain or input-overlapping gestures.
                if (bounds.isEmpty || (left < bounds.right && right >= bounds.left && top < bounds.bottom && bottom >= bounds.top)) return false
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: return false
                val ok = try { safe(child, depth + 1) } finally { child.recycle() }
                if (!ok) return false
            }
            return true
        }
        return try { root.windowId == windowId && root.packageName?.toString() == target && safe(root, 0) }
        catch (_: Exception) { false }
    }

    /** The caller owns root; descendants acquired here are always recycled. */
    fun treePermits(root: AccessibilityNodeInfo, target: String, windowId: Int): Boolean {
        var count = 0
        fun safe(node: AccessibilityNodeInfo, depth: Int): Boolean {
            if (++count > 500 || depth > 40 || node.isPassword || node.isEditable) return false
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: return false
                val ok = try { safe(child, depth + 1) } finally { child.recycle() }
                if (!ok) return false
            }
            return true
        }
        return try { root.windowId == windowId && root.packageName?.toString() == target && safe(root, 0) }
        catch (_: Exception) { false }
    }
}
