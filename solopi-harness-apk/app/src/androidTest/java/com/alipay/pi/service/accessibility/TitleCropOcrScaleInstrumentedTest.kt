package com.alipay.pi.service.accessibility

import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.Normalizer

/** Offline, opt-in diagnostic for a privately supplied title crop. Never controls WeChat. */
@RunWith(AndroidJUnit4::class)
class TitleCropOcrScaleInstrumentedTest {
    @Test fun compareTitleCropScales() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("OCR scale diagnostic requires explicit opt-in", args.getString("enableTitleCropOcrScale") == "true")
        val fileName = args.getString("titleCropFile")
        val expected = args.getString("titleExpected")
        assumeTrue("OCR scale diagnostic requires a crop and expected title", !fileName.isNullOrEmpty() && !expected.isNullOrEmpty())

        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated") { "Isolated test package required" }
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) { "Debuggable package required" }
        require(instrumentation.context.packageName == "${context.packageName}.test") { "Isolated test runner required" }
        require(fileName!!.matches(Regex("ocr_scale_[a-zA-Z0-9_-]{1,64}\\.png"))) { "Invalid crop file name" }
        require(expected!!.length <= 200 && expected.isNotBlank() && expected.none(Char::isISOControl)) { "Invalid expected title" }
        val cacheDir = context.cacheDir.canonicalFile
        val cropFile = File(cacheDir, fileName).canonicalFile
        require(cropFile.parentFile == cacheDir && cropFile.isFile && cropFile.length() in 1..5_000_000L) { "Invalid crop file" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(cropFile.path, bounds)
        require(bounds.outMimeType == "image/png" && bounds.outWidth > 0 && bounds.outHeight > 0 &&
            bounds.outWidth.toLong() * bounds.outHeight <= 1_000_000L) { "Invalid crop dimensions or type" }
        val original = checkNotNull(BitmapFactory.decodeFile(cropFile.path)) { "Crop decode failed" }
        val normalizedExpected = Normalizer.normalize(expected, Normalizer.Form.NFKC).trim()
        val ocr = LocalScreenOcr()
        try {
            for (scale in 1..4) {
                val image = if (scale == 1) original else Bitmap.createScaledBitmap(
                    original, original.width * scale, original.height * scale, true
                )
                try {
                    val result = withTimeoutOrNull(10_000L) { ocr.recognize(image) }
                    check(result?.status == OcrStatus.COMPLETE) { "OCR diagnostic unavailable" }
                    fun matches(engine: OcrEngine): Boolean = result.lines.any {
                        it.engine == engine && Normalizer.normalize(it.text, Normalizer.Form.NFKC).trim() == normalizedExpected
                    }
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("title_ocr_scale_$scale", "chinese_match=${matches(OcrEngine.CHINESE)},latin_match=${matches(OcrEngine.LATIN)}")
                    })
                } finally {
                    if (image !== original) image.recycle()
                }
            }
        } finally {
            original.recycle()
        }
    }
}
