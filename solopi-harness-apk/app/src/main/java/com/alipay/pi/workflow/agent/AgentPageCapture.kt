package com.alipay.pi.workflow.agent

import android.graphics.Rect
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.security.MessageDigest

internal data class AgentPageResult(val page: JsonObject? = null, val error: String? = null)
internal fun interface AgentPageSource { fun capture(): AgentPageResult }
internal fun interface AgentTargetFrameSource { fun capture(page: JsonObject): AgentTargetFrame? }

/** Bounded display snapshot; password contents and raw framework objects never escape. */
internal class AccessibilityAgentPageSource(private val displayId: Int = Display.DEFAULT_DISPLAY,
                                             private val expectedPackage: String? = null) : AgentPageSource {
    override fun capture(): AgentPageResult {
        val service = AccessibilityCoreService.instance ?: return AgentPageResult(error = "observation_permission_required")
        val root = service.getActiveWindowRoot(displayId) ?: return AgentPageResult(error = "page_root_unavailable")
        return try { captureRoot(service, root) }
        catch (_: Exception) { AgentPageResult(error = "page_capture_failed") }
        finally { root.recycle() }
    }

    private fun windows(service: AccessibilityCoreService) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        service.windowsOnAllDisplays[displayId].orEmpty()
    } else service.windows

    private fun captureRoot(service: AccessibilityCoreService, root: AccessibilityNodeInfo): AgentPageResult {
            val windows = windows(service)
            var windowData: JsonArray? = null
            var targetBounds: JsonObject? = null
            val primaryActive = try {
                val found = windows.count { (displayId != Display.DEFAULT_DISPLAY || it.isActive) && it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.id == root.windowId } == 1
                if (found && displayId != Display.DEFAULT_DISPLAY) {
                    if (windows.size > 64 || windows.map { it.id }.distinct().size != windows.size) return AgentPageResult(error = "page_window_unavailable")
                    windowData = JsonArray().apply {
                        windows.sortedBy { it.id }.forEach { window ->
                            val bounds = Rect().also(window::getBoundsInScreen)
                            if (bounds.isEmpty) return AgentPageResult(error = "page_window_unavailable")
                            val box = JsonObject().apply {
                                addProperty("left", bounds.left); addProperty("top", bounds.top)
                                addProperty("right", bounds.right); addProperty("bottom", bounds.bottom)
                            }
                            if (window.id == root.windowId) targetBounds = box.deepCopy()
                            add(JsonObject().apply {
                                addProperty("id", window.id); addProperty("type", window.type); addProperty("layer", window.layer)
                                addProperty("active", window.isActive); addProperty("focused", window.isFocused); add("bounds", box)
                            })
                        }
                    }
                }
                found
            } finally { windows.forEach { it.recycle() } }
            if (!primaryActive) return AgentPageResult(error = "page_window_unavailable")
            val budget = Budget()
            val tree = node(root, 0, budget)
            val packageName = root.packageName?.toString().orEmpty()
            if (packageName.isBlank() || tree == null || (expectedPackage != null && packageName != expectedPackage))
                return AgentPageResult(error = "page_root_unavailable")
            val display = if (displayId != Display.DEFAULT_DISPLAY) service.getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
                ?: return AgentPageResult(error = "virtual_screen_unavailable") else null
            @Suppress("DEPRECATION") val dimensions = display?.let { Point().also(it::getRealSize) }
            val page = JsonObject().apply {
                addProperty("packageName", packageName.take(MAX_FIELD))
                addProperty("windowId", root.windowId)
                if (displayId != Display.DEFAULT_DISPLAY) {
                    addProperty("displayId", displayId)
                    addProperty("displayWidth", dimensions?.x); addProperty("displayHeight", dimensions?.y)
                    addProperty("rotation", display?.rotation)
                    add("windows", requireNotNull(windowData))
                    add("windowBounds", requireNotNull(targetBounds))
                }
                add("root", tree)
                addProperty("complete", budget.complete)
            }
            if (page.toString().toByteArray(Charsets.UTF_8).size > MAX_PAGE_BYTES) {
                return AgentPageResult(error = "page_too_large")
            }
            val signature = MessageDigest.getInstance("SHA-256").digest(page.toString().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return AgentPageResult(JsonObject().apply {
                addProperty("signature", signature)
                add("page", page)
                addProperty("screenshotAvailable", false)
                addProperty("screenshotError", "screenshot_not_implemented")
                addProperty("pageFormat", "android-accessibility-v1")
            })
    }

    /** Submit exactly one action to the session display after a final device-side page check. */
    fun performVirtualGesture(action: AgentActionRequest, plan: AgentVirtualActionPlan, width: Int, height: Int,
                              expectedSignature: String, completed: (Boolean) -> Unit): Boolean {
        if (displayId == Display.DEFAULT_DISPLAY || expectedPackage.isNullOrEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val service = AccessibilityCoreService.instance ?: return false
        val root = service.getActiveWindowRoot(displayId) ?: return false
        var submitted = false
        return try {
            val fresh = captureRoot(service, root).page ?: return false
            val page = fresh.getAsJsonObject("page") ?: return false
            if (fresh.get("signature").asString != expectedSignature || AgentVirtualActionGuard.plan(page, action, width, height) != plan) return false
            val (nodeInfo, path) = findTarget(page.getAsJsonObject("root"), plan.nodeId) ?: return false
            var selected = AccessibilityNodeInfo.obtain(root)
            try {
                for (index in path) {
                    val next = selected.getChild(index) ?: return false
                    selected.recycle(); selected = next
                }
                if (!selected.refresh() || !selected.isVisibleToUser || !selected.isEnabled || selected.isPassword ||
                    selected.windowId != root.windowId || selected.packageName?.toString() != expectedPackage ||
                    selected.isClickable != nodeInfo.get("clickable").asBoolean || selected.isScrollable != nodeInfo.get("scrollable").asBoolean ||
                    selected.isEditable != nodeInfo.get("editable").asBoolean ||
                    selected.className?.toString() != jsonText(nodeInfo, "className") ||
                    selected.viewIdResourceName != jsonText(nodeInfo, "resourceId") ||
                    selected.text?.toString() != jsonText(nodeInfo, "text") ||
                    selected.contentDescription?.toString() != jsonText(nodeInfo, "description") ||
                    selected.childCount != nodeInfo.getAsJsonArray("children").size()) return false
                val actual = Rect().also(selected::getBoundsInScreen)
                if (actual != Rect(plan.target.left, plan.target.top, plan.target.right, plan.target.bottom)) return false
                val again = captureRoot(service, root).page ?: return false
                if (again.get("signature").asString != expectedSignature ||
                    AgentVirtualActionGuard.plan(again.getAsJsonObject("page"), action, width, height) != plan) return false
                if (action.type == "input") {
                    if (!selected.isEditable || action.text == null) return false
                    submitted = true
                    val accepted = try {
                        selected.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
                        })
                    } catch (_: Exception) { false }
                    completed(accepted)
                    return true
                }
                val path = Path().apply {
                    moveTo(plan.fromX.toFloat(), plan.fromY.toFloat())
                    if (plan.fromX != plan.toX || plan.fromY != plan.toY) lineTo(plan.toX.toFloat(), plan.toY.toFloat())
                }
                val gesture = GestureDescription.Builder().setDisplayId(displayId).addStroke(
                    GestureDescription.StrokeDescription(path, 0, if (action.type == "click") 100L else 300L)
                ).build()
                submitted = true
                service.performGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) = completed(true)
                    override fun onCancelled(gestureDescription: GestureDescription?) = completed(false)
                }, Handler(Looper.getMainLooper()))
            } finally { selected.recycle() }
        } catch (_: Exception) { submitted }
        finally { root.recycle() }
    }

    /** The bounds come from two matched OCR results owned by this session, never from the caller. */
    fun performVirtualVisualClick(plan: AgentVirtualActionPlan, width: Int, height: Int,
                                  expectedSignature: String, completed: (Boolean) -> Unit): Boolean =
        performVirtualVisualGesture(plan, null, width, height, expectedSignature, completed)

    fun performVirtualVisualScroll(plan: AgentVirtualActionPlan, direction: String, width: Int, height: Int,
                                   expectedSignature: String, completed: (Boolean) -> Unit): Boolean =
        performVirtualVisualGesture(plan, direction, width, height, expectedSignature, completed)

    private fun performVirtualVisualGesture(plan: AgentVirtualActionPlan, direction: String?, width: Int, height: Int,
                                            expectedSignature: String, completed: (Boolean) -> Unit): Boolean {
        val click = direction == null
        if (displayId == Display.DEFAULT_DISPLAY || expectedPackage.isNullOrEmpty() || Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            (!click && (direction !in setOf("up", "down") || plan.nodeId != "viewport-1")) ||
            (click && (
            !plan.nodeId.matches(Regex("ocr-[1-9][0-9]{0,3}")) || plan.evidence != plan.target ||
            plan.fromX != plan.target.left + (plan.target.right - plan.target.left) / 2 ||
            plan.fromY != plan.target.top + (plan.target.bottom - plan.target.top) / 2 ||
            plan.toX != plan.fromX || plan.toY != plan.fromY))) return false
        val service = AccessibilityCoreService.instance ?: return false
        val root = service.getActiveWindowRoot(displayId) ?: return false
        var submitted = false
        return try {
            repeat(2) {
                val fresh = captureRoot(service, root).page ?: return false
                val page = fresh.getAsJsonObject("page")
                if (fresh.get("signature")?.asString != expectedSignature ||
                    !AgentVirtualVisualGuard.safePage(page, plan.target, width, height) ||
                    (!click && AgentVirtualVisualGuard.scrollGeometry(page, direction, width, height) != plan)) return false
            }
            val path = Path().apply {
                moveTo(plan.fromX.toFloat(), plan.fromY.toFloat())
                if (!click) lineTo(plan.toX.toFloat(), plan.toY.toFloat())
            }
            val gesture = GestureDescription.Builder().setDisplayId(displayId)
                .addStroke(GestureDescription.StrokeDescription(path, 0, if (click) 100L else 300L)).build()
            submitted = true
            service.performGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = completed(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = completed(false)
            }, Handler(Looper.getMainLooper()))
        } catch (_: Exception) { submitted }
        finally { root.recycle() }
    }

    /** Pins platform node identities only for a complete page that remains unchanged during collection. */
    fun captureTargetFrame(observation: JsonObject): AgentTargetFrame? {
        val expected = observation.get("signature")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        val service = AccessibilityCoreService.instance ?: return null
        val root = service.getActiveWindowRoot() ?: return null
        val identities = LinkedHashMap<List<Int>, AgentNodeIdentity>()
        var transferred = false
        return try {
            val beforeWindows = windowEvidence(service) ?: return null
            val initial = captureRoot(service, root).page ?: return null
            if (initial.get("signature").asString != expected || !initial.getAsJsonObject("page").get("complete").asBoolean) return null
            fun collect(node: AccessibilityNodeInfo, path: List<Int>): Boolean {
                if (path.size > MAX_DEPTH || identities.size >= MAX_NODES) return false
                identities[path] = AndroidNodeIdentity(AccessibilityNodeInfo.obtain(node))
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: return false
                    try { if (!collect(child, path + index)) return false } finally { child.recycle() }
                }
                return true
            }
            if (!collect(root, emptyList())) return null
            val after = captureRoot(service, root).page ?: return null
            val afterWindows = windowEvidence(service) ?: return null
            if (after.get("signature").asString != expected || beforeWindows != afterWindows) return null
            val frame = AgentTargetFrame(initial.getAsJsonObject("page"), expected, identities, afterWindows)
            transferred = true
            frame
        } catch (_: Exception) { null }
        finally {
            if (!transferred) identities.values.forEach { runCatching { it.close() } }
            root.recycle()
        }
    }

    private fun windowEvidence(service: AccessibilityCoreService): List<AgentWindowEvidence>? {
        val all = windows(service)
        return try {
            if (all.isEmpty()) return null
            all.map { window ->
                val bounds = Rect().also(window::getBoundsInScreen)
                val root = window.root
                val packageName = try { root?.packageName?.toString() } finally { root?.recycle() }
                AgentWindowEvidence(window.id, window.type, window.layer, window.isActive, window.isFocused,
                    AgentBounds(bounds.left, bounds.top, bounds.right, bounds.bottom), packageName)
            }.sortedBy { it.id }
        } catch (_: Exception) { null }
        finally { all.forEach { it.recycle() } }
    }

    private class AndroidNodeIdentity(private val node: AccessibilityNodeInfo) : AgentNodeIdentity {
        override fun sameNode(other: AgentNodeIdentity) = other is AndroidNodeIdentity && node == other.node
        override val packageName get() = node.packageName?.toString()
        override fun close() = node.recycle()
    }

    /** Captures and resolves from the same framework root; caller serializes this with cancellation. */
    fun performNode(action: AgentActionRequest, expectedSignature: String, completed: (Boolean) -> Unit): Boolean {
        val service = AccessibilityCoreService.instance ?: return false
        val root = service.getActiveWindowRoot() ?: return false
        var gestureDispatchAttempted = false
        return try {
            val fresh = captureRoot(service, root).page ?: return false
            val page = fresh.getAsJsonObject("page") ?: return false
            if (fresh.get("signature").asString != expectedSignature || !page.get("complete").asBoolean) return false
            val tree = page.getAsJsonObject("root") ?: return false
            val target = findTarget(tree, action.nodeId ?: if (action.type == "scroll") tree.get("nodeId").asString else return false) ?: return false
            val nodeInfo = target.first
            val path = target.second
            if (!nodeInfo.get("visible").asBoolean || !nodeInfo.get("enabled").asBoolean) return false
            val bounds = rect(nodeInfo.getAsJsonObject("bounds")) ?: return false
            // Code security: no coordinates supplied by the caller; reject unknown or overlapping targets.
            if (bounds.isEmpty || hasOverlappingPeer(tree, path, bounds)) return false
            val gesturePath = if (action.type == "longClick" || action.type == "scroll") gesturePath(action, bounds) ?: return false else null
            val safetyArea = gesturePath?.second ?: bounds
            if (!windowSafe(service, root.windowId, safetyArea)) return false
            var selected = AccessibilityNodeInfo.obtain(root)
            try {
                for (index in path) {
                    val next = selected.getChild(index) ?: return false
                    selected.recycle()
                    selected = next
                }
                if (!selected.refresh() || !selected.isVisibleToUser || !selected.isEnabled || selected.windowId != root.windowId) return false
                // Code security: a validated path may not be rebound to a replacement platform node.
                if (action.targetIdentity != null && (!AndroidNodeIdentity(selected).sameNode(action.targetIdentity) ||
                    selected.packageName?.toString() != action.targetIdentity.packageName)) return false
                if (action.targetIdentity != null && (selected.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK } ||
                    selected.childCount != nodeInfo.getAsJsonArray("children").size())) return false
                if (selected.isPassword != nodeInfo.get("password").asBoolean ||
                    selected.isClickable != nodeInfo.get("clickable").asBoolean ||
                    selected.isLongClickable != nodeInfo.get("longClickable").asBoolean ||
                    selected.isEditable != nodeInfo.get("editable").asBoolean ||
                    selected.isScrollable != nodeInfo.get("scrollable").asBoolean ||
                    selected.className?.toString() != jsonText(nodeInfo, "className") ||
                    selected.viewIdResourceName != jsonText(nodeInfo, "resourceId") ||
                    (!selected.isPassword && (selected.text?.toString() != jsonText(nodeInfo, "text") ||
                        selected.contentDescription?.toString() != jsonText(nodeInfo, "description")))) return false
                val actualBounds = Rect().also(selected::getBoundsInScreen)
                if (actualBounds != bounds || !windowSafe(service, root.windowId, safetyArea)) return false
                if (captureRoot(service, root).page?.get("signature")?.asString != expectedSignature) return false
                when (action.type) {
                    "click", "input" -> {
                        val success = if (action.type == "click") selected.isClickable && selected.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            else selected.isEditable && selected.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text) })
                        if (success) completed(true)
                        success
                    }
                    "longClick", "scroll" -> {
                        val duration = if (action.type == "longClick") action.durationMs else 300L
                        val gesture = GestureDescription.Builder().addStroke(
                            GestureDescription.StrokeDescription(requireNotNull(gesturePath).first, 0, duration)
                        ).build()
                        gestureDispatchAttempted = true
                        service.performGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) = completed(true)
                            override fun onCancelled(gestureDescription: GestureDescription?) = completed(false)
                        }, Handler(Looper.getMainLooper()))
                    }
                    else -> false
                }
            } finally { selected.recycle() }
        } catch (_: Exception) {
            // Code security: an exception after submission has an unknown outcome; retain the lease until a callback.
            gestureDispatchAttempted
        }
        finally { root.recycle() }
    }

    private fun gesturePath(action: AgentActionRequest, bounds: Rect): Pair<Path, Rect>? {
        if (bounds.width() < 4 || bounds.height() < 4) return null
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        var fromX = cx; var fromY = cy; var toX = cx; var toY = cy
        if (action.type == "scroll") {
            val horizontal = action.direction == "left" || action.direction == "right"
            val available = if (horizontal) bounds.width() - 2 else bounds.height() - 2
            val distance = (available.toLong() * action.distance / 100).toInt().coerceAtLeast(1)
            if (horizontal) {
                fromX = cx - distance / 2; toX = fromX + distance
                if (action.direction == "left") { val swap = fromX; fromX = toX; toX = swap }
            } else {
                fromY = cy - distance / 2; toY = fromY + distance
                if (action.direction == "up") { val swap = fromY; fromY = toY; toY = swap }
            }
        }
        val path = Path().apply { moveTo(fromX.toFloat(), fromY.toFloat()); if (fromX != toX || fromY != toY) lineTo(toX.toFloat(), toY.toFloat()) }
        return path to Rect(minOf(fromX, toX), minOf(fromY, toY), maxOf(fromX, toX) + 1, maxOf(fromY, toY) + 1)
    }

    private fun findTarget(node: JsonObject, id: String, path: List<Int> = emptyList()): Pair<JsonObject, List<Int>>? {
        if (node.get("nodeId")?.asString == id) return node to path
        val children = node.getAsJsonArray("children") ?: return null
        children.forEachIndexed { index, child -> findTarget(child.asJsonObject, id, path + index)?.let { return it } }
        return null
    }

    private fun hasOverlappingPeer(node: JsonObject, targetPath: List<Int>, target: Rect, path: List<Int> = emptyList()): Boolean {
        val ancestor = targetPath.take(path.size) == path
        val descendant = path.take(targetPath.size) == targetPath
        if (!ancestor && !descendant && node.get("visible")?.asBoolean == true &&
            (node.get("clickable")?.asBoolean == true || node.get("editable")?.asBoolean == true)) {
            val bounds = rect(node.getAsJsonObject("bounds")) ?: return true
            if (Rect.intersects(bounds, target)) return true
        }
        val children = node.getAsJsonArray("children") ?: return true
        return children.withIndex().any { (index, child) -> hasOverlappingPeer(child.asJsonObject, targetPath, target, path + index) }
    }

    private fun windowSafe(service: AccessibilityCoreService, windowId: Int, target: Rect): Boolean {
        val windows = windows(service)
        return try {
            val active = windows.singleOrNull { it.id == windowId && it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?: return false
            val activeBounds = Rect().also(active::getBoundsInScreen)
            if (!activeBounds.contains(target)) return false
            windows.none { other ->
                if (other.id == windowId || other.layer < active.layer) false
                else {
                    val bounds = Rect().also(other::getBoundsInScreen)
                    bounds.isEmpty || Rect.intersects(bounds, target)
                }
            }
        } finally { windows.forEach { it.recycle() } }
    }

    private fun rect(value: JsonObject?): Rect? = try {
        value?.let { Rect(it.get("left").asInt, it.get("top").asInt, it.get("right").asInt, it.get("bottom").asInt) }
    } catch (_: Exception) { null }

    private fun jsonText(node: JsonObject, name: String): String? = node.get(name)?.takeUnless { it.isJsonNull }?.asString

    private class Budget(var count: Int = 0, var chars: Int = 0, var complete: Boolean = true)

    private fun node(value: AccessibilityNodeInfo, depth: Int, budget: Budget, ancestorPassword: Boolean = false): JsonObject? {
        if (depth > MAX_DEPTH || budget.count >= MAX_NODES) { budget.complete = false; return null }
        val nodeId = "node-${++budget.count}"
        val bounds = Rect().also(value::getBoundsInScreen)
        fun text(v: CharSequence?): String? {
            if (v == null) return null
            val raw = v.toString()
            val remaining = MAX_TEXT_CHARS - budget.chars
            val limit = minOf(MAX_FIELD, remaining.coerceAtLeast(0))
            if (raw.length > limit) budget.complete = false
            return raw.take(limit).also { budget.chars += it.length }
        }
        val password = ancestorPassword || value.isPassword
        val result = JsonObject().apply {
            addProperty("nodeId", nodeId)
            addProperty("className", text(value.className))
            addProperty("resourceId", text(value.viewIdResourceName))
            // Code security: UI automation needs non-password text; it may contain personal data and is owner-gated.
            if (!password) {
                addProperty("text", text(value.text))
                addProperty("description", text(value.contentDescription))
            }
            addProperty("password", password)
            addProperty("visible", value.isVisibleToUser)
            addProperty("enabled", value.isEnabled)
            addProperty("clickable", value.isClickable)
            addProperty("longClickable", value.isLongClickable)
            addProperty("editable", value.isEditable)
            addProperty("scrollable", value.isScrollable)
            addProperty("focused", value.isFocused)
            addProperty("checked", value.isChecked)
            add("bounds", JsonObject().apply {
                addProperty("left", bounds.left); addProperty("top", bounds.top)
                addProperty("right", bounds.right); addProperty("bottom", bounds.bottom)
            })
        }
        val children = JsonArray()
        for (index in 0 until value.childCount) {
            val child = value.getChild(index)
            if (child == null) { budget.complete = false; continue }
            try { node(child, depth + 1, budget, password)?.let(children::add) }
            finally { child.recycle() }
            if (budget.count >= MAX_NODES) { if (index + 1 < value.childCount) budget.complete = false; break }
        }
        result.add("children", children)
        return result
    }

    companion object {
        private const val MAX_DEPTH = 40
        private const val MAX_NODES = 750
        private const val MAX_FIELD = 1_000
        private const val MAX_TEXT_CHARS = 24_000
        private const val MAX_PAGE_BYTES = 96 * 1024
    }
}
