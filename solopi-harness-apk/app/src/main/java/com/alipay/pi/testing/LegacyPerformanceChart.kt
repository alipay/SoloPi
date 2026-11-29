package com.alipay.pi.testing

internal data class LegacyPerformancePoint(val timestamp: Long, val value: Float, val extra: String = "")
internal data class LegacyPerformanceChart(val unit: String, val points: List<LegacyPerformancePoint>,
    val sampleCount: Int, val average: Double, val min: Float, val max: Float, val integral: Double)

internal data class PerformanceSeriesSummary(val average: Double, val min: Float, val max: Float, val integral: Double?)

internal fun <Point> summarizePerformanceSeries(
    points: List<Point>,
    time: (Point) -> Long,
    value: (Point) -> Float?
): PerformanceSeriesSummary? {
    var samples = 0
    var sum = 0.0
    var minimum = Float.POSITIVE_INFINITY
    var maximum = Float.NEGATIVE_INFINITY
    var integral: Double? = null
    var previous: Float? = null
    var previousTime = 0L
    for (point in points) {
        val current = value(point)?.takeIf(Float::isFinite)
        val timestamp = time(point)
        if (current != null) {
            samples++
            sum += current
            minimum = minOf(minimum, current)
            maximum = maxOf(maximum, current)
            val prior = previous
            if (prior != null && timestamp >= previousTime) {
                integral = (integral ?: 0.0) + (prior.toDouble() + current) * (timestamp - previousTime) / 2_000.0
            }
        }
        previous = current
        previousTime = timestamp
    }
    if (samples == 0) return null
    return PerformanceSeriesSummary(sum / samples, minimum, maximum, integral)
}

internal fun parseLegacyPerformanceChart(text: String): LegacyPerformanceChart = parseLegacyPerformanceChart(text.reader())

internal fun parseLegacyPerformanceChart(input: java.io.Reader, checkCancellation: () -> Unit = {}): LegacyPerformanceChart {
    val reader = input.buffered()
    fun nextLine(): String? {
        checkCancellation()
        val result = StringBuilder()
        while (true) {
            val char = reader.read()
            if (char < 0) return if (result.isEmpty()) null else result.toString()
            if (char == '\n'.code) return result.toString()
            if (char == '\r'.code) {
                reader.mark(1)
                if (reader.read() != '\n'.code) reader.reset()
                return result.toString()
            }
            require(result.length < 4096) { "Performance row exceeds limit" }
            result.append(char.toChar())
        }
    }
    val header = (nextLine() ?: throw IllegalArgumentException("Empty performance file")).removePrefix("\uFEFF")
    val unit = Regex("\\(([^()]*)\\)").find(header)?.groupValues?.get(1) ?: ""
    val points = ArrayList<LegacyPerformancePoint>()
    while (true) {
        val line = nextLine() ?: break
        if (line.isBlank()) continue
        require(line.length <= 4096) { "Performance row exceeds limit" }
        require(points.size < 100_000) { "Performance file has too many points" }
        val fields = line.split(',', limit = 4)
        require(fields.size >= 2) { "Invalid performance row" }
        val timestamp = fields[0].trim().toLongOrNull() ?: throw IllegalArgumentException("Invalid timestamp")
        val value = fields[1].trim().toFloatOrNull() ?: throw IllegalArgumentException("Invalid value")
        require(timestamp >= 0 && (points.isEmpty() || timestamp >= points.last().timestamp) && value.isFinite() && kotlin.math.abs(value) <= 1e12f) { "Invalid performance sample" }
        points.add(LegacyPerformancePoint(timestamp, value, fields.getOrElse(2) { "" }))
    }
    require(points.isNotEmpty()) { "Performance file has no samples" }
    val summary = requireNotNull(summarizePerformanceSeries(points, LegacyPerformancePoint::timestamp, LegacyPerformancePoint::value))
    return LegacyPerformanceChart(unit, chartPoints(points), points.size, summary.average, summary.min,
        summary.max, summary.integral ?: 0.0)
}

private fun chartPoints(points: List<LegacyPerformancePoint>): List<LegacyPerformancePoint> {
    if (points.size <= 2_002) return points
    val selected = ArrayList<LegacyPerformancePoint>(2_002)
    selected.add(points.first())
    val middleCount = points.size - 2
    repeat(1_000) { bucket ->
        val start = 1 + middleCount * bucket / 1_000
        val end = 1 + middleCount * (bucket + 1) / 1_000
        val range = start until end
        val min = range.minByOrNull { points[it].value }!!
        val max = range.maxByOrNull { points[it].value }!!
        selected.add(points[minOf(min, max)])
        if (min != max) selected.add(points[maxOf(min, max)])
    }
    selected.add(points.last())
    return selected
}
