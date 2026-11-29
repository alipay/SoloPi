package com.alipay.pi.testing

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import com.alipay.pi.service.accessibility.UiLocator

/** Minimal UI dump used for guarded legacy ADB text replacement. Never log the text. */
internal data class FocusedInputSnapshot(
    val packageName: String,
    val className: String,
    val resourceId: String,
    val description: String,
    val bounds: String,
    val text: String
) {
    fun sameTarget(other: FocusedInputSnapshot): Boolean =
        packageName == other.packageName && className == other.className && resourceId == other.resourceId &&
            description == other.description && bounds == other.bounds

    fun sameStableIdentity(other: FocusedInputSnapshot): Boolean =
        (resourceId.isNotEmpty() || description.isNotEmpty()) && packageName == other.packageName &&
            className == other.className && resourceId == other.resourceId && description == other.description && text == other.text

    companion object {
        /** Read a bounded focused-node snapshot without invoking uiautomator during recording. */
        fun fromAccessibilityRoot(root: android.view.accessibility.AccessibilityNodeInfo): FocusedInputSnapshot? {
            var visited = 0
            var focusedCount = 0
            var result: FocusedInputSnapshot? = null
            val window = root.windowId
            val expectedPackage = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return null
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int, sensitive: Boolean): Boolean {
                if (++visited > 5000 || depth > 100 || node.windowId != window || node.packageName?.toString() != expectedPackage) return false
                val privateNode = sensitive || node.isPassword
                if (node.isFocused) {
                    focusedCount++
                    val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                    val text = node.text?.toString().orEmpty()
                    if (!privateNode && node.isEditable && node.isEnabled && node.isVisibleToUser &&
                        node.className?.toString() == "android.widget.EditText" && text.length <= 512 &&
                        bounds.left >= 0 && bounds.top >= 0 && bounds.right > bounds.left && bounds.bottom > bounds.top) {
                        result = FocusedInputSnapshot(expectedPackage, node.className.toString(), node.viewIdResourceName.orEmpty(),
                            node.contentDescription?.toString().orEmpty(), "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]", text)
                    }
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: return false
                    try { if (!visit(child, depth + 1, privateNode)) return false }
                    finally { @Suppress("DEPRECATION") child.recycle() }
                }
                return true
            }
            return try { if (visit(root, 0, false) && focusedCount == 1) result else null } catch (_: RuntimeException) { null }
        }

        fun countStableIdentity(root: UiLocator.UiNode, reference: FocusedInputSnapshot): Int {
            var count = 0
            fun visit(node: UiLocator.UiNode) {
                if (node.packageName == reference.packageName && node.className == reference.className &&
                    node.fullResourceId == reference.resourceId && node.description == reference.description && node.text == reference.text) count++
                node.children.forEach(::visit)
            }
            visit(root)
            return count
        }

        fun fromNode(node: UiLocator.UiNode): FocusedInputSnapshot? {
            val bounds = node.bounds ?: return null
            if (node.className != "android.widget.EditText" || node.password != false || !node.enabled || !node.visible ||
                node.packageName.isBlank() || node.text.length > 512 || bounds.left < 0 || bounds.top < 0 ||
                bounds.right <= bounds.left || bounds.bottom <= bounds.top) return null
            return FocusedInputSnapshot(node.packageName, node.className, node.fullResourceId, node.description,
                "[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}]", node.text)
        }

        fun parse(xml: String): FocusedInputSnapshot? {
            if (xml.length > 2_000_000 || xml.contains("<!DOCTYPE")) return null
            var focusedCount = 0
            var result: FocusedInputSnapshot? = null
            return runCatching {
                val parser = SAXParserFactory.newInstance().newSAXParser()
                parser.parse(InputSource(StringReader(xml)), object : DefaultHandler() {
                    override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                        throw SAXException("External entities are not allowed")

                    override fun startElement(uri: String?, localName: String?, qName: String?, attrs: Attributes) {
                        if (qName != "node" && localName != "node") return
                        if (attrs.getValue("focused") != "true") return
                        focusedCount++
                        val cls = attrs.getValue("class") ?: return
                        val pkg = attrs.getValue("package")?.takeIf { it.isNotBlank() } ?: return
                        val bounds = attrs.getValue("bounds")?.takeIf { Regex("^\\[\\d+,\\d+]\\[\\d+,\\d+]$").matches(it) } ?: return
                        val text = attrs.getValue("text") ?: return
                        if (cls != "android.widget.EditText" || attrs.getValue("password") != "false" ||
                            attrs.getValue("enabled") != "true" || text.length > 512) return
                        result = FocusedInputSnapshot(pkg, cls, attrs.getValue("resource-id").orEmpty(),
                            attrs.getValue("content-desc").orEmpty(), bounds, text)
                    }
                })
                if (focusedCount == 1) result else null
            }.getOrNull()
        }
    }
}
