package com.alipay.pi.workflow.agent

import com.google.gson.JsonObject
import com.google.gson.JsonArray
import java.security.MessageDigest

/** Matches only unique device-recognized OCR lines; request data never supplies coordinates. */
internal object AgentVirtualVisualGuard {
    fun progressSignature(treeSignature: String?, ocr: JsonObject?): String? {
        return try {
        if (treeSignature.isNullOrEmpty() || ocr?.get("current")?.asBoolean != true ||
            ocr.get("freshness")?.asString != "current") return null
        val lines = ocr.getAsJsonArray("lines") ?: return null
        if (lines.size() > 200) return null
        val visible = lines.mapNotNull { element ->
            val line = element.asJsonObject
            val text = line.get("text")?.asString
            val box = bounds(line.getAsJsonObject("bounds"))
            if (line.get("pixelsMatch")?.asBoolean != true || line.get("protected")?.asBoolean != false ||
                text.isNullOrBlank() || text.length > 4096 || box == null) null
            else "${box.left}:${box.top}:${box.right}:${box.bottom}:$text"
        }.sorted()
        if (visible.isEmpty()) return null
        val values = JsonArray().apply { visible.forEach(::add) }
        MessageDigest.getInstance("SHA-256").digest("$treeSignature\n$values".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } catch (_: Exception) { null }
    }

    fun scrollPlan(page: JsonObject, ocr: JsonObject?, direction: String?, width: Int, height: Int): AgentVirtualActionPlan? {
        return try {
            if (ocr?.get("current")?.asBoolean != true || ocr.get("freshness")?.asString != "current") return null
            val lines = ocr.getAsJsonArray("lines") ?: return null
            if (lines.size() > 200 || lines.none { line ->
                    val item = line.asJsonObject
                    item.get("pixelsMatch")?.asBoolean == true && item.get("protected")?.asBoolean == false &&
                        !item.get("text")?.asString.isNullOrBlank()
                }) return null
            scrollGeometry(page, direction, width, height)
        } catch (_: Exception) { null }
    }

    fun scrollGeometry(page: JsonObject, direction: String?, width: Int, height: Int): AgentVirtualActionPlan? {
        return try {
            if (direction !in setOf("up", "down")) return null
            val root = page.getAsJsonObject("root") ?: return null
            if (root.getAsJsonArray("children")?.size() != 0 || root.get("password")?.asBoolean != false ||
                root.get("clickable")?.asBoolean != false || root.get("scrollable")?.asBoolean != false ||
                root.get("editable")?.asBoolean != false || root.get("text")?.takeUnless { it.isJsonNull }?.asString?.isNotEmpty() == true ||
                root.get("description")?.takeUnless { it.isJsonNull }?.asString?.isNotEmpty() == true) return null
            val windows = page.getAsJsonArray("windows") ?: return null
            val window = windows.map { it.asJsonObject }.singleOrNull { it.get("id").asInt == page.get("windowId").asInt } ?: return null
            val b = bounds(window.getAsJsonObject("bounds")) ?: return null
            val w = b.right - b.left; val h = b.bottom - b.top
            if (w < 100 || h < 200) return null
            val area = AgentBounds(b.left + w * 2 / 5, b.top + h / 4, b.right - w * 2 / 5, b.bottom - h / 4)
            if (!safePage(page, area, width, height)) return null
            val x = area.left + (area.right - area.left) / 2
            val fromY = if (direction == "up") area.bottom - 1 else area.top
            val toY = if (direction == "up") area.top else area.bottom - 1
            AgentVirtualActionPlan("viewport-1", area, area, x, fromY, x, toY)
        } catch (_: Exception) { null }
    }

    fun plan(page: JsonObject, before: JsonObject?, after: JsonObject?, id: String, width: Int, height: Int): AgentVirtualActionPlan? {
        return try {
            if (!id.matches(Regex("ocr-[1-9][0-9]{0,3}"))) return null
            fun lines(ocr: JsonObject?): List<JsonObject>? {
                if (ocr?.get("current")?.asBoolean != true || ocr.get("freshness")?.asString != "current") return null
                return ocr.getAsJsonArray("lines")?.takeIf { it.size() <= 200 }?.map { it.asJsonObject }
            }
            val old = lines(before) ?: return null
            val fresh = lines(after) ?: return null
            val selected = old.singleOrNull { it.get("lineId")?.asString == id } ?: return null
            val text = selected.get("text")?.asString?.takeIf { it.isNotBlank() && it.length <= 512 } ?: return null
            if (old.count { it.get("text")?.asString == text } != 1 || fresh.count { it.get("text")?.asString == text } != 1) return null
            val current = fresh.single { it.get("text")?.asString == text }
            if (listOf(selected, current).any { it.get("pixelsMatch")?.asBoolean != true || it.get("protected")?.asBoolean != false }) return null
            val target = bounds(selected.getAsJsonObject("bounds")) ?: return null
            if (target != bounds(current.getAsJsonObject("bounds")) || !safePage(page, target, width, height)) return null
            val x = target.left + (target.right - target.left) / 2
            val y = target.top + (target.bottom - target.top) / 2
            AgentVirtualActionPlan(id, target, target, x, y, x, y)
        } catch (_: Exception) { null }
    }

    fun safePage(page: JsonObject, target: AgentBounds, width: Int, height: Int): Boolean {
        return try {
            fun inside(box: AgentBounds) = box.valid && box.left >= 0 && box.top >= 0 && box.right <= width && box.bottom <= height
            if (width <= 0 || height <= 0 || !inside(target) || page.get("complete")?.asBoolean != true ||
                page.get("displayId")?.asInt?.let { it > 0 } != true || page.get("rotation")?.asInt !in 0..3 ||
                page.get("displayWidth")?.asInt != width || page.get("displayHeight")?.asInt != height) return false
            val windows = page.getAsJsonArray("windows")?.map { it.asJsonObject } ?: return false
            if (windows.isEmpty() || windows.size > 64 || windows.map { it.get("id").asInt }.distinct().size != windows.size) return false
            val id = page.get("windowId").asInt
            val active = windows.singleOrNull { it.get("id").asInt == id && it.get("type").asInt == 1 } ?: return false
            val activeBounds = bounds(active.getAsJsonObject("bounds")) ?: return false
            if (!inside(activeBounds) || !activeBounds.contains(target)) return false
            val layer = active.get("layer").asInt
            for (window in windows) {
                val box = bounds(window.getAsJsonObject("bounds")) ?: return false
                if (!inside(box)) return false
                if (window.get("id").asInt != id && window.get("layer").asInt >= layer && box.intersects(target)) return false
            }
            var count = 0
            fun visit(node: JsonObject, depth: Int): Boolean {
                if (++count > 750 || depth > 40) return false
                val password = node.get("password")?.asBoolean ?: return false
                val visible = node.get("visible")?.asBoolean ?: return false
                val enabled = node.get("enabled")?.asBoolean ?: return false
                val clickable = node.get("clickable")?.asBoolean ?: return false
                if (password || (visible && (!enabled || clickable))) {
                    val box = bounds(node.getAsJsonObject("bounds")) ?: return false
                    if (box.intersects(target)) return false
                }
                val children = node.getAsJsonArray("children") ?: return false
                return children.all { visit(it.asJsonObject, depth + 1) }
            }
            visit(page.getAsJsonObject("root") ?: return false, 0)
        } catch (_: Exception) { false }
    }

    private fun bounds(value: JsonObject?): AgentBounds? = value?.let {
        AgentBounds(it.get("left").asInt, it.get("top").asInt, it.get("right").asInt, it.get("bottom").asInt)
    }?.takeIf { it.valid }
}
