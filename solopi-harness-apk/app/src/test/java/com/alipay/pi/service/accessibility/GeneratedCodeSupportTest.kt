package com.alipay.pi.service.accessibility

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GeneratedCodeSupportTest {
    @Test
    fun parsesLegacyAndCanonicalFormatNames() {
        assertEquals(BarcodeFormat.EAN_13, GeneratedCodeSupport.parseFormat("EAN-13"))
        assertEquals(BarcodeFormat.CODE_128, GeneratedCodeSupport.parseFormat("CODE 128"))
        assertEquals(BarcodeFormat.DATA_MATRIX, GeneratedCodeSupport.parseFormat("Datamatrix"))
        assertNull(GeneratedCodeSupport.parseFormat("unknown"))
    }

    @Test
    fun validatesLegacyBarcodeBounds() {
        assertNull(GeneratedCodeSupport.validate("1234567890123", BarcodeFormat.EAN_13, 512, 256))
        assertNotNull(GeneratedCodeSupport.validate("123", BarcodeFormat.EAN_13, 512, 256))
        assertNotNull(GeneratedCodeSupport.validate("\u4e2d文", BarcodeFormat.CODE_128, 512, 256))
        assertNotNull(GeneratedCodeSupport.validate("value", BarcodeFormat.QR_CODE, 32, 512))
    }

    @Test fun eanAcceptsPayloadsWithoutCheckDigits() {
        listOf("590123412345" to BarcodeFormat.EAN_13, "1234567" to BarcodeFormat.EAN_8).forEach { (content, format) ->
            assertNull(GeneratedCodeSupport.validate(content, format, 512, 256))
            assertNotNull(MultiFormatWriter().encode(content, format, 512, 256))
        }
        assertNotNull(GeneratedCodeSupport.validate("123456", BarcodeFormat.EAN_8, 512, 256))
        assertNotNull(GeneratedCodeSupport.validate("１２３４５６７", BarcodeFormat.EAN_8, 512, 256))
    }
}
