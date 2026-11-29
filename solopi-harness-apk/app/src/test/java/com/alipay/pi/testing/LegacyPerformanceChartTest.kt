package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyPerformanceChartTest {
    @Test fun chartIntegrationBreaksAtMissingValuesAndResetBoundaries() {
        val points = listOf(0L to 4f, 1_000L to 6f, 2_000L to null, 3_000L to 10f,
            4_000L to null, 4_000L to 1f, 5_000L to 3f)
        val summary = requireNotNull(summarizePerformanceSeries(points, { it.first }, { it.second }))
        assertEquals(4.8, summary.average, 0.001)
        assertEquals(1f, summary.min, 0.001f)
        assertEquals(10f, summary.max, 0.001f)
        assertEquals(7.0, requireNotNull(summary.integral), 0.001)
    }

    @Test fun cancelledChartParsingStopsAndClosesStream() {
        val data = buildString { append("time,value\n"); repeat(1000) { append("$it,1\n") } }.toByteArray()
        var closed = false
        val source = object : java.io.ByteArrayInputStream(data) {
            override fun close() { closed = true; super.close() }
        }
        var checks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            BoundedLegacyChartStream(source, data.size.toLong()).use { stream ->
                parseLegacyPerformanceChart(stream.reader()) {
                    if (++checks == 10) throw java.util.concurrent.CancellationException("cancelled")
                }
            }
        }
        assertEquals(10, checks)
        assertTrue(closed)
    }
    @Test fun streamingParserAcceptsMixedLineEndingsAndMultibyteFields() {
        val bytes = "\uFEFFtime,CPU(%)\r\n1000,1,中文\r2000,3,结束\n".toByteArray(Charsets.UTF_8)
        val chart = BoundedLegacyChartStream(bytes.inputStream(), bytes.size.toLong()).use {
            parseLegacyPerformanceChart(it.reader(Charsets.UTF_8))
        }
        assertEquals(2, chart.sampleCount)
        assertEquals("中文", chart.points.first().extra)
        assertEquals("结束", chart.points.last().extra)
        assertThrows(java.io.IOException::class.java) {
            BoundedLegacyChartStream(bytes.inputStream(), bytes.size.toLong() - 1).use { parseLegacyPerformanceChart(it.reader(Charsets.UTF_8)) }
        }
    }

    @Test fun streamingParserRejectsOversizedLineBeforeAllocatingItAll() {
        val text = "time,value\n1,1," + "x".repeat(4096)
        assertThrows(IllegalArgumentException::class.java) { parseLegacyPerformanceChart(text.reader()) }
    }
    @Test fun readsIrregularTimesAndNegativeValues() {
        val chart = parseLegacyPerformanceChart("time,CPU(%)\n1000,-4,first\n1500,2\n4000,8,last\n")
        assertEquals("%", chart.unit)
        assertEquals(listOf(1000L, 1500L, 4000L), chart.points.map { it.timestamp })
        assertEquals(2.0, chart.average, 0.001)
        assertEquals(-4f, chart.min, 0f)
        assertEquals(8f, chart.max, 0f)
        assertEquals(12.0, chart.integral, 0.001)
        assertEquals("first", chart.points.first().extra)
    }

    @Test fun singleSampleHasZeroIntegral() {
        assertEquals(0.0, parseLegacyPerformanceChart("time,value\n1000,-3\n").integral, 0.0)
    }

    @Test fun rejectsEmptyInvalidAndUnorderedSamples() {
        listOf("", "time,value\n", "time,value\n2,NaN\n", "time,value\n3,1\n2,2\n", "time,value\n1,x\n").forEach {
            assertThrows(IllegalArgumentException::class.java) { parseLegacyPerformanceChart(it) }
        }
    }

    @Test fun rejectsExcessiveRows() {
        val text = buildString { append("time,value\n"); repeat(100_001) { append("$it,1\n") } }
        assertThrows(IllegalArgumentException::class.java) { parseLegacyPerformanceChart(text) }
    }

    @Test fun largeChartPreservesPeaksAndFullStatistics() {
        val text = buildString {
            append("time,value\n")
            repeat(20_000) { i -> append("$i,${if (i == 6_000) 10 else if (i == 6_001) -20 else 0}\n") }
        }
        val chart = parseLegacyPerformanceChart(text)
        assertEquals(20_000, chart.sampleCount)
        assertTrue(chart.points.size <= 2_002)
        assertEquals(0L, chart.points.first().timestamp)
        assertEquals(19_999L, chart.points.last().timestamp)
        assertTrue(chart.points.zipWithNext().all { (a, b) -> a.timestamp < b.timestamp })
        assertTrue(chart.points.any { it.value == 10f } && chart.points.any { it.value == -20f })
        assertEquals(-0.0005, chart.average, 0.0000001)
        assertEquals(-0.01, chart.integral, 0.0000001)
    }
}
