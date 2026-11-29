package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import com.alipay.pi.data.model.RecordedDisplay

class RawTouchStepFactoryTest {
    private val p = RawTouchParser.Point(10, 20)
    private fun create(points: List<RawTouchParser.Point>, duration: Long = 100) =
        RawTouchStepFactory.create(RawTouchParser.Gesture(points, duration, timeline = if (points.size >= 2) points.mapIndexed { i, point ->
            RawTouchTimeline.Sample(duration * i / points.lastIndex, point.x, point.y)
        } else null), 100, 200, 0, 4, 500)

    @Test fun clickAndLongPressUseDeviceThresholds() {
        val jitter = listOf(p, RawTouchParser.Point(12, 22))
        val clicked = create(jitter)!!
        assertEquals("phone_click", clicked.toolName)
        assertEquals(RecordedDisplay(100, 200, 0), clicked.recordedDisplay)
        val held = create(jitter, 700)!!
        assertEquals("phone_long_click", held.toolName)
        assertEquals(700L, held.arguments["duration_ms"])
    }

    @Test fun movingPathPreservesPointsAndDuration() {
        val step = create(listOf(p, RawTouchParser.Point(30, 40)), 120)!!
        assertEquals("phone_gesture", step.toolName)
        assertEquals(listOf(mapOf("x" to 10, "y" to 20), mapOf("x" to 30, "y" to 40)), step.arguments["points"])
        assertEquals(listOf(0L, 120L), step.arguments["offsets_ms"])
        assertEquals(120L, step.arguments["duration_ms"])
    }

    @Test fun rejectsMovingGestureWithUnusableTiming() {
        val gesture = RawTouchParser.Gesture(listOf(p, RawTouchParser.Point(30, 40)), 120)
        assertNull(RawTouchStepFactory.create(gesture, 100, 200, 0, 4, 500))
        val discardedExcursion = RawTouchParser.Gesture(listOf(p), 120, windowCheckPoints = listOf(p, RawTouchParser.Point(30, 20)))
        assertNull(RawTouchStepFactory.create(discardedExcursion, 100, 200, 0, 4, 500))
    }

    @Test fun movingPathRetainsRecordedPause() {
        val timeline = listOf(RawTouchTimeline.Sample(0, 10, 20), RawTouchTimeline.Sample(200, 30, 20),
            RawTouchTimeline.Sample(700, 30, 20), RawTouchTimeline.Sample(1000, 50, 20))
        val gesture = RawTouchParser.Gesture(listOf(p, RawTouchParser.Point(30, 20), RawTouchParser.Point(50, 20)), 1000, timeline = timeline)
        val step = requireNotNull(RawTouchStepFactory.create(gesture, 100, 200, 0, 4, 500))
        assertEquals(listOf(0L, 200L, 700L, 1000L), step.arguments["offsets_ms"])
        val encoded = com.google.gson.Gson().toJson(step.arguments)
        org.junit.Assert.assertTrue(encoded.contains("\"offsets_ms\":[0,200,700,1000]"))
    }

    @Test fun rejectsInvalidGeometryAndDuration() {
        assertNull(create(emptyList()))
        assertNull(create(listOf(RawTouchParser.Point(100, 0))))
        assertNull(create(listOf(p), 30_001))
        assertNull(RawTouchStepFactory.create(RawTouchParser.Gesture(listOf(p), 10), 100, 200, 0, -1, 500))
    }
}
