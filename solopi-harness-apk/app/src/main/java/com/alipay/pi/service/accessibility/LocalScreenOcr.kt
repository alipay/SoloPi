package com.alipay.pi.service.accessibility

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

enum class OcrEngine { CHINESE, LATIN }
data class OcrLine(val text: String, val bounds: Rect, val confidence: Float?, val engine: OcrEngine)
enum class OcrStatus { COMPLETE, PARTIAL, FAILED }
data class OcrResult(val status: OcrStatus, val lines: List<OcrLine>)

/** Recognizes a private image copy; callers retain ownership of the source bitmap. */
@Singleton
class LocalScreenOcr @Inject constructor() {
    private val slots = Semaphore(1)
    private val chinese: TextRecognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val latin: TextRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    suspend fun recognize(bitmap: Bitmap): OcrResult {
        require(!bitmap.isRecycled && bitmap.width > 0 && bitmap.height > 0 &&
            bitmap.width.toLong() * bitmap.height <= 16_000_000L) { "Invalid OCR image" }
        slots.acquire()
        val copy = try {
            checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) { "Unable to copy OCR image" }
        } catch (t: Throwable) {
            slots.release()
            throw t
        }
        val recognizers: List<TextRecognizer>
        val image: InputImage
        try {
            recognizers = listOf(chinese, latin)
            image = InputImage.fromBitmap(copy, 0)
        } catch (t: Exception) {
            copy.recycle()
            slots.release()
            return OcrResult(OcrStatus.FAILED, emptyList())
        } catch (t: Throwable) {
            copy.recycle()
            slots.release()
            throw t
        }
        return suspendCancellableCoroutine { continuation ->
            val remaining = AtomicInteger(recognizers.size)
            val succeeded = AtomicInteger()
            val lines = Collections.synchronizedList(mutableListOf<OcrLine>())

            fun complete(engine: OcrEngine, text: Text?) {
                try {
                    if (text != null) {
                        val recognized = mutableListOf<OcrLine>()
                        text.textBlocks.forEach { block ->
                            block.lines.forEach { line ->
                                val value = line.text.trim()
                                val box = line.boundingBox
                                if (value.isNotEmpty() && box != null && !box.isEmpty) {
                                    recognized.add(OcrLine(value, Rect(box), line.confidence.takeIf { it > 0f }, engine))
                                }
                            }
                        }
                        lines.addAll(recognized)
                        succeeded.incrementAndGet()
                    }
                } catch (_: Exception) {
                    // Treat malformed recognition output as failure for that recognizer.
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        val result = try {
                            OcrResult(
                                when (succeeded.get()) {
                                    recognizers.size -> OcrStatus.COMPLETE
                                    0 -> OcrStatus.FAILED
                                    else -> OcrStatus.PARTIAL
                                },
                                synchronized(lines) { lines.toList() }.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
                            )
                        } finally {
                            copy.recycle()
                            slots.release()
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                }
            }

            recognizers.forEachIndexed { index, recognizer ->
                val engine = if (index == 0) OcrEngine.CHINESE else OcrEngine.LATIN
                try {
                    recognizer.process(image).addOnCompleteListener { task ->
                        val result = try { if (task.isSuccessful) task.result else null } catch (_: Exception) { null }
                        complete(engine, result)
                    }
                } catch (_: Exception) {
                    complete(engine, null)
                }
            }
        }
    }
}
