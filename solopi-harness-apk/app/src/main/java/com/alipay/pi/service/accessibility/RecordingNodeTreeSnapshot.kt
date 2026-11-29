package com.alipay.pi.service.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.alipay.pi.testing.RecordingNodeSelectionPolicy

/** A complete, bounded snapshot; failures never return a partial node list. */
internal object RecordingNodeTreeSnapshot {
    private const val MAX_NODES = 10_000
    private const val MAX_DEPTH = 100
    private const val MAX_TOTAL_CHARS = 1_000_000

    data class Snapshot(val windowId: Int, val nodes: List<RecordingNodeSelectionPolicy.Node>)

    fun captureActive(service: AccessibilityCoreService, expectedPackage: String): Snapshot? {
        val epoch = service.windowEpoch.get()
        val root = service.rootInActiveWindow ?: return null
        return try {
            val snapshot = capture(root, expectedPackage) ?: return null
            if (epoch != service.windowEpoch.get()) null else snapshot
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
    }

    fun capture(root: AccessibilityNodeInfo, expectedPackage: String): Snapshot? {
        if (expectedPackage.isBlank()) return null
        return try {
            if (!root.refresh() || root.packageName?.toString() != expectedPackage) return null
            val windowId = root.windowId
            val nodes = ArrayList<RecordingNodeSelectionPolicy.Node>()
            var chars = 0L
            fun visit(node: AccessibilityNodeInfo, depth: Int, privateAncestor: Boolean, parentIndex: Int) {
                check(depth <= MAX_DEPTH && nodes.size < MAX_NODES)
                check(node.windowId == windowId && node.packageName?.toString() == expectedPackage)
                val private = privateAncestor || node.isPassword
                val rect = Rect().also(node::getBoundsInScreen)
                val id = if (private) null else node.viewIdResourceName
                val text = if (private) null else node.text?.toString()
                val description = if (private) null else node.contentDescription?.toString()
                chars += (id?.length ?: 0).toLong() + (text?.length ?: 0) + (description?.length ?: 0)
                check(chars <= MAX_TOTAL_CHARS)
                val currentIndex = nodes.size
                nodes += RecordingNodeSelectionPolicy.Node(
                    RecordingNodeSelectionPolicy.Bounds(rect.left, rect.top, rect.right, rect.bottom),
                    id, text, description, node.isVisibleToUser, node.isEnabled, private, node.isScrollable, parentIndex
                )
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: error("Incomplete accessibility tree")
                    try { visit(child, depth + 1, private, currentIndex) }
                    finally { @Suppress("DEPRECATION") child.recycle() }
                }
            }
            visit(root, 0, false, -1)
            Snapshot(windowId, nodes)
        } catch (_: Exception) {
            null
        }
    }
}
