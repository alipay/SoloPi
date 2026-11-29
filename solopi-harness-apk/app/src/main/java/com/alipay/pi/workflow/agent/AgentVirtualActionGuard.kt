package com.alipay.pi.workflow.agent

import com.google.gson.JsonObject

internal data class AgentVirtualActionPlan(
    val nodeId: String, val target: AgentBounds, val evidence: AgentBounds,
    val fromX: Int, val fromY: Int, val toX: Int, val toY: Int
)

/** Derives gestures only from a complete, session-owned page and validated display geometry. */
internal object AgentVirtualActionGuard {
    fun plan(page: JsonObject, action: AgentActionRequest, width: Int, height: Int): AgentVirtualActionPlan? {
      return try {
        if (width <= 0 || height <= 0 || page.get("displayWidth")?.asInt != width || page.get("displayHeight")?.asInt != height ||
            page.get("rotation")?.asInt !in 0..3 || page.get("complete")?.asBoolean != true ||
            page.get("displayId")?.asInt?.let { it > 0 } != true || action.nodeId.isNullOrEmpty() ||
            action.type !in setOf("click", "scroll", "input")) return null
        val windows = page.getAsJsonArray("windows") ?: return null
        if (windows.size() == 0 || windows.size() > 64) return null
        val windowId = page.get("windowId").asInt
        val windowList = windows.map { it.asJsonObject }
        if (windowList.map { it.get("id").asInt }.distinct().size != windowList.size) return null
        val targetWindow = windowList.singleOrNull { it.get("id").asInt == windowId && it.get("type").asInt == 1 } ?: return null
        val windowBounds = bounds(targetWindow.getAsJsonObject("bounds")) ?: return null
        if (!inside(windowBounds, width, height)) return null
        val root = page.getAsJsonObject("root") ?: return null
        val nodes = ArrayList<Pair<JsonObject, List<Int>>>()
        fun visit(node: JsonObject, path: List<Int>) {
            if (nodes.size >= 750 || path.size > 40) throw IllegalArgumentException()
            nodes.add(node to path)
            node.getAsJsonArray("children").forEachIndexed { index, child -> visit(child.asJsonObject, path + index) }
        }
        visit(root, emptyList())
        val target = nodes.singleOrNull { it.first.get("nodeId")?.asString == action.nodeId } ?: return null
        val node = target.first
        if (nodes.any { (ancestor, path) -> target.second.take(path.size) == path && ancestor.get("password")?.asBoolean != false }) return null
        if (node.get("visible")?.asBoolean != true || node.get("enabled")?.asBoolean != true ||
            node.get("password")?.asBoolean != false ||
            (action.type == "click" && node.get("clickable")?.asBoolean != true) ||
            (action.type == "input" && node.get("editable")?.asBoolean != true) ||
            (action.type == "scroll" && node.get("scrollable")?.asBoolean != true)) return null
        val rect = bounds(node.getAsJsonObject("bounds")) ?: return null
        if (!inside(rect, width, height) || !windowBounds.contains(rect) || rect.right - rect.left < 4 || rect.bottom - rect.top < 4) return null
        val centerX = rect.left + (rect.right - rect.left) / 2
        val centerY = rect.top + (rect.bottom - rect.top) / 2
        var fromX = centerX; var fromY = centerY; var toX = centerX; var toY = centerY
        if (action.type == "scroll") {
            val xLow = rect.left + (rect.right - rect.left) / 5; val xHigh = rect.right - 1 - (rect.right - rect.left) / 5
            val yLow = rect.top + (rect.bottom - rect.top) / 5; val yHigh = rect.bottom - 1 - (rect.bottom - rect.top) / 5
            when (action.direction) {
                "up" -> { fromY = yHigh; toY = yLow }
                "down" -> { fromY = yLow; toY = yHigh }
                "left" -> { fromX = xHigh; toX = xLow }
                "right" -> { fromX = xLow; toX = xHigh }
                else -> return null
            }
            if (fromX == toX && fromY == toY) return null
        }
        val mx = maxOf(1, (rect.right - rect.left) / 20); val my = maxOf(1, (rect.bottom - rect.top) / 20)
        val evidence = if (action.type != "scroll") rect else AgentBounds(
            maxOf(rect.left, minOf(fromX, toX) - mx), maxOf(rect.top, minOf(fromY, toY) - my),
            minOf(rect.right, maxOf(fromX, toX) + mx + 1), minOf(rect.bottom, maxOf(fromY, toY) + my + 1))
        val layer = targetWindow.get("layer").asInt
        for (window in windowList) {
            val box = bounds(window.getAsJsonObject("bounds")) ?: return null
            if (!inside(box, width, height)) return null
            if (window.get("id").asInt != windowId && window.get("layer").asInt >= layer && box.intersects(evidence)) return null
        }
        for ((other, path) in nodes) {
            if (path == target.second || target.second.take(path.size) == path || path.take(target.second.size) == target.second) continue
            if (other.get("visible")?.asBoolean == true && (other.get("clickable")?.asBoolean == true || other.get("editable")?.asBoolean == true)) {
                val box = bounds(other.getAsJsonObject("bounds")) ?: return null
                if (box.intersects(evidence)) return null
            }
        }
        AgentVirtualActionPlan(action.nodeId, rect, evidence, fromX, fromY, toX, toY)
      } catch (_: Exception) { null }
    }

    private fun bounds(value: JsonObject?): AgentBounds? = value?.let {
        AgentBounds(it.get("left").asInt, it.get("top").asInt, it.get("right").asInt, it.get("bottom").asInt)
    }?.takeIf { it.valid }

    private fun inside(box: AgentBounds, width: Int, height: Int) =
        box.valid && box.left >= 0 && box.top >= 0 && box.right <= width && box.bottom <= height
}
