package com.alipay.pi.testing

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GeneratedEanInstrumentedTest {
    @Test fun deniedLegacyStoragePermissionIsReported() = runBlocking {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT < 29 &&
            InstrumentationRegistry.getArguments().getString("storageDenied") == "1")
        val result = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext)
            .execute(ToolCall("denied", "phone_generate_barcode", JsonObject().apply {
                addProperty("format", "QR_CODE"); addProperty("content", "fixture"); addProperty("legacy_publish_gallery", true)
            }))
        assertTrue(result.isError)
        val error = JsonParser.parseString(result.content).asJsonObject
        assertTrue(error.get("message").asString.contains("storage permission"))
        assertFalse(error.get("retryable").asBoolean)
    }
    @Test fun failedLegacyPublicationIsNotRetryable() = runBlocking {
        val result = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext)
            .execute(ToolCall("invalid", "phone_generate_barcode", JsonObject().apply {
                addProperty("format", "EAN_13"); addProperty("content", "5901234123450")
                addProperty("legacy_publish_gallery", true)
            }))
        assertTrue(result.isError)
        assertFalse(JsonParser.parseString(result.content).asJsonObject.get("retryable").asBoolean)
    }

    @Test fun legacyCodePublishesReadableGalleryImage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val result = PhoneAutomationSkill(context).execute(ToolCall("gallery", "phone_generate_barcode", JsonObject().apply {
            addProperty("format", "QR_CODE"); addProperty("content", "legacy-gallery-fixture")
            addProperty("legacy_publish_gallery", true)
        }))
        assertFalse(result.content, result.isError)
        val json = JsonParser.parseString(result.content).asJsonObject
        val uri = android.net.Uri.parse(json.get("gallery_uri").asString)
        try {
            val bitmap = requireNotNull(context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream))
            try {
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                assertEquals("legacy-gallery-fixture", MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(
                    RGBLuminanceSource(bitmap.width, bitmap.height, pixels)))).text)
            } finally { bitmap.recycle() }
        } finally {
            context.contentResolver.delete(uri, null, null)
            File(json.get("file_path").asString).delete()
        }
    }

    @Test fun generatedImagesContainComputedCheckDigits() = runBlocking {
        val skill = PhoneAutomationSkill(InstrumentationRegistry.getInstrumentation().targetContext)
        for ((format, content, expected) in listOf(
            Triple("EAN_13", "590123412345", "5901234123457"),
            Triple("EAN_8", "1234567", "12345670")
        )) {
            val result = skill.execute(ToolCall("ean", "phone_generate_barcode", JsonObject().apply {
                addProperty("format", format); addProperty("content", content)
            }))
            assertFalse(result.content, result.isError)
            val file = File(JsonParser.parseString(result.content).asJsonObject.get("file_path").asString)
            try {
                val bitmap = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
                try {
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(
                        RGBLuminanceSource(bitmap.width, bitmap.height, pixels))))
                    assertEquals(format, decoded.barcodeFormat.name)
                    assertEquals(expected, decoded.text)
                } finally { bitmap.recycle() }
            } finally { file.delete() }
        }
    }
}
