package com.alipay.pi.service.accessibility

import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

internal data class UiTreeExtraction(val text: String, val emptyRootWithoutNodes: Boolean = false)

internal fun isEmptyRootWithoutNodes(rootBoundsEmpty: Boolean, renderedNodes: String): Boolean =
    rootBoundsEmpty && renderedNodes.isBlank()

/** Extracts a bounded, LLM-friendly view of the visible UI tree. */
class UiTreeExtractor {
    companion object {
        private const val MAX_DEPTH = 8
        private const val MAX_TREE_DEPTH = 40
        private val BORING_CONTAINERS = setOf(
            "android.widget.FrameLayout",
            "android.widget.LinearLayout",
            "android.view.View"
        )
    }

    fun extractForLlm(displayId: Int = Display.DEFAULT_DISPLAY, requireDisplayMatch: Boolean = false): String =
        extractObservation(displayId, requireDisplayMatch).text

    internal fun extractObservation(displayId: Int = Display.DEFAULT_DISPLAY, requireDisplayMatch: Boolean = false): UiTreeExtraction {
        val service = AccessibilityCoreService.instance ?: return UiTreeExtraction("Accessibility service not running")
        val root = if (requireDisplayMatch && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            service.windowsOnAllDisplays[displayId].orEmpty()
                .filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                .sortedByDescending { it.layer }
                .firstNotNullOfOrNull { it.root }
        } else service.getActiveWindowRoot(displayId)
        root ?: return UiTreeExtraction("No active window")
        return try {
            extractRootObservation(root)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    internal fun extractRoot(root: AccessibilityNodeInfo): String = extractRootObservation(root).text

    internal fun extractRootObservation(root: AccessibilityNodeInfo): UiTreeExtraction {
        val bounds = Rect()
        root.getBoundsInScreen(bounds)
        val budget = UiTreeBudget()
        dumpNodeForLlm(root, 0, 0, budget, false)
        val renderedNodes = budget.result()
        return UiTreeExtraction(
            "Screen: ${bounds.width()}x${bounds.height()}\nApp: ${root.packageName ?: "unknown"}\n\n$renderedNodes",
            isEmptyRootWithoutNodes(bounds.isEmpty, renderedNodes),
        )
    }

    private fun dumpNodeForLlm(node: AccessibilityNodeInfo, depth: Int, treeDepth: Int, budget: UiTreeBudget, privateAncestor: Boolean): Boolean {
        if (depth > MAX_DEPTH || treeDepth > MAX_TREE_DEPTH) {
            budget.markTruncated()
            return true
        }
        if (!budget.visit()) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val visible = !bounds.isEmpty && node.isVisibleToUser
        val fullClassName = node.className?.toString().orEmpty()
        val private = privateAncestor || node.isPassword
        val text = uiNodeContent(node.text, private)
        val desc = uiNodeContent(node.contentDescription, private)
        val viewId = node.viewIdResourceName?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        val hasUsefulContent = text != null || desc != null || viewId != null || node.isClickable || node.isScrollable
        val boring = fullClassName in BORING_CONTAINERS && !hasUsefulContent

        if (visible && !boring) {
            val line = buildString {
                append("  ".repeat(depth))
                append('[').append(fullClassName.substringAfterLast('.'))
                if (viewId != null) append(" id=").append(viewId)
                if (node.isClickable) append(" clickable")
                if (!node.isEnabled) append(" disabled")
                if (node.isScrollable) append(" scrollable")
                append(" bounds=").append(bounds.toShortString()).append(']')
                if (text != null) append(" text=\"").append(text).append('"')
                if (desc != null) append(" desc=\"").append(desc).append('"')
            }
            if (!budget.appendLine(line)) return false
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val keepGoing = try {
                dumpNodeForLlm(child, if (!visible || boring) depth else depth + 1, treeDepth + 1, budget, private)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
            if (!keepGoing) return false
        }
        return true
    }
}
