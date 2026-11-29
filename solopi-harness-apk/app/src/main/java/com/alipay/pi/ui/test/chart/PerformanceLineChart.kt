package com.alipay.pi.ui.test.chart

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alipay.pi.R

/**
 * A simple line chart composable using Canvas (no third-party dependency).
 *
 * @param data Y-values to render.
 * @param xLabels X-axis labels corresponding to each data point.
 * @param title Chart title displayed above the chart.
 * @param yAxisLabel Unit label for the Y axis (e.g. "MB", "%", "fps").
 * @param lineColor Color for the line; defaults to the Material3 primary color.
 */
@Composable
fun PerformanceLineChart(
    data: List<Float?>,
    xLabels: List<String>,
    title: String,
    yAxisLabel: String,
    lineColor: Color = MaterialTheme.colorScheme.primary,
    xPositions: List<Float>? = null,
    onPointSelected: ((Int) -> Unit)? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        if (data.none { it != null } || data.size != xLabels.size || (xPositions != null && xPositions.size != data.size)) {
            Text(
                text = stringResource(R.string.test_chart_no_data),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return
        }

        val textColor = MaterialTheme.colorScheme.onSurfaceVariant
        val gridColor = MaterialTheme.colorScheme.outlineVariant

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .then(if (onPointSelected == null) Modifier else Modifier.pointerInput(data, xPositions) {
                    detectTapGestures { tap ->
                        val width = size.width - 80f
                        val height = size.height - 80f
                        val values = data.filterNotNull()
                        if (width > 0f && height > 0f && values.isNotEmpty()) {
                            val min = values.min()
                            val range = (values.max() - min).let { if (it == 0f) 1f else it }
                            data.indices.filter { data[it] != null }.minByOrNull { index ->
                                val x = 40f + width * (xPositions?.get(index) ?: index.toFloat() / (data.size - 1).coerceAtLeast(1))
                                val y = 40f + height * (1f - (data[index]!! - min) / range)
                                val dx = tap.x - x; val dy = tap.y - y
                                dx * dx + dy * dy
                            }?.let(onPointSelected)
                        }
                    }
                })
        ) {
            val padding = 40f
            val chartWidth = size.width - padding * 2
            val chartHeight = size.height - padding * 2
            if (chartWidth <= 0f || chartHeight <= 0f) return@Canvas

            val values = data.filterNotNull()
            val yMin = values.min()
            val yMax = values.max()
            val yRange = (yMax - yMin).let { if (it == 0f) 1f else it }

            // Draw grid lines and Y labels
            val gridCount = 4
            for (i in 0..gridCount) {
                val yFraction = i.toFloat() / gridCount
                val y = padding + chartHeight * (1f - yFraction)
                val value = yMin + yRange * yFraction

                drawLine(
                    color = gridColor,
                    start = Offset(padding, y),
                    end = Offset(padding + chartWidth, y),
                    strokeWidth = 1f
                )

                drawContext.canvas.nativeCanvas.drawText(
                    "%.1f".format(value),
                    0f,
                    y + 4f,
                    android.graphics.Paint().apply {
                        color = textColor.toArgb()
                        textSize = 20f
                        isAntiAlias = true
                    }
                )
            }

            // Draw Y axis label
            drawContext.canvas.nativeCanvas.drawText(
                yAxisLabel,
                0f,
                padding - 24f,
                android.graphics.Paint().apply {
                    color = textColor.toArgb()
                    textSize = 20f
                    isAntiAlias = true
                }
            )

            // Draw data line
            drawDataLine(data, padding, chartWidth, chartHeight, yMin, yRange, lineColor, xPositions)

            // Draw X labels
            val labelInterval = if (xLabels.size <= 8) 1 else xLabels.size / 6
            val paint = android.graphics.Paint().apply { color = textColor.toArgb(); textSize = 18f; isAntiAlias = true }
            val labelIndices = if (xPositions == null) xLabels.indices.step(labelInterval.coerceAtLeast(1)).toList()
                else timelineLabelIndices(xPositions, xLabels.map { paint.measureText(it) }, chartWidth)
            for (i in labelIndices) {
                val x = padding + chartWidth * (xPositions?.get(i) ?: (i.toFloat() / (data.size - 1).coerceAtLeast(1)))
                drawContext.canvas.nativeCanvas.drawText(
                    xLabels[i],
                    if (xPositions == null) x - 10f else (x - paint.measureText(xLabels[i]) / 2).coerceIn(padding, (padding + chartWidth - paint.measureText(xLabels[i])).coerceAtLeast(padding)),
                    size.height - 4f,
                    paint
                )
            }
        }
    }
}

/**
 * Dual-line chart for displaying two related metrics (e.g. rx + tx speed).
 */
@Composable
fun DualLineChart(
    data1: List<Float?>,
    data2: List<Float?>,
    xLabels: List<String>,
    title: String,
    yAxisLabel: String,
    label1: String,
    label2: String,
    color1: Color = MaterialTheme.colorScheme.primary,
    color2: Color = MaterialTheme.colorScheme.tertiary,
    xPositions: List<Float>? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
            horizontalArrangement = Arrangement.End
        ) {
            Text("● $label1", color = color1, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 8.dp))
            Text("● $label2", color = color2, style = MaterialTheme.typography.labelSmall)
        }
        if (data1.size != xLabels.size || data2.size != xLabels.size || (xPositions != null && xPositions.size != xLabels.size) || (data1 + data2).all { it == null }) {
            Text(
                text = stringResource(R.string.test_chart_no_data),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            return
        }

        val textColor = MaterialTheme.colorScheme.onSurfaceVariant
        val gridColor = MaterialTheme.colorScheme.outlineVariant

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
        ) {
            val padding = 40f
            val chartWidth = size.width - padding * 2
            val chartHeight = size.height - padding * 2
            if (chartWidth <= 0f || chartHeight <= 0f) return@Canvas

            val allValues = (data1 + data2).filterNotNull()
            val yMin = allValues.min()
            val yMax = allValues.max()
            val yRange = (yMax - yMin).let { if (it == 0f) 1f else it }

            // Grid
            val gridCount = 4
            for (i in 0..gridCount) {
                val yFraction = i.toFloat() / gridCount
                val y = padding + chartHeight * (1f - yFraction)
                val value = yMin + yRange * yFraction
                drawLine(color = gridColor, start = Offset(padding, y), end = Offset(padding + chartWidth, y), strokeWidth = 1f)
                drawContext.canvas.nativeCanvas.drawText(
                    "%.1f".format(value), 0f, y + 4f,
                    android.graphics.Paint().apply { color = textColor.toArgb(); textSize = 20f; isAntiAlias = true }
                )
            }
            drawContext.canvas.nativeCanvas.drawText(
                yAxisLabel, 0f, padding - 24f,
                android.graphics.Paint().apply { color = textColor.toArgb(); textSize = 20f; isAntiAlias = true }
            )

            // Draw line 1
            drawDataLine(data1, padding, chartWidth, chartHeight, yMin, yRange, color1, xPositions)
            // Draw line 2
            drawDataLine(data2, padding, chartWidth, chartHeight, yMin, yRange, color2, xPositions)

            // X labels
            val xSize = maxOf(data1.size, data2.size, xLabels.size).coerceAtLeast(1)
            val labelInterval = if (xSize <= 8) 1 else xSize / 6
            val paint = android.graphics.Paint().apply { color = textColor.toArgb(); textSize = 18f; isAntiAlias = true }
            val labelIndices = if (xPositions == null) xLabels.indices.step(labelInterval.coerceAtLeast(1)).toList()
                else timelineLabelIndices(xPositions, xLabels.map { paint.measureText(it) }, chartWidth)
            for (i in labelIndices) {
                val x = padding + chartWidth * (xPositions?.get(i) ?: (i.toFloat() / (xSize - 1).coerceAtLeast(1)))
                drawContext.canvas.nativeCanvas.drawText(
                    xLabels[i], if (xPositions == null) x - 10f else (x - paint.measureText(xLabels[i]) / 2).coerceIn(padding, (padding + chartWidth - paint.measureText(xLabels[i])).coerceAtLeast(padding)), size.height - 4f,
                    paint
                )
            }
        }
    }
}

internal fun timelineLabelIndices(positions: List<Float>, widths: List<Float>, chartWidth: Float): List<Int> {
    require(positions.size == widths.size)
    var previousEnd = Float.NEGATIVE_INFINITY
    return positions.indices.filter { index ->
        val width = widths[index].coerceAtLeast(0f)
        val left = (positions[index] * chartWidth - width / 2).coerceIn(0f, (chartWidth - width).coerceAtLeast(0f))
        if (left < previousEnd + 8f) false else {
            previousEnd = left + width
            true
        }
    }
}

internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDataLine(
    data: List<Float?>,
    padding: Float,
    chartWidth: Float,
    chartHeight: Float,
    yMin: Float,
    yRange: Float,
    color: Color,
    xPositions: List<Float>? = null
) {
    if (data.isEmpty()) return
    val path = Path()
    fun point(index: Int, value: Float): Offset {
        val x = padding + chartWidth * (xPositions?.get(index) ?: (index.toFloat() / (data.size - 1).coerceAtLeast(1)))
        val y = padding + chartHeight * (1f - (value - yMin) / yRange)
        return Offset(x, y)
    }
    var connected = false
    data.forEachIndexed { index, value ->
        if (value == null) connected = false else {
            val p = point(index, value)
            if (connected) path.lineTo(p.x, p.y) else path.moveTo(p.x, p.y)
            connected = true
        }
    }
    drawPath(path = path, color = color, style = Stroke(width = 3f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    data.forEachIndexed { index, value ->
        if (value != null && (data.size <= 500 ||
                (data.getOrNull(index - 1) == null && data.getOrNull(index + 1) == null))) {
            drawCircle(color = color, radius = 4f, center = point(index, value))
        }
    }
}

internal fun contiguousChartIndices(data: List<Float?>): List<List<Int>> {
    val segments = mutableListOf<MutableList<Int>>()
    var segment: MutableList<Int>? = null
    data.forEachIndexed { index, value ->
        if (value == null) {
            segment = null
        } else {
            if (segment == null) {
                segment = mutableListOf<Int>().also { segments.add(it) }
            }
            segment!!.add(index)
        }
    }
    return segments
}
