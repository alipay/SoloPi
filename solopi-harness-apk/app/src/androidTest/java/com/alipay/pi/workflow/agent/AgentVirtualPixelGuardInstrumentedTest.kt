package com.alipay.pi.workflow.agent

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbManager
import com.google.gson.JsonObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentVirtualPixelGuardInstrumentedTest {
    @Test fun comparisonUsesOwnedVerifiedFilesAndRejectsChangedOrBlackTargets() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val session = "agent-session-${UUID.randomUUID()}"
        val directory = File(context.cacheDir, "harness_exports/agent/$session")
        val files = mutableListOf<File>()
        fun image(background: Int, changedX: Int? = null, changedY: Int? = null): JsonObject {
            val bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
            // Startup retention cleanup can remove an empty directory between creation and use.
            val file = (1..10).firstNotNullOfOrNull {
                directory.mkdirs()
                runCatching { File.createTempFile("observation-", ".png", directory) }.getOrNull()
            }!!.also(files::add)
            try {
                bitmap.eraseColor(background)
                if (changedX != null && changedY != null) bitmap.setPixel(changedX, changedY, Color.RED)
                file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { bitmap.recycle() }
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return JsonObject().apply {
                addProperty("relative_path", screenshotRelativePath(context.cacheDir, file))
                addProperty("byte_size", bytes.size); addProperty("sha256", hash)
                addProperty("width", 20); addProperty("height", 20)
                addProperty("frame_uptime_ms", 123L)
            }
        }
        try {
            val store = AgentScreenshotStore(context, AdbManager(context))
            val before = image(Color.WHITE); val same = image(Color.WHITE)
            val changedOutside = image(Color.WHITE, 18, 18); val changedInside = image(Color.WHITE, 3, 3)
            val black = image(Color.BLACK)
            val region = AgentBounds(1, 1, 10, 10)
            assertTrue(store.compareVirtualRegions(session, before, same, region))
            assertTrue(store.compareVirtualRegions(session, before, changedOutside, region))
            assertFalse(store.compareVirtualRegions(session, before, changedInside, region))
            assertTrue(store.compareVirtualRegionBatch(session, before, changedOutside, listOf(region, AgentBounds(11, 11, 15, 15))))
            assertFalse(store.compareVirtualRegionBatch(session, before, changedOutside, listOf(region, AgentBounds(16, 16, 20, 20))))
            assertFalse(store.compareVirtualRegions(session, black, black, region))
            assertFalse(store.compareVirtualRegions(session, before, same.deepCopy().apply { addProperty("sha256", "wrong") }, region))
            assertFalse(store.compareVirtualRegions(session, before, same.deepCopy().apply { addProperty("relative_path", "../other.png") }, region))
            assertFalse(store.compareVirtualRegions(session, before, same, AgentBounds(0, 0, 21, 20)))
            val preview = store.virtualPreview(session, before)!!
            assertEquals(123L, preview.get("frameUptimeMs").asLong)
            val previewBytes = Base64.decode(preview.get("image").asString, Base64.NO_WRAP)
            val thumbnail = BitmapFactory.decodeByteArray(previewBytes, 0, previewBytes.size)
            try { assertEquals(20, thumbnail.width); assertEquals(20, thumbnail.height) } finally { thumbnail.recycle() }
            assertNull(store.virtualPreview(session, same.deepCopy().apply { addProperty("sha256", "wrong") }))
        } finally {
            files.forEach { file -> assertTrue("Failed to remove fixture ${file.name}", !file.exists() || file.delete()) }
            assertTrue("Failed to remove fixture directory", !directory.exists() || directory.delete())
        }
    }
}
