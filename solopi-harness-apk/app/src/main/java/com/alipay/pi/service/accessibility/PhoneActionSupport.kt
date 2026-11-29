package com.alipay.pi.service.accessibility

import kotlin.math.roundToInt

/** Pure validation and geometry helpers shared by SoloPi-compatible phone actions. */
object PhoneActionSupport {
    internal fun stopClickFallback(content: String): Boolean = runCatching {
        val json = com.google.gson.JsonParser.parseString(content).asJsonObject
        val retryable = json.get("retryable")
        json.get("code")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString in
            setOf("ambiguous_element", "stale_element") ||
            (retryable?.isJsonPrimitive == true && retryable.asJsonPrimitive.isBoolean && !retryable.asBoolean)
    }.getOrDefault(false)
    internal enum class NodeClickResult { ACCEPTED, REJECTED, UNCERTAIN }

    internal fun attemptNodeClick(action: () -> Boolean): NodeClickResult = try {
        if (action()) NodeClickResult.ACCEPTED else NodeClickResult.REJECTED
    } catch (error: kotlinx.coroutines.CancellationException) {
        throw error
    } catch (_: Exception) {
        NodeClickResult.UNCERTAIN
    }
    const val MAX_MULTI_CLICK_COUNT = 99
    const val MAX_GESTURE_POINTS = 32
    const val MAX_LEGACY_GESTURE_POINTS = 1024
    const val MAX_GESTURE_DURATION_MS = 30_000L
    const val MAX_ELEMENT_WAIT_MS = 120_000L

    private val packageNamePattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    data class ScreenPoint(val x: Int, val y: Int)
    data class ScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** Direction needed to bring a known off-screen rectangle into view, or null if visible/invalid. */
    fun offscreenDirection(rect: ScreenRect, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || rect.right <= rect.left || rect.bottom <= rect.top) return null
        return when {
            rect.bottom <= 0 -> "down"
            rect.top >= height -> "up"
            rect.right <= 0 -> "right"
            rect.left >= width -> "left"
            else -> null
        }
    }

    fun intersectsScreen(rect: ScreenRect, width: Int, height: Int): Boolean =
        width > 0 && height > 0 && rect.right > rect.left && rect.bottom > rect.top &&
            rect.left < width && rect.right > 0 && rect.top < height && rect.bottom > 0

    fun pointsWithinScreen(width: Int, height: Int, points: List<ScreenPoint>): Boolean =
        width > 0 && height > 0 && points.isNotEmpty() && points.all { it.x in 0 until width && it.y in 0 until height }

    fun nodeScrollPoints(width: Int, height: Int, rect: ScreenRect, direction: String,
                         percent: Int, fx: Double, fy: Double): List<ScreenPoint>? {
        if (width <= 20 || height <= 80 || rect.left < 0 || rect.top < 0 || rect.right > width || rect.bottom > height ||
            rect.right <= rect.left || rect.bottom <= rect.top || percent !in 1..1000 ||
            !fx.isFinite() || !fy.isFinite() || fx !in 0.0..1.0 || fy !in 0.0..1.0) return null
        val startX = (rect.left + (rect.right - rect.left) * fx).toInt().coerceIn(10, width - 10)
        val startY = (rect.top + (rect.bottom - rect.top) * fy).toInt().coerceIn(40, height - 40)
        val horizontal = direction == "left" || direction == "right"
        val distance = (if (horizontal) rect.right - rect.left else rect.bottom - rect.top).toLong() * percent / 100
        val (dx, dy) = when (direction) {
            "up" -> 0L to -distance
            "down" -> 0L to distance
            "left" -> -distance to 0L
            "right" -> distance to 0L
            else -> return null
        }
        val endX = (startX.toLong() + dx).coerceIn(10L, (width - 10).toLong()).toInt()
        val endY = (startY.toLong() + dy).coerceIn(40L, (height - 40).toLong()).toInt()
        return listOf(ScreenPoint(startX, startY), ScreenPoint(endX, endY))
    }

    fun scrollPoints(width: Int, height: Int, direction: String, percent: Int): List<ScreenPoint>? {
        if (width <= 0 || height <= 0 || percent !in 1..90) return null
        val cx = width / 2
        val cy = height / 2
        val horizontal = direction == "left" || direction == "right"
        val distance = ((if (horizontal) width else height).toLong() * percent / 100).toInt()
        return when (direction) {
            "up" -> listOf(ScreenPoint(cx, cy + distance / 2), ScreenPoint(cx, cy + distance / 2 - distance))
            "down" -> listOf(ScreenPoint(cx, cy - distance / 2), ScreenPoint(cx, cy - distance / 2 + distance))
            "left" -> listOf(ScreenPoint(cx + distance / 2, cy), ScreenPoint(cx + distance / 2 - distance, cy))
            "right" -> listOf(ScreenPoint(cx - distance / 2, cy), ScreenPoint(cx - distance / 2 + distance, cy))
            else -> null
        }
    }

    data class PinchStrokes(
        val firstStart: ScreenPoint,
        val firstEnd: ScreenPoint,
        val secondStart: ScreenPoint,
        val secondEnd: ScreenPoint
    )

    fun isValidPackageName(value: String): Boolean = packageNamePattern.matches(value)

    fun validateMultiClick(count: Int, intervalMs: Long): String? = when {
        count !in 1..MAX_MULTI_CLICK_COUNT -> "count must be between 1 and $MAX_MULTI_CLICK_COUNT"
        intervalMs !in 20L..2_000L -> "interval_ms must be between 20 and 2000"
        else -> null
    }

    internal fun multiClickWaitMs(intervalMs: Long, elapsedMs: Long): Long =
        (intervalMs - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)

    fun legacyGestureDuration(segmentMs: Long, pointCount: Int): Long? {
        if (pointCount !in 2..MAX_LEGACY_GESTURE_POINTS || segmentMs <= 0 || segmentMs > MAX_GESTURE_DURATION_MS / (pointCount - 1)) return null
        return segmentMs * (pointCount - 1)
    }

    fun validateGesture(points: List<ScreenPoint>, durationMs: Long, legacyTiming: Boolean = false): String? = when {
        points.size !in 2..(if (legacyTiming) MAX_LEGACY_GESTURE_POINTS else MAX_GESTURE_POINTS) ->
            "points must contain between 2 and ${if (legacyTiming) MAX_LEGACY_GESTURE_POINTS else MAX_GESTURE_POINTS} entries"
        points.any { it.x < 0 || it.y < 0 } -> "gesture coordinates must be non-negative"
        durationMs !in (if (legacyTiming) 1L else 50L)..MAX_GESTURE_DURATION_MS ->
            "duration_ms must be between ${if (legacyTiming) 1 else 50} and $MAX_GESTURE_DURATION_MS"
        else -> null
    }

    fun validateElementWait(timeoutMs: Long, pollIntervalMs: Long): String? = when {
        timeoutMs !in 0L..MAX_ELEMENT_WAIT_MS ->
            "timeout_ms must be between 0 and $MAX_ELEMENT_WAIT_MS"
        pollIntervalMs !in 100L..2_000L -> "poll_interval_ms must be between 100 and 2000"
        else -> null
    }

    fun validateLegacyElementWait(timeoutMs: Long, pollIntervalMs: Long): String? = when {
        timeoutMs < 0L -> "legacy_timeout_ms must be non-negative"
        pollIntervalMs !in 100L..2_000L -> "poll_interval_ms must be between 100 and 2000"
        else -> null
    }

    fun pinchStrokes(
        centerX: Int,
        centerY: Int,
        startRadius: Int,
        endRadius: Int
    ): PinchStrokes? {
        if (centerX < 0 || centerY < 0 || startRadius < 1 || endRadius < 1 || startRadius == endRadius) {
            return null
        }
        val diagonal = 0.70710678
        fun point(radius: Int, direction: Int): ScreenPoint {
            val offset = (radius * diagonal).roundToInt() * direction
            return ScreenPoint(centerX + offset, centerY + offset)
        }
        return PinchStrokes(
            firstStart = point(startRadius, -1),
            firstEnd = point(endRadius, -1),
            secondStart = point(startRadius, 1),
            secondEnd = point(endRadius, 1)
        )
    }

    /** Keep legacy radii, rotating the axis when diagonal points would leave a landscape display. */
    fun legacyPinchStrokes(width: Int, height: Int, startRadius: Int, endRadius: Int): PinchStrokes? {
        if (width < 3 || height < 1) return null
        val cx = width / 2; val cy = height / 2
        val diagonal = pinchStrokes(cx, cy, startRadius, endRadius) ?: return null
        if (pointsWithinScreen(width, height, listOf(diagonal.firstStart, diagonal.firstEnd, diagonal.secondStart, diagonal.secondEnd))) return diagonal
        if (width <= height || maxOf(startRadius, endRadius) > width / 2) return null
        fun point(radius: Int, sign: Int): ScreenPoint = ScreenPoint((cx + sign * radius).coerceIn(0, width - 1), cy)
        return PinchStrokes(point(startRadius, -1), point(endRadius, -1), point(startRadius, 1), point(endRadius, 1))
    }
}
