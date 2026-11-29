package com.alipay.pi.testing

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class PerformanceDisplayValuesTest {
    @Test fun networkUsesUniqueCompleteNamespaceValuesAndLabelsSharing() {
        val primary = JsonObject().apply {
            addProperty("name", "sample.app")
            addProperty("wlanNamespaceRxKb", 12.5); addProperty("wlanNamespaceTxKb", 8.5)
            addProperty("wlanNamespaceRxKbS", 3.0); addProperty("wlanNamespaceTxKbS", 2.0)
        }
        val processes = com.google.gson.JsonArray().apply { add(primary) }
        val network = JsonObject().apply { add("processes", processes); addProperty("rxSpeedKbS", 99) }
        val values = JsonObject().apply { add("Network", network) }
        val en = PerformanceDisplayValues.format(listOf("Network"), values, "en", "sample.app").get("Network").asString
        assertEquals("WLAN namespace (may be shared)\nsample.app:Down3.0K/Accum12.5K\nsample.app:Up2.0K/Accum8.5K", en)
        assertTrue(PerformanceDisplayValues.format(listOf("Network"), values, "zh-CN", "sample.app").get("网络").asString.contains("可能共享"))
        assertTrue(PerformanceDisplayValues.format(listOf("Network"), values, "zh-TW", "sample.app").get("網路").asString.contains("可能共用"))
        fun fallback() = PerformanceDisplayValues.format(listOf("Network"), values, "en", "sample.app").get("Network").asString
        primary.remove("wlanNamespaceTxKbS")
        assertTrue(fallback().contains("Receive (KB/s): 99.00"))
        primary.addProperty("wlanNamespaceTxKbS", -1)
        assertTrue(fallback().contains("Receive (KB/s): 99.00"))
        primary.addProperty("wlanNamespaceTxKbS", 2)
        processes.add(primary.deepCopy())
        assertTrue(fallback().contains("Receive (KB/s): 99.00"))
        assertTrue(PerformanceDisplayValues.format(listOf("Network"), values, "en", "other.app").get("Network").asString.contains("Receive"))
    }
    @Test fun statusAndTemperatureUseSourceTextOnlyWhenMeasured() {
        val status = JsonObject().apply {
            addProperty("processVmSizeMb", 123.5); addProperty("processVmRssMb", 24.25); addProperty("processThreadCount", 7)
        }
        val values = JsonObject().apply {
            add("Status", status)
            add("Temperature", JsonObject().apply { addProperty("cpuTemperatureC", 42.5); addProperty("batteryTemperatureC", 30) })
        }
        val result = PerformanceDisplayValues.format(listOf("Status", "Temperature"), values, "en")
        assertEquals("VmSize: 123.50MB\nVmRSS: 24.25MB\nThreadCount: 7", result.get("Process Status").asString)
        assertEquals("CPU: 42.5°C", result.get("Temperature(BETA)").asString)
        status.remove("processThreadCount")
        assertFalse(PerformanceDisplayValues.format(listOf("Status"), values, "en").get("Process Status").asString.contains("ThreadCount"))
    }
    @Test fun cpuUsesLegacyLabelsWhenGlobalSampleIsAvailable() {
        val cpu = JsonObject().apply { addProperty("appCpuPercent", 12.5); addProperty("totalCpuPercent", 23.25) }
        val values = JsonObject().apply { add("CPU", cpu) }
        fun formatted(language: String) = PerformanceDisplayValues.format(listOf("CPU"), values, language).get("CPU").asString
        assertEquals("App CPU (single-core %): 12.50 / Device CPU (%): 23.25", formatted("en"))
        cpu.add("processes", com.google.gson.JsonArray().apply { add(JsonObject().apply {
            addProperty("name", "sample.app"); addProperty("cpuDeviceShareWithChildrenPercent", 3.25)
        }) })
        assertEquals("App:3.25%Global:23.25%", PerformanceDisplayValues.format(listOf("CPU"), values, "en", "sample.app").get("CPU").asString)
        assertEquals("应用:3.25%全局:23.25%", PerformanceDisplayValues.format(listOf("CPU"), values, "zh-CN", "sample.app").get("CPU").asString)
        assertEquals("App CPU (single-core %): 12.50 / Device CPU (%): 23.25", PerformanceDisplayValues.format(listOf("CPU"), values, "en", "other.app").get("CPU").asString)
        val processes = cpu.getAsJsonArray("processes")
        processes.add(processes[0].deepCopy())
        assertEquals("App CPU (single-core %): 12.50 / Device CPU (%): 23.25", PerformanceDisplayValues.format(listOf("CPU"), values, "en", "sample.app").get("CPU").asString)
        processes.remove(1)
        processes[0].asJsonObject.addProperty("cpuDeviceShareWithChildrenPercent", -1)
        assertEquals("App CPU (single-core %): 12.50 / Device CPU (%): 23.25", PerformanceDisplayValues.format(listOf("CPU"), values, "en", "sample.app").get("CPU").asString)
        cpu.remove("appCpuPercent")
        assertEquals("全局:23.25%", formatted("zh-CN"))
        assertEquals("全域:23.25%", formatted("zh-TW"))
        assertEquals("Global:23.25%", formatted("en"))
        cpu.remove("totalCpuPercent")
        assertTrue(PerformanceDisplayValues.format(listOf("CPU"), values, "en").get("CPU").isJsonNull)
    }
    @Test fun fpsUsesCompleteEstimateWithoutInventingMissingFields() {
        val fps = JsonObject().apply {
            addProperty("legacyFpsEstimate", 57); addProperty("legacyJankyFrames", 2)
            addProperty("legacyMaxFrameMs", 50); addProperty("legacyJankPercent", 66.5)
        }
        val values = JsonObject().apply { add("FPS", fps) }
        assertEquals("帧率:57/延迟数:2/最长延迟:50ms/延迟占比:66.50%", PerformanceDisplayValues.format(listOf("FPS"), values, "zh-CN").get("帧率").asString)
        assertEquals("影格率：57/延遲次數：2/最長延遲：50ms/延遲比例：66.50%", PerformanceDisplayValues.format(listOf("FPS"), values, "zh-TW").get("影格率").asString)
        assertEquals("Framerate:57/Jank Count:2/Max Jank Time:50ms/Jank Percentage:66.50%", PerformanceDisplayValues.format(listOf("FPS"), values, "en").get("Frame Rate").asString)
        fps.remove("legacyMaxFrameMs")
        val partial = PerformanceDisplayValues.format(listOf("FPS"), values, "en").get("Frame Rate").asString
        assertTrue(partial.contains("57.00")); assertFalse(partial.contains("Max jank"))
    }
    @Test fun completeSamplesUseLegacyLocalizedDisplayFormats() {
        val values = JsonObject().apply {
            add("Battery", JsonObject().apply { addProperty("batteryCurrentMa", -12.5); addProperty("batteryPowerMw", 50.0) })
            add("Memory", JsonObject().apply { addProperty("availMemMb", 100); addProperty("totalMemMb", 200) })
            add("Response", JsonObject().apply { addProperty("responseTimeMs", 10); addProperty("refreshTimeMs", 20) })
        }
        val cn = PerformanceDisplayValues.format(listOf("Battery", "Memory", "Response"), values, "zh-CN")
        assertEquals("瞬时电流:-12.5mA/瞬时功率:50.0mW", cn.get("电池").asString)
        assertEquals("可用内存:100MB/总内存200MB", cn.get("内存").asString)
        assertEquals("响应耗时: 10ms/刷新耗时: 20ms", cn.get("响应耗时").asString)
        val tw = PerformanceDisplayValues.format(listOf("Battery", "Memory", "Response"), values, "zh-TW")
        assertEquals("即時電流：-12.5mA/即時功率：50.0mW", tw.get("電池").asString)
        assertEquals("可用：100MB/總計：200MB", tw.get("記憶體").asString)
        assertEquals("回應時間：10ms/畫面更新時間：20ms", tw.get("回應時間").asString)
        val en = PerformanceDisplayValues.format(listOf("Battery", "Memory", "Response"), values, "en")
        assertEquals("Instant Current:-12.5mA/Instant power:50.0mW", en.get("Battery").asString)
        assertEquals("Available:100MB/Total:200MB", en.get("Memory").asString)
        assertEquals("Response Time: 10ms/Refresh Time: 20ms", en.get("Response Time").asString)
    }
    @Test fun usesLegacyDisplayNamesAndRetainsUnavailableValues() {
        val data = JsonObject().apply {
            add("Memory", JsonObject().apply { addProperty("appPssMb", 12.5) })
            add("Response", JsonObject().apply { addProperty("responseTimeMs", 42) })
        }
        val result = PerformanceDisplayValues.format(listOf("Memory", "Response", "CPU"), data, "zh-CN")
        assertTrue(result.get("内存").asString.contains("12.50"))
        assertTrue(result.get("响应耗时").asString.contains("42.00"))
        assertTrue(result.get("CPU").isJsonNull)
        assertFalse(result.has("Memory"))
        assertTrue(data.getAsJsonObject("Memory").get("appPssMb").isJsonPrimitive)
        assertEquals(listOf("内存", "响应耗时", "CPU"), PerformanceMetrics.legacyItemNames(listOf("Memory", "Response", "CPU"), "zh-CN"))
        assertEquals(result.keySet(), PerformanceMetrics.legacyItemNames(listOf("Memory", "Response", "CPU"), "zh-CN").toSet())
    }
}
