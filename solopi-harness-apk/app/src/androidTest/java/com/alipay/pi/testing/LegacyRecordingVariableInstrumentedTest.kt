package com.alipay.pi.testing

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.skill.ToolCall
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyRecordingVariableInstrumentedTest {
    @Test fun resolvedLegacyConfigRecordsAndStops() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecordingFull") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("screen_recording"))
        val gson = Gson()
        val source = """{"caseName":"record","operationLog":{"steps":[{"stepId":"start","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecordScreen","resolution":"${'$'}{size}","INTENT_FRAME_RATE":"${'$'}{fps}","INTENT_VIDEO_BITRATE":"2500","INTENT_EXCEPT_DIFF":"0.2"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        var recordingId: String? = null
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep): Boolean {
                val result = skill.execute(ToolCall(step.id, step.toolName, gson.toJsonTree(step.arguments).asJsonObject))
                assertFalse(result.content, result.isError)
                val data = JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("data")
                assertEquals("recording", data.get("status").asString)
                val recording = data.getAsJsonObject("recording")
                recordingId = recording.get("id").asString
                val config = recording.getAsJsonObject("config")
                assertEquals(720, config.get("outputWidth").asInt)
                assertEquals(480, config.get("outputHeight").asInt)
                assertEquals(30, config.get("frameRate").asInt)
                assertEquals(2500, config.get("bitrateKbps").asInt)
                return true
            }
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
        }
        try {
            assertTrue(ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("size" to "720x480", "fps" to "30")).run(hooks).completed)
            delay(2_000)
            val result = skill.execute(ToolCall("stop", "stop_screen_recording", JsonObject().apply { addProperty("recording_id", recordingId) }))
            assertFalse(result.content, result.isError)
            val data = JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("data")
            assertEquals("COMPLETED", data.get("status").asString)
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(data.get("videoPath").asString)
                assertNotNull("Recorded MP4 must decode a frame", retriever.getFrameAtTime(0))
                assertEquals("720", retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                assertEquals("480", retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
            } finally { retriever.release() }
        } finally {
            recordingId?.let { id -> skill.execute(ToolCall("delete", "delete_screen_recording", JsonObject().apply { addProperty("recording_id", id) })) }
        }
    }

    @Test fun resolvedLegacyConfigIsCheckedBeforeConsent() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableRecordingVariable") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val skill = requireNotNull(EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
            .registry().getSkillById("screen_recording"))
        val gson = Gson()
        val source = """{"caseName":"record","operationLog":{"steps":[{"stepId":"start","operationMethod":{"actionEnum":"OTHER_GLOBAL","encrypt":false,"operationParam":{"targetAction":"startRecordScreen","resolution":"${'$'}{size}","INTENT_FRAME_RATE":"${'$'}{fps}","INTENT_VIDEO_BITRATE":"2500","INTENT_EXCEPT_DIFF":"0.2"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        assertTrue(converted.error, converted.isSuccess)
        var validated = false
        suspend fun run(values: Map<String, String>): Boolean {
            val hooks = object : ReplayRuntimeInterpreter.Hooks {
                override suspend fun execute(step: TestStep): Boolean {
                    val arguments = gson.toJsonTree(step.arguments).asJsonObject.apply { addProperty("wait_for_permission_seconds", 0) }
                    val result = skill.execute(ToolCall(step.id, step.toolName, arguments))
                    if (result.isError) return false
                    val data = JsonParser.parseString(result.content).asJsonObject.getAsJsonObject("data")
                    assertEquals("pending_permission", data.get("status").asString)
                    val config = data.getAsJsonObject("recording").getAsJsonObject("config")
                    assertEquals(720, config.get("outputWidth").asInt)
                    assertEquals(480, config.get("outputHeight").asInt)
                    assertEquals(30, config.get("frameRate").asInt)
                    assertEquals(2500, config.get("bitrateKbps").asInt)
                    validated = true
                    return true
                }
                override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
                override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
                override suspend fun loadParameters(url: String): Map<String, String> = emptyMap()
            }
            return ReplayRuntimeInterpreter(converted.cases.single().steps, values).run(hooks).completed
        }
        try {
            assertFalse(run(mapOf("size" to "721x480", "fps" to "30")))
            assertFalse(run(mapOf("size" to "720x480")))
            assertFalse(validated)
            assertTrue(run(mapOf("size" to "720x480", "fps" to "30")))
            assertTrue(validated)
        } finally {
            InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }
}
