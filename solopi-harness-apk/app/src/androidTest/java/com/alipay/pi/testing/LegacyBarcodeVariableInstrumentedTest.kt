package com.alipay.pi.testing

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyBarcodeVariableInstrumentedTest {
    @Test fun resolvesFormatAndGeneratesDecodableCode() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableBarcodeVariable") == "1")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val skill = PhoneAutomationSkill(context)
        val gson = Gson()
        val source = """{"caseName":"barcode","operationLog":{"steps":[{"stepId":"code","operationMethod":{"actionEnum":"GENERATE_BAR_CODE","encrypt":false,"operationParam":{"scheme":"1234567890128","codeType":"${'$'}{format}"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        var decodedFormat: String? = null
        suspend fun run(value: String?): Boolean {
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    val result = skill.execute(ToolCall(step.id, step.toolName, gson.toJsonTree(step.arguments).asJsonObject))
                    if (result.isError) return false
                    val data = JsonParser.parseString(result.content).asJsonObject
                    val file = File(data.get("file_path").asString)
                    try {
                        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
                        try {
                            val pixels = IntArray(bitmap.width * bitmap.height)
                            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                            val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))))
                            assertEquals("1234567890128", decoded.text)
                            decodedFormat = decoded.barcodeFormat.name
                        } finally { bitmap.recycle() }
                    } finally { assertTrue(file.delete()) }
                    return true
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            val variables = value?.let { mapOf("format" to it) } ?: emptyMap()
            return ReplayRuntimeInterpreter(converted.cases.single().steps, variables).run(hooks).completed
        }
        assertFalse(run(null))
        assertFalse(run("invalid"))
        assertTrue(run("CODE 128"))
        assertEquals("CODE_128", decodedFormat)
        assertTrue(run(""))
        assertEquals("EAN_13", decodedFormat)
    }
}
