package com.alipay.pi.workflow

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** Bounded accessibility representation for the legacy status/page response. */
internal object StatusPageTree {
    fun capture(root: AccessibilityNodeInfo): JsonObject {
        var count = 0
        var textSize = 0
        fun copy(node: AccessibilityNodeInfo, depth: Int, privateAncestor: Boolean, webViewAncestor: Boolean): JsonObject {
            require(++count <= 2000 && depth <= 40) { "Page tree exceeds limits" }
            val private = privateAncestor || node.isPassword
            val webView = webViewAncestor || node.className?.toString() == "android.webkit.WebView"
            fun bounded(value: CharSequence?): String? {
                val text = value?.toString() ?: return null
                textSize += text.length
                require(text.length <= 4096 && textSize <= 200_000) { "Page text exceeds limits" }
                return text
            }
            val bounds = Rect().also(node::getBoundsInScreen)
            return JsonObject().apply {
                addProperty("depth", depth)
                bounded(node.className)?.let { addProperty("className", it) }
                add("nodeBound", JsonObject().apply {
                    addProperty("left", bounds.left); addProperty("top", bounds.top)
                    addProperty("right", bounds.right); addProperty("bottom", bounds.bottom)
                })
                if (!private) {
                    bounded(node.text)?.let { addProperty("text", it) }
                    bounded(node.contentDescription)?.let { addProperty("description", it) }
                }
                bounded(node.viewIdResourceName)?.let { addProperty("resourceId", it) }
                bounded(node.packageName)?.let { addProperty("packageName", it) }
                addProperty("visible", node.isVisibleToUser)
                addProperty("type", "AccessibilityNodeTree")
                addProperty("isWebView", webView)
                addProperty("isClickable", node.isClickable); addProperty("isEnabled", node.isEnabled)
                addProperty("isEditable", node.isEditable); addProperty("isFocusable", node.isFocusable)
                addProperty("isScrollable", node.isScrollable); addProperty("isPassword", private)
                addProperty("isSelected", node.isSelected); addProperty("isChecked", node.isChecked)
                addProperty("isVisibleToUser", node.isVisibleToUser)
                val children = JsonArray()
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try { children.add(copy(child, depth + 1, private, webView)) }
                    finally { @Suppress("DEPRECATION") child.recycle() }
                }
                add("children", children)
            }
        }
        return copy(root, 0, false, false)
    }
}
