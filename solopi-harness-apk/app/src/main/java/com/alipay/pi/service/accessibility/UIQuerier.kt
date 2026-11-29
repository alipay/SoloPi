package com.alipay.pi.service.accessibility

import android.graphics.Rect
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Utility for querying the accessibility node tree.
 * Supports finding nodes by text, view ID, or content description,
 * clicking nodes, and dumping the full window hierarchy.
 */
class UIQuerier {

    companion object {
        private const val TAG = "UIQuerier"
    }

    internal data class ClickMatch(val node: AccessibilityNodeInfo?, val count: Int, val windowAvailable: Boolean = true, val reason: String? = null)

    internal fun findXpathMatch(xpath: String?, displayId: Int, includeInvisible: Boolean = false, requireEnabled: Boolean = true,
                                legacyQuery: UiLocator.NodeQuery? = null, requireUnobscured: Boolean = false,
                                unobscuredFractions: Pair<Double, Double>? = null): ClickMatch {
        if (xpath != null && xpath.length > 2048) return ClickMatch(null, 0, windowAvailable = false)
        val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId)
            ?: return ClickMatch(null, 0, windowAvailable = false, reason = "root_unavailable")
        val paths = java.util.IdentityHashMap<UiLocator.UiNode, List<Int>>()
        var count = 0
        fun copy(node: AccessibilityNodeInfo, path: List<Int>): UiLocator.UiNode {
            if (++count > 10_000 || path.size > 100) throw IllegalStateException("UI tree exceeds limits")
            val rect = Rect().also(node::getBoundsInScreen)
            val result = UiLocator.UiNode(
                className = node.className?.toString().orEmpty(), text = node.text?.toString().orEmpty(),
                description = node.contentDescription?.toString().orEmpty(),
                textExplicitlyEmpty = node.text?.isEmpty() == true,
                descriptionExplicitlyEmpty = node.contentDescription?.isEmpty() == true,
                resourceId = node.viewIdResourceName?.substringAfterLast('/').orEmpty(),
                fullResourceId = node.viewIdResourceName.orEmpty(),
                resourceIdExplicitlyEmpty = node.viewIdResourceName != null && node.viewIdResourceName.isEmpty(),
                bounds = UiLocator.Rect(rect.left, rect.top, rect.right, rect.bottom),
                index = path.lastOrNull() ?: 0,
                clickable = node.isClickable || node.isLongClickable || node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK || it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK
                }, enabled = node.isEnabled,
                packageName = node.packageName?.toString().orEmpty(), visible = node.isVisibleToUser,
                focusable = node.isFocusable, scrollable = node.isScrollable, checkable = node.isCheckable, password = node.isPassword
            )
            paths[result] = path
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: throw IllegalStateException("Incomplete accessibility tree")
                try { result.children.add(copy(child, path + index).also { it.parent = result }) }
                finally { @Suppress("DEPRECATION") child.recycle() }
            }
            return result
        }
        return try {
            val snapshot = copy(root, emptyList())
            val candidates = if (legacyQuery != null) UiLocator.bestLegacyMatches(snapshot, legacyQuery) else xpath?.let { UiLocator.findNodeByXpath(it, snapshot) }.orEmpty()
            val matches = candidates.filter { (!requireEnabled || it.enabled) && (includeInvisible || it.visible) }
            if (matches.size != 1) ClickMatch(null, matches.size)
            else {
                if (requireUnobscured) {
                    val target = matches.single()
                    val point = unobscuredFractions?.let { fractions ->
                        val b = target.bounds ?: return ClickMatch(null, 0, windowAvailable = false)
                        if (b.width <= 0 || b.height <= 0 || !fractions.first.isFinite() || !fractions.second.isFinite() ||
                            fractions.first !in 0.0..1.0 || fractions.second !in 0.0..1.0) return ClickMatch(null, 0, windowAvailable = false)
                        ((b.left + b.width * fractions.first).toInt().coerceIn(b.left, b.right - 1)) to
                            ((b.top + b.height * fractions.second).toInt().coerceIn(b.top, b.bottom - 1))
                    }
                    if (!UiLocator.nodeUnobscured(snapshot, target, point, onOverlap = { other, targetVisited ->
                            val a = target.bounds; val b = other.bounds
                            val peerContainsTarget = a != null && b != null && b.left <= a.left && b.top <= a.top && b.right >= a.right && b.bottom >= a.bottom
                            Log.i("RecordNodeDiagnostic", "overlap target_clickable=${target.clickable} peer_clickable=${other.clickable} target_visited=$targetVisited same_bounds=${b == a} peer_contains_target=$peerContainsTarget")
                        })) {
                        val passive = point != null && UiLocator.nodeUnobscured(snapshot, target, point, allowPassivePeers = true)
                        return ClickMatch(null, 0, windowAvailable = false, reason = if (passive) "passive_overlap" else "point_obscured")
                    }
                }
                val path = paths[matches.single()] ?: return ClickMatch(null, 0, windowAvailable = false)
                @Suppress("DEPRECATION") var current = AccessibilityNodeInfo.obtain(root)
                for (index in path) {
                    val next = current.getChild(index)
                    @Suppress("DEPRECATION") current.recycle()
                    current = next ?: return ClickMatch(null, 0, windowAvailable = false)
                }
                ClickMatch(current, 1)
            }
        } catch (_: Exception) { ClickMatch(null, 0, windowAvailable = false, reason = "tree_unavailable") }
        finally { @Suppress("DEPRECATION") root.recycle() }
    }

    internal fun findClickMatch(query: UiClickMatcher.Query, displayId: Int, includeInvisible: Boolean = false): ClickMatch {
        val root = AccessibilityCoreService.instance?.getActiveWindowRoot(displayId)
            ?: return ClickMatch(null, 0, windowAvailable = false)
        var first: AccessibilityNodeInfo? = null
        var count = 0
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (++visited > 10_000 || depth > 100) throw IllegalStateException("UI tree exceeds limits")
            if (UiClickMatcher.matches(query, UiClickMatcher.Candidate(
                    node.text?.toString(), node.viewIdResourceName, node.contentDescription?.toString(),
                    node.isEnabled, includeInvisible || node.isVisibleToUser
                ))) {
                count++
                if (count == 1) {
                    @Suppress("DEPRECATION")
                    first = AccessibilityNodeInfo.obtain(node)
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { visit(child, depth + 1) } finally {
                    @Suppress("DEPRECATION") child.recycle()
                }
            }
        }
        try { visit(root, 0) } catch (_: Exception) {
            @Suppress("DEPRECATION") first?.recycle()
            return ClickMatch(null, 0, windowAvailable = false)
        } finally {
            @Suppress("DEPRECATION") root.recycle()
        }
        if (count != 1) {
            @Suppress("DEPRECATION") first?.recycle()
            first = null
        }
        return ClickMatch(first, count)
    }

    /**
     * Find the first node matching the given text.
     */
    fun findNodeByText(text: String, displayId: Int = Display.DEFAULT_DISPLAY): AccessibilityNodeInfo? {
        val service = AccessibilityCoreService.instance ?: return null
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try {
            val nodes = root.findAccessibilityNodeInfosByText(text)
            if (nodes.isNullOrEmpty()) null
            else {
                val result = nodes[0]
                for (i in 1 until nodes.size) {
                    nodes[i].recycle()
                }
                result
            }
        } finally {
            root.recycle()
        }
    }

    /**
     * Find the first node matching the given view ID resource name.
     */
    fun findNodeById(viewId: String, displayId: Int = Display.DEFAULT_DISPLAY): AccessibilityNodeInfo? {
        val service = AccessibilityCoreService.instance ?: return null
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try {
            val nodes = root.findAccessibilityNodeInfosByViewId(viewId)
            if (nodes.isNullOrEmpty()) null
            else {
                val result = nodes[0]
                for (i in 1 until nodes.size) {
                    nodes[i].recycle()
                }
                result
            }
        } finally {
            root.recycle()
        }
    }

    /**
     * Find the first node whose contentDescription contains the given text.
     */
    fun findNodeByDesc(desc: String, displayId: Int = Display.DEFAULT_DISPLAY): AccessibilityNodeInfo? {
        val service = AccessibilityCoreService.instance ?: return null
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try {
            findNodeByDescRecursive(root, desc)
        } finally {
            root.recycle()
        }
    }

    private fun findNodeByDescRecursive(node: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {
        if (node.contentDescription?.contains(desc) == true) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByDescRecursive(child, desc)
            if (found != null) return found
            child.recycle()
        }
        return null
    }

    /**
     * Click a node by performing ACTION_CLICK.
     * Walks up the tree to find a clickable ancestor if the node itself isn't clickable.
     */
    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var target: AccessibilityNodeInfo = node
        var toRecycle: AccessibilityNodeInfo? = null
        while (!target.isClickable) {
            val parent = target.parent ?: break
            if (toRecycle != null) toRecycle.recycle()
            toRecycle = parent
            target = parent
        }
        val result = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        toRecycle?.recycle()
        return result
    }

    /**
     * Dump the full window node tree as a human-readable string.
     */
    fun dumpWindow(displayId: Int = Display.DEFAULT_DISPLAY): String {
        val service = AccessibilityCoreService.instance ?: return "Service not running"
        val root = service.getActiveWindowRoot(displayId) ?: return "No active window"
        return try {
            buildString { dumpNode(root, 0, this) }
        } finally {
            root.recycle()
        }
    }

    private fun dumpNode(node: AccessibilityNodeInfo, depth: Int, builder: StringBuilder) {
        val indent = "  ".repeat(depth)
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        builder.appendLine(
            "$indent[${node.className}] " +
                "text=${node.text}, " +
                "desc=${node.contentDescription}, " +
                "id=${node.viewIdResourceName ?: ""}, " +
                "clickable=${node.isClickable}, " +
                "bounds=$bounds"
        )
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            dumpNode(child, depth + 1, builder)
            child.recycle()
        }
    }

    /**
     * Get a map of key node properties for LLM consumption.
     */
    fun getNodeInfoMap(node: AccessibilityNodeInfo): Map<String, String> {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        var depth = 0
        var parent = node.parent
        while (parent != null && depth < 100) {
            depth++
            val next = parent.parent
            @Suppress("DEPRECATION") parent.recycle()
            parent = next
        }
        return mapOf(
            "className" to (node.className?.toString() ?: ""),
            "text" to (node.text?.toString() ?: ""),
            "contentDescription" to (node.contentDescription?.toString() ?: ""),
            "viewIdResource" to (node.viewIdResourceName ?: ""),
            "bounds" to bounds.toString(),
            "clickable" to node.isClickable.toString(),
            "enabled" to node.isEnabled.toString(),
            "packageName" to (node.packageName?.toString() ?: ""),
            "visible" to node.isVisibleToUser.toString(),
            "focusable" to node.isFocusable.toString(),
            "focused" to node.isFocused.toString(),
            "editable" to node.isEditable.toString(),
            "scrollable" to node.isScrollable.toString(),
            "checkable" to node.isCheckable.toString(),
            "checked" to node.isChecked.toString(),
            "depth" to depth.toString(),
            "childCount" to node.childCount.toString()
        )
    }

    fun getSubtreeText(node: AccessibilityNodeInfo): String = buildString {
        appendSubtreeText(node, this)
    }

    private fun appendSubtreeText(node: AccessibilityNodeInfo, output: StringBuilder) {
        node.text?.toString()?.takeIf { it.isNotEmpty() }?.let(output::append)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                appendSubtreeText(child, output)
            } finally {
                @Suppress("DEPRECATION") child.recycle()
            }
        }
    }
}
