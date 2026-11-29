package com.alipay.pi.workflow.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.accessibility.OcrStatus
import com.google.gson.JsonArray
import com.google.gson.JsonObject

/** OCR is informational until a separately verified action binds a target to current pixels. */
internal object AgentVirtualOcr {
    suspend fun recognize(source: Bitmap, page: JsonObject, engine: LocalScreenOcr): JsonObject? {
        val width = source.width; val height = source.height
        val areas = masks(page, width, height) ?: return null
        val masked = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(masked)
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(source, areas.first, areas.first, null)
            val black = Paint().apply { color = Color.BLACK }
            areas.second.forEach { canvas.drawRect(it, black) }
            val result = engine.recognize(masked)
            if (result.status != OcrStatus.COMPLETE || result.lines.size > 200) return null
            val lines = JsonArray(); var chars = 0
            val seen = mutableSetOf<String>()
            for (line in result.lines) {
                val box = line.bounds
                val value = line.text.trim()
                if (value.isEmpty() || value.length > 512 || !areas.first.contains(box) ||
                    areas.second.any { Rect.intersects(it, box) }) continue
                chars += value.length
                if (chars > 24_000) return null
                val key = "$value\u0000${box.left},${box.top},${box.right},${box.bottom}"
                if (!seen.add(key)) continue
                lines.add(JsonObject().apply {
                    addProperty("lineId", "ocr-${lines.size() + 1}")
                    addProperty("text", value)
                    add("bounds", JsonObject().apply {
                        addProperty("left", box.left); addProperty("top", box.top)
                        addProperty("right", box.right); addProperty("bottom", box.bottom)
                    })
                    addProperty("pixelsMatch", true); addProperty("protected", false)
                })
            }
            return JsonObject().apply {
                addProperty("current", true); addProperty("freshness", "current")
                addProperty("requiresActionRevalidation", true); add("lines", lines)
            }
        } finally { masked.recycle() }
    }

    internal fun masks(page: JsonObject, width: Int, height: Int): Pair<Rect, List<Rect>>? {
      return try {
        if (width <= 0 || height <= 0 || page.get("complete")?.asBoolean != true ||
            page.get("displayId")?.asInt?.let { it > 0 } != true ||
            page.get("displayWidth")?.asInt != width || page.get("displayHeight")?.asInt != height) return null
        fun rect(item: JsonObject?): Rect? = item?.let {
            Rect(it.get("left").asInt, it.get("top").asInt, it.get("right").asInt, it.get("bottom").asInt)
        }?.takeIf { !it.isEmpty && it.left >= 0 && it.top >= 0 && it.right <= width && it.bottom <= height }
        val windows = page.getAsJsonArray("windows")?.map { it.asJsonObject } ?: return null
        if (windows.isEmpty() || windows.size > 64 || windows.map { it.get("id").asInt }.distinct().size != windows.size) return null
        val id = page.get("windowId").asInt
        val target = windows.singleOrNull { it.get("id").asInt == id && it.get("type").asInt == 1 } ?: return null
        val active = rect(target.getAsJsonObject("bounds")) ?: return null
        val protected = mutableListOf<Rect>()
        for (window in windows) {
            val bounds = rect(window.getAsJsonObject("bounds")) ?: return null
            if (window.get("id").asInt != id && bounds.intersect(active)) protected.add(bounds)
        }
        var count = 0
        fun visit(node: JsonObject, depth: Int, inherited: Boolean): Boolean {
            if (++count > 750 || depth > 40) return false
            val password = node.get("password")?.asBoolean ?: return false
            if (password || inherited) {
                val box = rect(node.getAsJsonObject("bounds")) ?: return false
                if (box.intersect(active)) protected.add(box)
            }
            val children = node.getAsJsonArray("children") ?: return false
            return children.all { visit(it.asJsonObject, depth + 1, password || inherited) }
        }
        if (!visit(page.getAsJsonObject("root") ?: return null, 0, false)) return null
        active to protected
      } catch (_: Exception) { null }
    }
}
