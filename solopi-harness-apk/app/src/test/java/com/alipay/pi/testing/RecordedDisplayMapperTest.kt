package com.alipay.pi.testing

import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.data.model.TestStep
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordedDisplayMapperTest {
    private val recorded = RecordedDisplay(1920, 1080, 1)
    private val target = RecordedDisplay(1280, 720, 1)

    @Test fun recordedClickSurvivesSerializationAndMapsToNewResolution() {
        val original = TestStep(toolName = "phone_click", arguments = mapOf("x" to 1496, "y" to 780), recordedDisplay = recorded)
        val restored = Gson().fromJson(Gson().toJson(original), TestStep::class.java)
        val mapped = RecordedDisplayMapper.map(restored, target).getOrThrow()
        assertEquals(997, mapped.arguments["x"])
        assertEquals(520, mapped.arguments["y"])
        assertEquals(recorded, restored.recordedDisplay)
        assertEquals(1496.0, restored.arguments["x"])
    }

    @Test fun recordedGestureScalesEveryPointAndRetainsDuration() {
        val original = TestStep(toolName = "phone_gesture", arguments = mapOf(
            "points" to listOf(mapOf("x" to 300, "y" to 120), mapOf("x" to 1496, "y" to 780)), "duration_ms" to 900
        ), recordedDisplay = recorded)
        val mapped = RecordedDisplayMapper.map(original, target).getOrThrow()
        assertEquals(listOf(mapOf("x" to 200, "y" to 80), mapOf("x" to 997, "y" to 520)), mapped.arguments["points"])
        assertEquals(900, mapped.arguments["duration_ms"])
    }

    @Test fun timedGestureKeepsOffsetsDuringResolutionMappingAndRejectsRotation() {
        val original = TestStep(toolName = "phone_gesture", arguments = mapOf(
            "points" to listOf(mapOf("x" to 300, "y" to 120), mapOf("x" to 300, "y" to 120), mapOf("x" to 1496, "y" to 780)),
            "offsets_ms" to listOf(0L, 600L, 900L), "duration_ms" to 900L
        ), recordedDisplay = recorded)
        val restored = Gson().fromJson(Gson().toJson(original), TestStep::class.java)
        val mapped = RecordedDisplayMapper.map(restored, target).getOrThrow()
        assertEquals(listOf(0.0, 600.0, 900.0), mapped.arguments["offsets_ms"])
        assertEquals(listOf(mapOf("x" to 200, "y" to 80), mapOf("x" to 200, "y" to 80), mapOf("x" to 997, "y" to 520)), mapped.arguments["points"])
        assertTrue(RecordedDisplayMapper.map(restored, target.copy(rotation = 0)).isFailure)
    }

    @Test fun recordedMultiTouchSurvivesStorageAndMapsAllPointers() {
        val a = RecordedMultiTouchCollector.Pointer(0, 300, 120)
        val b = RecordedMultiTouchCollector.Pointer(1, 1496, 780)
        val samples = listOf(
            RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.DOWN, 0, 0, listOf(a)),
            RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_DOWN, 1, 10, listOf(a, b)),
            RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.POINTER_UP, 0, 20, listOf(a, b)),
            RecordedMultiTouchCollector.Sample(LiveMultiPointerTracker.Action.UP, 0, 30, listOf(b))
        )
        val original = TestStep(toolName = "phone_recorded_multi_touch", arguments = mapOf(
            "plan" to Gson().fromJson(RecordedMultiTouchCodec.encode(samples), Any::class.java)), recordedDisplay = recorded)
        val restored = Gson().fromJson(Gson().toJson(original), TestStep::class.java)
        val mapped = RecordedDisplayMapper.map(restored, target).getOrThrow()
        val result = RecordedMultiTouchCodec.decode(Gson().toJsonTree(mapped.arguments["plan"]), 1280, 720)!!
        assertEquals(RecordedMultiTouchCollector.Pointer(0, 200, 80), result[1].pointers[0])
        assertEquals(RecordedMultiTouchCollector.Pointer(1, 997, 520), result[1].pointers[1])
        assertEquals(samples.map { it.offsetMs }, result.map { it.offsetMs })
        assertTrue(RecordedDisplayMapper.map(restored, target.copy(rotation = 0)).isFailure)
    }

    @Test fun rejectsChangedRotationInvalidGeometryAndUntrustedCoordinates() {
        val step = TestStep(toolName = "phone_click", arguments = mapOf("x" to 1496, "y" to 780), recordedDisplay = recorded)
        assertTrue(RecordedDisplayMapper.map(step, target.copy(rotation = 3)).isFailure)
        assertTrue(RecordedDisplayMapper.map(step, null).isFailure)
        assertTrue(RecordedDisplayMapper.map(step.copy(recordedDisplay = recorded.copy(width = 0)), target).isFailure)
        val missingRotation = Gson().fromJson("""{"toolName":"phone_click","arguments":{"x":1,"y":1},"recordedDisplay":{"width":1920,"height":1080}}""", TestStep::class.java)
        assertTrue(RecordedDisplayMapper.map(missingRotation, target).isFailure)
        assertTrue(RecordedDisplayMapper.map(step.copy(arguments = mapOf("x" to 1920, "y" to 0)), target).isFailure)
        assertTrue(RecordedDisplayMapper.map(step.copy(arguments = mapOf("x" to 1.5, "y" to 0)), target).isFailure)
        assertTrue(RecordedDisplayMapper.map(step.copy(arguments = step.arguments + ("image_width" to 720)), target).isFailure)
        assertTrue(RecordedDisplayMapper.map(step.copy(toolName = "phone_open_app"), target).isFailure)
    }

    @Test fun existingStepsWithoutRecordedGeometryKeepAbsoluteCoordinates() {
        val step = TestStep(toolName = "phone_click", arguments = mapOf("x" to 1252, "y" to 480))
        assertEquals(step, RecordedDisplayMapper.map(step, null).getOrThrow())
    }
}
