package com.alipay.pi.testing

import com.alipay.pi.data.model.TestStep
import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.service.accessibility.PhoneActionSupport

/** Converts a verified gesture into an existing replay action; it does not authorize capture. */
internal object RawTouchStepFactory {
    fun create(
        gesture: RawTouchParser.Gesture,
        width: Int,
        height: Int,
        rotation: Int,
        touchSlop: Int,
        longPressTimeoutMs: Long
    ): TestStep? {
        val points = gesture.points
        if (width !in 2..16384 || height !in 2..16384 || rotation !in 0..3 || touchSlop < 0 || longPressTimeoutMs !in 1..30_000 ||
            gesture.durationMs !in 0..PhoneActionSupport.MAX_GESTURE_DURATION_MS ||
            points.size !in 1..PhoneActionSupport.MAX_GESTURE_POINTS ||
            points.any { it.x !in 0 until width || it.y !in 0 until height }
        ) return null
        val first = points.first()
        val recordedDisplay = RecordedDisplay(width, height, rotation)
        val radiusSquared = touchSlop.toDouble() * touchSlop
        val moved = (points + gesture.windowCheckPoints).any {
            val dx = it.x.toDouble() - first.x
            val dy = it.y.toDouble() - first.y
            dx * dx + dy * dy > radiusSquared
        }
        if (!moved) {
            val args = mapOf<String, Any?>("x" to first.x, "y" to first.y)
            return if (gesture.durationMs >= longPressTimeoutMs) {
                TestStep(toolName = "phone_long_click", arguments = args + ("duration_ms" to gesture.durationMs.coerceAtLeast(50)), expected = "Long-click", recordedDisplay = recordedDisplay)
            } else {
                TestStep(toolName = "phone_click", arguments = args, expected = "Click", recordedDisplay = recordedDisplay)
            }
        }
        val timeline = gesture.timeline ?: return null
        val duration = gesture.durationMs
        if (timeline.lastOrNull()?.offsetMs != duration) return null
        val timed = RawTouchTimeline.simplify(timeline, width, height, PhoneActionSupport.MAX_GESTURE_POINTS, maxOf(1.0, touchSlop / 2.0)) ?: return null
        val screenPoints = timed.map { PhoneActionSupport.ScreenPoint(it.x, it.y) }
        if (PhoneActionSupport.validateGesture(screenPoints, duration) != null) return null
        return TestStep(
            toolName = "phone_gesture",
            arguments = mapOf("points" to timed.map { mapOf("x" to it.x, "y" to it.y) },
                "offsets_ms" to timed.map { it.offsetMs }, "duration_ms" to duration),
            expected = "Gesture", recordedDisplay = recordedDisplay
        )
    }
}
