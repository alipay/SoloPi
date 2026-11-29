package com.alipay.pi.workflow.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentVirtualOcrInstrumentedTest {
    private fun box(l: Int, t: Int, r: Int, b: Int) = JsonObject().apply {
        addProperty("left", l); addProperty("top", t); addProperty("right", r); addProperty("bottom", b)
    }
    private fun page() = JsonObject().apply {
        addProperty("displayId", 4); addProperty("windowId", 2); addProperty("complete", true)
        addProperty("displayWidth", 800); addProperty("displayHeight", 400)
        add("windows", JsonArray().apply { add(JsonObject().apply {
            addProperty("id", 2); addProperty("type", 1); add("bounds", box(0, 0, 800, 400))
        }) })
        add("root", JsonObject().apply {
            addProperty("password", false); add("children", JsonArray().apply { add(JsonObject().apply {
                addProperty("password", true); add("bounds", box(0, 190, 800, 300)); add("children", JsonArray())
            }) })
        })
    }

    @Test fun recognizesVisibleTextAndMasksPasswordAndOtherWindow() = runBlocking {
        val page = page()
        page.getAsJsonArray("windows").add(JsonObject().apply {
            addProperty("id", 3); addProperty("type", 1); add("bounds", box(0, 300, 800, 400))
        })
        val bitmap = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap); canvas.drawColor(Color.WHITE)
            val paint = Paint().apply { color = Color.BLACK; textSize = 58f; isAntiAlias = true }
            canvas.drawText("VISIBLE ALPHA", 30f, 100f, paint)
            canvas.drawText("HIDDEN PASSWORD", 30f, 260f, paint)
            canvas.drawText("OTHER WINDOW", 30f, 370f, paint)
            val result = AgentVirtualOcr.recognize(bitmap, page, LocalScreenOcr())
            assertNotNull(result)
            val text = result!!.getAsJsonArray("lines").map { it.asJsonObject.get("text").asString }.joinToString(" ")
            assertTrue(text, text.contains("VISIBLE", ignoreCase = true))
            assertFalse(text, text.contains("PASSWORD", ignoreCase = true))
            assertFalse(text, text.contains("OTHER", ignoreCase = true))
            assertTrue(result.get("requiresActionRevalidation").asBoolean)
            page.addProperty("complete", false)
            assertNull(AgentVirtualOcr.masks(page, 800, 400))
        } finally { bitmap.recycle() }
    }
}
