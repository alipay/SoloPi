package com.alipay.pi.workflow.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.LocalScreenOcr
import com.alipay.pi.service.adb.AdbFallbackExecutor
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.skill.builtin.CodeSandbox
import com.google.gson.JsonObject
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

internal data class AgentScreenshotArtifact(val file: File, val metadata: JsonObject)
internal data class AgentScreenshotResult(val artifact: AgentScreenshotArtifact? = null, val error: String? = null)
internal interface AgentScreenshotSource {
    suspend fun capture(sessionId: String): AgentScreenshotResult
    val mainCaptureAvailable: Boolean get() = true
    val supportsVirtual: Boolean get() = false
    val supportsVirtualOcr: Boolean get() = false
    suspend fun captureVirtual(sessionId: String, displayId: Int, bounds: AgentBounds): AgentScreenshotResult =
        AgentScreenshotResult(error = "virtual_screenshot_unavailable")
    fun compareVirtualRegions(sessionId: String, before: JsonObject, after: JsonObject, region: AgentBounds): Boolean = false
    fun compareVirtualRegionBatch(sessionId: String, before: JsonObject, after: JsonObject, regions: List<AgentBounds>): Boolean = false
    suspend fun recognizeVirtual(sessionId: String, image: JsonObject, page: JsonObject): JsonObject? = null
    fun virtualPreview(sessionId: String, image: JsonObject): JsonObject? = null
    fun discard(artifact: AgentScreenshotArtifact)
}

/** Session-owned screenshots; callers receive only an opaque, DUMP-protected artifact path. */
@Singleton
internal class AgentScreenshotStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager
) : AgentScreenshotSource {
    private val lock = Any()
    private val ocr = LocalScreenOcr()
    override val supportsVirtual = true
    override val supportsVirtualOcr = true
    override val mainCaptureAvailable: Boolean
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) AccessibilityCoreService.isRunning() else adb.isLocalConnected

    override suspend fun capture(sessionId: String): AgentScreenshotResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !adb.isLocalConnected) {
            return AgentScreenshotResult(error = "local_adb_required")
        }
        val bytes = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) accessibilityPng()
            else AdbFallbackExecutor(adb, context).takeScreenshot(localOnly = true)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
            ?: return AgentScreenshotResult(error = "screen_capture_failed")
        return save(sessionId, bytes, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "accessibility" else "adb")
    }

    override suspend fun captureVirtual(sessionId: String, displayId: Int, bounds: AgentBounds): AgentScreenshotResult {
        if (displayId <= 0 || !bounds.valid) return AgentScreenshotResult(error = "virtual_window_unavailable")
        val frameUptime = SystemClock.uptimeMillis()
        val bitmap = try { AccessibilityCoreService.instance?.takeScreenshotAsync(displayId) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
            ?: return AgentScreenshotResult(error = "virtual_screenshot_unavailable")
        var software: Bitmap? = null
        return try {
            if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.width.toLong() * bitmap.height > MAX_PIXELS ||
                bounds.left < 0 || bounds.top < 0 || bounds.right > bitmap.width || bounds.bottom > bitmap.height)
                return AgentScreenshotResult(error = "virtual_window_unavailable")
            val source = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false).also { software = it } else bitmap
            // Code security: never publish a protected or entirely black target window as a usable observation.
            if (allBlack(source, bounds)) return AgentScreenshotResult(error = "virtual_protected_or_blank_frame")
            val bytes = encode(source) ?: return AgentScreenshotResult(error = "screen_capture_invalid")
            save(sessionId, bytes, "accessibility-virtual").also { it.artifact?.metadata?.addProperty("frame_uptime_ms", frameUptime) }
        } catch (_: Exception) { AgentScreenshotResult(error = "virtual_screenshot_unavailable") }
        finally { software?.recycle(); bitmap.recycle() }
    }

    private fun save(sessionId: String, bytes: ByteArray, method: String): AgentScreenshotResult {
        val dimensions = pngDimensions(bytes) ?: return AgentScreenshotResult(error = "screen_capture_invalid")
        return try {
            synchronized(lock) {
                val root = File(context.cacheDir, "harness_exports/agent")
                // Code security: paths use a generated session identifier and never caller-supplied file names.
                require(SESSION_ID.matches(sessionId))
                val canonicalRoot = root.canonicalFile
                check(canonicalRoot == File(context.cacheDir.canonicalFile, "harness_exports/agent"))
                val directory = File(canonicalRoot, sessionId)
                check(directory.canonicalFile.parentFile == canonicalRoot)
                check(directory.isDirectory || directory.mkdirs())
                val entries = directory.listFiles() ?: return@synchronized AgentScreenshotResult(error = "screenshot_storage_unavailable")
                if (entries.size >= MAX_FILES || entries.sumOf { it.length().coerceAtLeast(0L) } + bytes.size > MAX_SESSION_BYTES) {
                    return@synchronized AgentScreenshotResult(error = "screenshot_quota_exceeded")
                }
                val file = File.createTempFile("observation-", ".png", directory)
                try {
                    file.outputStream().use { it.write(bytes) }
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    val metadata = JsonObject().apply {
                        addProperty("relative_path", screenshotRelativePath(context.cacheDir, file))
                        addProperty("byte_size", bytes.size); addProperty("sha256", digest); addProperty("media_type", "image/png")
                        addProperty("width", dimensions.first); addProperty("height", dimensions.second)
                        addProperty("capture_method", method)
                    }
                    AgentScreenshotResult(AgentScreenshotArtifact(file, metadata))
                } catch (e: Exception) { file.delete(); throw e }
            }
        } catch (_: Exception) { AgentScreenshotResult(error = "screenshot_storage_unavailable") }
    }

    override fun discard(artifact: AgentScreenshotArtifact) {
        synchronized(lock) { artifact.file.delete() }
    }

    override suspend fun recognizeVirtual(sessionId: String, image: JsonObject, page: JsonObject): JsonObject? {
        val bytes = readOwnedPng(sessionId, image) ?: return null
        val size = pngDimensions(bytes) ?: return null
        if (image.get("width")?.asInt != size.first || image.get("height")?.asInt != size.second) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try { AgentVirtualOcr.recognize(bitmap, page, ocr) } finally { bitmap.recycle() }
    }

    override fun virtualPreview(sessionId: String, image: JsonObject): JsonObject? {
      return try {
        val bytes = readOwnedPng(sessionId, image) ?: return null
        val size = pngDimensions(bytes) ?: return null
        if (image.get("width")?.asInt != size.first || image.get("height")?.asInt != size.second) return null
        val frameUptime = image.get("frame_uptime_ms")?.asLong?.takeIf { it >= 0 } ?: return null
        val original = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        var scaled: Bitmap? = null
        try {
            val width = minOf(360, size.first)
            val height = maxOf(1, (size.second.toDouble() * width / size.first).roundToInt())
            scaled = Bitmap.createScaledBitmap(original, width, height, true)
            val output = ByteArrayOutputStream()
            val bounded = CodeSandbox.LimitedOutputStream(output, 4 * 1024 * 1024)
            if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, bounded) || bounded.isTruncated) return null
            JsonObject().apply {
                addProperty("frameUptimeMs", frameUptime); addProperty("width", width); addProperty("height", height)
                addProperty("image", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
            }
        } finally { if (scaled !== original) scaled?.recycle(); original.recycle() }
      } catch (_: Exception) { null }
    }

    override fun compareVirtualRegions(sessionId: String, before: JsonObject, after: JsonObject, region: AgentBounds): Boolean =
        compareVirtualRegionBatch(sessionId, before, after, listOf(region))

    override fun compareVirtualRegionBatch(sessionId: String, before: JsonObject, after: JsonObject, regions: List<AgentBounds>): Boolean {
      return try {
        val first = readOwnedPng(sessionId, before) ?: return false
        val second = readOwnedPng(sessionId, after) ?: return false
        val size = pngDimensions(first) ?: return false
        if (pngDimensions(second) != size || regions.isEmpty() || regions.size > 200 ||
            before.get("width")?.asInt != size.first || before.get("height")?.asInt != size.second ||
            after.get("width")?.asInt != size.first || after.get("height")?.asInt != size.second ||
            regions.any { !it.valid || it.left < 0 || it.top < 0 || it.right > size.first || it.bottom > size.second } ||
            regions.sumOf { (it.right - it.left).toLong() * (it.bottom - it.top) } > MAX_PIXELS) return false
        @Suppress("DEPRECATION") val left = BitmapRegionDecoder.newInstance(first, 0, first.size, false) ?: return false
        @Suppress("DEPRECATION") val right = BitmapRegionDecoder.newInstance(second, 0, second.size, false) ?: run { left.recycle(); return false }
        try {
            for (region in regions) {
                var hasVisiblePixel = false
                var y = region.top
                val width = region.right - region.left
                while (y < region.bottom) {
                    val end = minOf(y + 128, region.bottom)
                    val box = Rect(region.left, y, region.right, end)
                    val a = left.decodeRegion(box, null) ?: return false
                    val b = right.decodeRegion(box, null) ?: run { a.recycle(); return false }
                    try {
                        val rowA = IntArray(width); val rowB = IntArray(width)
                        for (row in 0 until end - y) {
                            a.getPixels(rowA, 0, width, 0, row, width, 1)
                            b.getPixels(rowB, 0, width, 0, row, width, 1)
                            if (!rowA.contentEquals(rowB)) return false
                            if (rowA.any { (it and 0x00ffffff) != 0 }) hasVisiblePixel = true
                        }
                    } finally { a.recycle(); b.recycle() }
                    y = end
                }
                if (!hasVisiblePixel) return false
            }
            true
        } finally { left.recycle(); right.recycle() }
      } catch (_: Exception) { false }
    }

    private fun readOwnedPng(sessionId: String, metadata: JsonObject): ByteArray? {
        require(SESSION_ID.matches(sessionId))
        val name = metadata.get("relative_path")?.asString ?: return null
        if (!Regex("harness_exports/agent/${Regex.escape(sessionId)}/observation-[0-9]+\\.png").matches(name)) return null
        val cache = context.cacheDir.canonicalFile
        val file = File(cache, name)
        if (file.canonicalFile != file || !file.isFile) return null
        val expected = metadata.get("byte_size")?.asLong ?: return null
        if (expected !in 1L..MAX_BYTES.toLong() || file.length() != expected) return null
        val output = ByteArrayOutputStream(expected.toInt())
        FileInputStream(file).use { input ->
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                if (output.size().toLong() + count > expected) return null
                output.write(chunk, 0, count)
            }
        }
        val bytes = output.toByteArray()
        if (bytes.size.toLong() != expected || file.length() != expected) return null
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return bytes.takeIf { MessageDigest.isEqual(actual.toByteArray(Charsets.US_ASCII), metadata.get("sha256")?.asString?.toByteArray(Charsets.US_ASCII)) }
    }

    private suspend fun accessibilityPng(): ByteArray? {
        val bitmap = AccessibilityCoreService.instance?.takeScreenshotAsync() ?: return null
        var software: Bitmap? = null
        return try {
            if (bitmap.width <= 0 || bitmap.height <= 0 || bitmap.width.toLong() * bitmap.height > MAX_PIXELS) return null
            val source = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false).also { software = it } else bitmap
            encode(source)
        } finally { software?.recycle(); bitmap.recycle() }
    }

    private fun encode(bitmap: Bitmap): ByteArray? {
        val bytes = ByteArrayOutputStream()
        val bounded = CodeSandbox.LimitedOutputStream(bytes, MAX_BYTES)
        return if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, bounded) || bounded.isTruncated) null else bytes.toByteArray()
    }

    private fun allBlack(bitmap: Bitmap, bounds: AgentBounds): Boolean {
        val width = bounds.right - bounds.left
        val pixels = IntArray(width)
        for (y in bounds.top until bounds.bottom) {
            bitmap.getPixels(pixels, 0, width, bounds.left, y, width, 1)
            if (pixels.any { (it and 0x00ffffff) != 0 }) return false
        }
        return true
    }

    private fun pngDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size > MAX_BYTES || bytes.size < PNG_MAGIC.size || !bytes.copyOfRange(0, PNG_MAGIC.size).contentEquals(PNG_MAGIC)) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= MAX_PIXELS)
            bounds.outWidth to bounds.outHeight else null
    }

    companion object {
        private const val MAX_BYTES = 16 * 1024 * 1024
        private const val MAX_PIXELS = 16_000_000L
        private const val MAX_FILES = 64
        private const val MAX_SESSION_BYTES = 64L * 1024 * 1024
        private val SESSION_ID = Regex("agent-session-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    }
}

internal fun screenshotRelativePath(cacheDirectory: File, file: File): String {
    val root = cacheDirectory.canonicalFile
    val target = file.canonicalFile
    require(target.path.startsWith(root.path + File.separator))
    return target.relativeTo(root).invariantSeparatorsPath
}
