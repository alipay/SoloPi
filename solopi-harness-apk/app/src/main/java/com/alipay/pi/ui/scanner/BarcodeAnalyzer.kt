package com.alipay.pi.ui.scanner

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CameraX ImageAnalysis.Analyzer that uses ZXing MultiFormatReader
 * to detect barcodes and QR codes in camera frames.
 */
class BarcodeAnalyzer(
    private val onBarcodeDetected: (content: String, formatName: String) -> Unit,
    private val supportedFormats: Set<String>? = null,
    private val acceptBarcode: (content: String, formatName: String) -> Boolean = { _, _ -> true }
) : ImageAnalysis.Analyzer {

    private val delivered = AtomicBoolean(false)
    private val decoder = BarcodeDecoder(supportedFormats)

    @androidx.camera.core.ExperimentalGetImage
    override fun analyze(imageProxy: ImageProxy) {
        if (delivered.get()) {
            imageProxy.close()
            return
        }
        val image = imageProxy.image
        if (image == null) {
            imageProxy.close()
            return
        }

        val plane = image.planes[0]
        val frame = LumaFrame.fromPlane(
            buffer = plane.buffer,
            width = image.width,
            height = image.height,
            rowStride = plane.rowStride,
            pixelStride = plane.pixelStride,
            rotationDegrees = imageProxy.imageInfo.rotationDegrees
        ) ?: run {
            imageProxy.close()
            return
        }
        try {
            val result = decoder.decode(frame)
            if (result != null && result.text.isNotBlank() && result.text.length <= 16_384 &&
                (supportedFormats == null || result.barcodeFormat.name in supportedFormats) &&
                acceptBarcode(result.text, result.barcodeFormat.name) && delivered.compareAndSet(false, true)) {
                onBarcodeDetected(result.text, result.barcodeFormat.name)
            }
        } catch (_: Exception) {
            // Other decode errors — ignore
        } finally {
            imageProxy.close()
        }
    }
}

internal class BarcodeDecoder(supportedFormats: Set<String>? = null) {
    private val formats = if (supportedFormats == null) DEFAULT_FORMATS else
        DEFAULT_FORMATS.filter { it.name in supportedFormats }
    private val reader = MultiFormatReader().apply {
        if (formats.isNotEmpty()) setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to formats,
            DecodeHintType.TRY_HARDER to true
        ))
    }

    fun decode(frame: LumaFrame): com.google.zxing.Result? {
        if (formats.isEmpty()) return null
        val source = PlanarYUVLuminanceSource(
            frame.bytes,
            frame.width,
            frame.height,
            0,
            0,
            frame.width,
            frame.height,
            false
        )
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
        } catch (_: NotFoundException) {
            null
        } finally {
            reader.reset()
        }
    }

    private companion object {
        val DEFAULT_FORMATS = listOf(
                BarcodeFormat.QR_CODE,
                BarcodeFormat.DATA_MATRIX,
                BarcodeFormat.PDF_417,
                BarcodeFormat.CODE_128,
                BarcodeFormat.CODE_39,
                BarcodeFormat.EAN_13,
                BarcodeFormat.EAN_8,
                BarcodeFormat.UPC_A,
                BarcodeFormat.UPC_E,
                BarcodeFormat.ITF
        )
    }
}

internal data class LumaFrame(
    val bytes: ByteArray,
    val width: Int,
    val height: Int
) {
    companion object {
        fun fromPlane(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
            rotationDegrees: Int
        ): LumaFrame? {
            if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return null
            val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
            if (normalizedRotation !in setOf(0, 90, 180, 270)) return null

            val compact = ByteArray(width * height)
            val start = buffer.position()
            val limit = buffer.limit()
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val sourceIndex = start + y * rowStride + x * pixelStride
                    if (sourceIndex !in start until limit) return null
                    compact[y * width + x] = buffer.get(sourceIndex)
                }
            }
            return rotate(compact, width, height, normalizedRotation)
        }

        internal fun rotate(
            source: ByteArray,
            width: Int,
            height: Int,
            rotationDegrees: Int
        ): LumaFrame {
            require(source.size == width * height)
            return when (rotationDegrees) {
                0 -> LumaFrame(source, width, height)
                90 -> {
                    val rotated = ByteArray(source.size)
                    for (y in 0 until height) {
                        for (x in 0 until width) {
                            val destinationX = height - 1 - y
                            val destinationY = x
                            rotated[destinationY * height + destinationX] = source[y * width + x]
                        }
                    }
                    LumaFrame(rotated, height, width)
                }
                180 -> {
                    val rotated = ByteArray(source.size)
                    source.indices.forEach { index -> rotated[source.lastIndex - index] = source[index] }
                    LumaFrame(rotated, width, height)
                }
                270 -> {
                    val rotated = ByteArray(source.size)
                    for (y in 0 until height) {
                        for (x in 0 until width) {
                            val destinationX = y
                            val destinationY = width - 1 - x
                            rotated[destinationY * height + destinationX] = source[y * width + x]
                        }
                    }
                    LumaFrame(rotated, height, width)
                }
                else -> error("Unsupported rotation: $rotationDegrees")
            }
        }
    }
}
