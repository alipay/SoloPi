package com.alipay.pi.service.accessibility

import com.google.zxing.BarcodeFormat

object GeneratedCodeSupport {
    const val MAX_CONTENT_CHARS = 4_096
    const val MIN_DIMENSION = 64
    const val MAX_DIMENSION = 2_048

    fun parseFormat(value: String): BarcodeFormat? = when (value.trim().uppercase().replace('-', '_').replace(' ', '_')) {
        "QR_CODE" -> BarcodeFormat.QR_CODE
        "EAN_13" -> BarcodeFormat.EAN_13
        "EAN_8" -> BarcodeFormat.EAN_8
        "CODE_128" -> BarcodeFormat.CODE_128
        "CODE_39" -> BarcodeFormat.CODE_39
        "PDF_417" -> BarcodeFormat.PDF_417
        "DATA_MATRIX", "DATAMATRIX" -> BarcodeFormat.DATA_MATRIX
        else -> null
    }

    fun validate(content: String, format: BarcodeFormat, width: Int, height: Int): String? {
        if (content.isEmpty()) return "content must not be empty"
        if (content.length > MAX_CONTENT_CHARS) return "content exceeds $MAX_CONTENT_CHARS characters"
        if (width !in MIN_DIMENSION..MAX_DIMENSION || height !in MIN_DIMENSION..MAX_DIMENSION) {
            return "width and height must be between $MIN_DIMENSION and $MAX_DIMENSION"
        }
        return when (format) {
            BarcodeFormat.EAN_13 -> if (content.length !in 12..13 || content.any { it !in '0'..'9' }) {
                "EAN_13 content must contain 12 or 13 ASCII digits"
            } else null
            BarcodeFormat.EAN_8 -> if (content.length !in 7..8 || content.any { it !in '0'..'9' }) {
                "EAN_8 content must contain 7 or 8 ASCII digits"
            } else null
            BarcodeFormat.CODE_128 -> if (content.length > 128 || content.any { it.code !in 0..127 }) {
                "CODE_128 content must be ASCII and at most 128 characters"
            } else null
            else -> null
        }
    }
}
