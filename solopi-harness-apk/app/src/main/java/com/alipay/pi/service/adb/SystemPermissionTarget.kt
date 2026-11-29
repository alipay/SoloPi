package com.alipay.pi.service.adb

import com.alipay.pi.service.accessibility.UiLocator

/** Shared, narrowly scoped identification for Android's system permission buttons. */
internal object SystemPermissionTarget {
    private val packages = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.packageinstaller", "com.google.android.packageinstaller")
    private val allowedButtons = setOf("permission_allow_foreground_only_button", "permission_allow_button")

    fun isController(packageName: String?): Boolean = packageName in packages

    fun allowId(packageName: String?, resourceId: String?): String? {
        if (!isController(packageName)) return null
        val parts = resourceId?.split(":id/") ?: return null
        return resourceId.takeIf { parts.size == 2 && parts[0] in packages && parts[1] in allowedButtons }
    }

    fun find(root: UiLocator.UiNode, resourceId: String, width: Int, height: Int): Pair<String, UiLocator.Rect>? {
        if (width <= 0 || height <= 0) return null
        val matches = mutableListOf<UiLocator.UiNode>()
        var count = 0
        fun visit(node: UiLocator.UiNode, depth: Int): Boolean {
            if (++count > 5000 || depth > 40) return false
            if (allowId(node.packageName, node.fullResourceId) == resourceId && node.enabled && node.visible) matches.add(node)
            return node.children.all { visit(it, depth + 1) }
        }
        if (!visit(root, 0)) return null
        val node = matches.singleOrNull() ?: return null
        val bounds = node.bounds?.takeIf { it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height && it.right > it.left && it.bottom > it.top } ?: return null
        return node.packageName to bounds
    }
}
