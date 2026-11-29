package com.alipay.pi.testing

import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.data.model.TestStep
import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.google.gson.Gson
import java.math.BigDecimal

/** Maps a recorded touch to a same-orientation display without modifying the saved step. */
internal object RecordedDisplayMapper {
    fun map(step: TestStep, current: RecordedDisplay?): Result<TestStep> = runCatching {
        val source = step.recordedDisplay ?: return@runCatching step
        // Code security: imported geometry and points are untrusted; never clamp them into another location.
        require(valid(source) && current != null && valid(current)) { "Recorded or current display geometry is unavailable or invalid" }
        require(source.rotation == current.rotation) { "Display rotation changed since recording; restore it or edit the step" }
        val sourceWidth = source.width!!; val sourceHeight = source.height!!
        val currentWidth = current.width!!; val currentHeight = current.height!!
        fun coordinate(value: Any?, from: Int, to: Int): Int {
            require(value is Number) { "Recorded coordinate must be an integer" }
            val coordinate = try { BigDecimal(value.toString()).intValueExact() } catch (_: NumberFormatException) {
                throw IllegalArgumentException("Recorded coordinate must be an integer")
            } catch (_: ArithmeticException) {
                throw IllegalArgumentException("Recorded coordinate must be an integer")
            }
            require(coordinate in 0 until from) { "Recorded coordinate is outside the original display" }
            return (coordinate.toLong() * to / from).toInt()
        }
        fun point(values: Map<String, Any?>): Map<String, Any?> = values + mapOf(
            "x" to coordinate(values["x"], sourceWidth, currentWidth),
            "y" to coordinate(values["y"], sourceHeight, currentHeight)
        )
        val mapped = when (step.toolName) {
            "phone_click", "phone_long_click" -> {
                require(step.toolName != "phone_click" || listOf("image_width", "image_height", "screen_width", "screen_height",
                    "crop_id", "crop_left", "crop_top", "crop_right", "crop_bottom").none(step.arguments::containsKey)) {
                    "Recorded display geometry cannot be combined with screenshot coordinates; edit the step"
                }
                point(step.arguments)
            }
            "phone_gesture" -> {
                val points = step.arguments["points"] as? List<*> ?: error("Recorded gesture points are invalid")
                require(points.size in 2..PhoneActionSupport.MAX_GESTURE_POINTS) { "Recorded gesture points are invalid" }
                val mappedPoints = points.map { value ->
                    val item = value as? Map<*, *> ?: error("Recorded gesture point is invalid")
                    require(item.keys.all { it is String }) { "Recorded gesture point is invalid" }
                    @Suppress("UNCHECKED_CAST")
                    point(item as Map<String, Any?>)
                }
                step.arguments + ("points" to mappedPoints)
            }
            "phone_recorded_multi_touch" -> {
                val gson = Gson()
                val plan = gson.toJsonTree(step.arguments["plan"])
                val samples = RecordedMultiTouchCodec.decode(plan, sourceWidth, sourceHeight)
                    ?: error("Recorded multi-touch plan is invalid")
                val mappedSamples = samples.map { sample -> sample.copy(pointers = sample.pointers.map { pointer ->
                    pointer.copy(x = coordinate(pointer.x, sourceWidth, currentWidth), y = coordinate(pointer.y, sourceHeight, currentHeight))
                }) }
                require(RecordedMultiTouchSchedule.valid(mappedSamples, currentWidth, currentHeight)) { "Mapped multi-touch plan is invalid" }
                step.arguments + ("plan" to gson.fromJson(RecordedMultiTouchCodec.encode(mappedSamples), Any::class.java))
            }
            else -> error("Recorded display geometry cannot be used with this action; edit the step")
        }
        step.copy(arguments = mapped)
    }

    private fun valid(display: RecordedDisplay): Boolean =
        display.width != null && display.width in 2..16384 && display.height != null && display.height in 2..16384 &&
            display.rotation != null && display.rotation in 0..3
}
