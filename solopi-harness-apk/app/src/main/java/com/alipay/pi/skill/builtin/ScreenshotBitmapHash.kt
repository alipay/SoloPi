package com.alipay.pi.skill.builtin

import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.security.MessageDigest

/** The caller retains ownership of the source bitmap, including hardware-backed screenshots. */
internal fun bitmapRegionHash(bitmap: Bitmap, left: Int, top: Int, width: Int, height: Int): List<Byte> {
    val readable = if (bitmap.config == Bitmap.Config.HARDWARE) {
        checkNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false)) { "Unable to read screenshot pixels" }
    } else bitmap
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        val pixels = IntArray(width)
        val bytes = ByteBuffer.allocate(width * 4)
        for (row in top until top + height) {
            readable.getPixels(pixels, 0, width, left, row, width, 1)
            bytes.clear()
            pixels.forEach(bytes::putInt)
            digest.update(bytes.array())
        }
        return digest.digest().toList()
    } finally {
        if (readable !== bitmap) readable.recycle()
    }
}
