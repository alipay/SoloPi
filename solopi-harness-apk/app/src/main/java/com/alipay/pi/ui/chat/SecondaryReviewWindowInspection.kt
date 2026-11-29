package com.alipay.pi.ui.chat

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.UiTreeExtractor

internal data class SecondaryReviewWindow(
    val id: Int,
    val packageName: String,
    val bounds: ReviewRect,
)

internal data class SecondaryReviewInspection(
    val app: SecondaryReviewWindow,
    val imeBounds: List<ReviewRect>,
    val windowSignature: String,
    val treeSignature: String,
) {
    fun hasSameWindowLayout(other: SecondaryReviewInspection): Boolean =
        app == other.app && imeBounds == other.imeBounds && windowSignature == other.windowSignature
}

private fun Rect.reviewRect() = ReviewRect(left, top, right, bottom)

/** Missing nodes, ambiguous windows and password fields make review unavailable. */
internal fun inspectSecondaryReviewWindows(displayId: Int, regions: SecondaryReviewRegions?,
                                           allowEmptyWechat: Boolean = false): SecondaryReviewInspection? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || (regions == null && !allowEmptyWechat)) return null
    val service = AccessibilityCoreService.instance ?: return null
    val windows = service.windowsOnAllDisplays[displayId]?.toList().orEmpty()
    val appWindow = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.singleOrNull() ?: return null
    if (!appWindow.isFocused) return null
    val root = appWindow.root ?: return null
    var visited = 0
    var password = false
    fun inspect(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (++visited > 1_500 || depth > 40) return false
        if (node.isPassword) password = true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: return false
            val complete = try { inspect(child, depth + 1) } finally { @Suppress("DEPRECATION") child.recycle() }
            if (!complete) return false
        }
        return true
    }
    var appTree = ""
    val app = try {
        val pkg = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return null
        if (root.windowId != appWindow.id || !inspect(root, 0)) return null
        val treeObservation = UiTreeExtractor().extractRootObservation(root)
        if (treeObservation.emptyRootWithoutNodes && !(allowEmptyWechat && pkg == "com.tencent.mm")) return null
        appTree = treeObservation.text
        if (appTree.contains("[UI tree truncated]")) return null
        SecondaryReviewWindow(appWindow.id, pkg, Rect().also(appWindow::getBoundsInScreen).reviewRect())
    } finally { @Suppress("DEPRECATION") root.recycle() }

    val ime = mutableListOf<ReviewRect>()
    val others = mutableListOf<ReviewRect>()
    val signature = StringBuilder()
    for (window in windows.sortedBy { it.layer }) {
        val bounds = Rect().also(window::getBoundsInScreen).reviewRect()
        if (!bounds.valid) return null
        signature.append(window.id).append(':').append(window.type).append(':').append(window.layer)
            .append(':').append(bounds).append('\n')
        when (window.type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> Unit
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> ime.add(bounds)
            else -> others.add(bounds)
        }
    }
    if (regions == null) {
        // Initial geometry discovery is read-only. Every action still reviews explicit regions.
        if (app.packageName != "com.tencent.mm" || password || ime.size > 1 || others.any { it.intersects(app.bounds) }) return null
    } else if (!reviewRegionsAllowed(app.bounds, regions, ime, others, password)) return null
    return SecondaryReviewInspection(app, ime.toList(), signature.toString(), appTree)
}
