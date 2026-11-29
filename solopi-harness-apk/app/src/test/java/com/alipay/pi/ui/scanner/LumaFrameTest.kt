package com.alipay.pi.ui.scanner

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LumaFrameTest {

    @Test
    fun compactsPlaneWithPaddingAndPixelStride() {
        val plane = byteArrayOf(
            0, 9, 1, 9, 8, 8,
            2, 9, 3, 9, 8, 8,
            4, 9, 5, 9, 8, 8
        )

        val frame = LumaFrame.fromPlane(
            ByteBuffer.wrap(plane),
            width = 2,
            height = 3,
            rowStride = 6,
            pixelStride = 2,
            rotationDegrees = 0
        )!!

        assertEquals(2, frame.width)
        assertEquals(3, frame.height)
        assertArrayEquals(byteArrayOf(0, 1, 2, 3, 4, 5), frame.bytes)
    }

    @Test
    fun rotatesAllCameraXOrientations() {
        val source = byteArrayOf(0, 1, 2, 3, 4, 5)

        assertArrayEquals(source, LumaFrame.rotate(source, 2, 3, 0).bytes)
        assertArrayEquals(byteArrayOf(4, 2, 0, 5, 3, 1), LumaFrame.rotate(source, 2, 3, 90).bytes)
        assertArrayEquals(byteArrayOf(5, 4, 3, 2, 1, 0), LumaFrame.rotate(source, 2, 3, 180).bytes)
        assertArrayEquals(byteArrayOf(1, 3, 5, 0, 2, 4), LumaFrame.rotate(source, 2, 3, 270).bytes)
        assertEquals(3, LumaFrame.rotate(source, 2, 3, 90).width)
        assertEquals(2, LumaFrame.rotate(source, 2, 3, 90).height)
    }

    @Test
    fun rejectsUnsupportedOrTruncatedPlanes() {
        assertNull(LumaFrame.fromPlane(ByteBuffer.wrap(byteArrayOf(1)), 2, 2, 2, 1, 0))
        assertNull(LumaFrame.fromPlane(ByteBuffer.wrap(ByteArray(4)), 2, 2, 2, 1, 45))
    }

    @Test
    fun decodesGeneratedQrCodeAfterCameraRotation() {
        val content = "solopi://startaction/status?type=status"
        val original = encode(content, BarcodeFormat.QR_CODE, 360, 360)
        val rotated = LumaFrame.rotate(original.bytes, original.width, original.height, 90)

        val result = BarcodeDecoder().decode(rotated)!!

        assertEquals(content, result.text)
        assertEquals(BarcodeFormat.QR_CODE, result.barcodeFormat)
    }

    @Test
    fun decodesGeneratedLinearBarcode() {
        val content = "SOLOPI-AI-2026"
        val frame = encode(content, BarcodeFormat.CODE_128, 640, 240)

        val result = BarcodeDecoder().decode(frame)!!

        assertEquals(content, result.text)
        assertEquals(BarcodeFormat.CODE_128, result.barcodeFormat)
    }

    @Test
    fun allowedFormatsAreAppliedBeforeAmbiguousProductCodeIsDecoded() {
        val frame = encode("036000291452", BarcodeFormat.UPC_A, 640, 240)
        assertEquals(BarcodeFormat.UPC_A, BarcodeDecoder().decode(frame)!!.barcodeFormat)
        val ean = BarcodeDecoder(setOf("EAN_13")).decode(frame)!!
        assertEquals(BarcodeFormat.EAN_13, ean.barcodeFormat)
        assertEquals("0036000291452", ean.text)
        assertNull(BarcodeDecoder(emptySet()).decode(frame))
        assertNull(BarcodeDecoder(setOf("UNKNOWN_FORMAT")).decode(frame))
    }

    private fun encode(content: String, format: BarcodeFormat, width: Int, height: Int): LumaFrame {
        val matrix = MultiFormatWriter().encode(content, format, width, height)
        val bytes = ByteArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                bytes[y * width + x] = if (matrix[x, y]) 0 else 0xff.toByte()
            }
        }
        return LumaFrame(bytes, width, height)
    }
}
