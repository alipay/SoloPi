package com.alipay.pi.testing

import com.google.gson.JsonObject
import com.google.gson.JsonNull
import java.util.Locale

/** Textual compatibility view of measured values; structured data remains authoritative. */
internal object PerformanceDisplayValues {
    fun format(items: List<String>, structured: JsonObject, language: String, targetPackage: String? = null): JsonObject = JsonObject().apply {
        val names = PerformanceMetrics.legacyItems(language).associate { it.getValue("key") as String to it.getValue("name") as String }
        items.forEach { key ->
            val data = structured.get(key)?.takeIf { it.isJsonObject }?.asJsonObject
            fun number(field: String): Double? = data?.get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() }
            fun pair(a: String, b: String, pattern: String): String? {
                val first = number(a) ?: return null
                val second = number(b) ?: return null
                return String.format(Locale.ROOT, pattern, first, second)
            }
            val legacyText = when (key) {
                "CPU" -> {
                    val app = number("appCpuPercent")
                    val total = number("totalCpuPercent")
                    val primary = data?.get("processes")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.mapNotNull { it.takeIf { item -> item.isJsonObject }?.asJsonObject }
                        ?.filter { it.get("name")?.takeIf { name -> name.isJsonPrimitive && name.asJsonPrimitive.isString }?.asString == targetPackage && !targetPackage.isNullOrBlank() }
                        ?.singleOrNull()
                    val legacyApp = primary?.get("cpuDeviceShareWithChildrenPercent")
                        ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() && it >= 0 }
                    val appLabel = when (language) { "zh-CN" -> "应用"; "zh-TW" -> "應用程式"; else -> "App" }
                    val globalLabel = when (language) { "zh-CN" -> "全局"; "zh-TW" -> "全域"; else -> "Global" }
                    when {
                        total != null && legacyApp != null -> String.format(Locale.ROOT, "%s:%.2f%%%s:%.2f%%", appLabel, legacyApp, globalLabel, total)
                        total != null && app == null -> String.format(Locale.ROOT, "%s:%.2f%%", globalLabel, total)
                        else -> null
                    }
                }
                "Status" -> {
                    val size = number("processVmSizeMb")
                    val rss = number("processVmRssMb")
                    val threads = number("processThreadCount")
                    if (size != null && rss != null && threads != null && threads >= 0 && threads % 1.0 == 0.0) {
                        String.format(Locale.ROOT, "VmSize: %.2fMB\nVmRSS: %.2fMB\nThreadCount: %.0f", size, rss, threads)
                    } else null
                }
                "Temperature" -> number("cpuTemperatureC")?.let { String.format(Locale.ROOT, "CPU: %.1f°C", it) }
                "Battery" -> pair("batteryCurrentMa", "batteryPowerMw", when (language) {
                    "zh-CN" -> "瞬时电流:%.1fmA/瞬时功率:%.1fmW"
                    "zh-TW" -> "即時電流：%.1fmA/即時功率：%.1fmW"
                    else -> "Instant Current:%.1fmA/Instant power:%.1fmW"
                })
                "Memory" -> pair("appPssMb", "appPrivateDirtyMb", "pss:%.2fMB/privateDirty:%.2fMB")
                    ?: pair("availMemMb", "totalMemMb", when (language) {
                        "zh-CN" -> "可用内存:%.0fMB/总内存%.0fMB"
                        "zh-TW" -> "可用：%.0fMB/總計：%.0fMB"
                        else -> "Available:%.0fMB/Total:%.0fMB"
                    })
                "Response" -> pair("responseTimeMs", "refreshTimeMs", when (language) {
                    "zh-CN" -> "响应耗时: %.0fms/刷新耗时: %.0fms"
                    "zh-TW" -> "回應時間：%.0fms/畫面更新時間：%.0fms"
                    else -> "Response Time: %.0fms/Refresh Time: %.0fms"
                })
                "Network" -> {
                    val primary = data?.get("processes")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?.mapNotNull { it.takeIf { item -> item.isJsonObject }?.asJsonObject }
                        ?.filter { it.get("name")?.takeIf { name -> name.isJsonPrimitive && name.asJsonPrimitive.isString }?.asString == targetPackage && !targetPackage.isNullOrBlank() }
                        ?.singleOrNull()
                    fun processNumber(field: String) = primary?.get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                        ?.let { runCatching { it.asDouble }.getOrNull() }?.takeIf { it.isFinite() && it >= 0 }
                    val rx = processNumber("wlanNamespaceRxKb")
                    val tx = processNumber("wlanNamespaceTxKb")
                    val rxRate = processNumber("wlanNamespaceRxKbS")
                    val txRate = processNumber("wlanNamespaceTxKbS")
                    if (rx != null && tx != null && rxRate != null && txRate != null) {
                        val pattern = when (language) {
                            "zh-CN" -> "WLAN 命名空间（可能共享）\n%s:下%.1fK/累计%.1fK\n%s:上%.1fK/累计%.1fK"
                            "zh-TW" -> "WLAN 命名空間（可能共用）\n%s：下載 %.1fK/累計 %.1fK\n%s：上傳 %.1fK/累計 %.1fK"
                            else -> "WLAN namespace (may be shared)\n%s:Down%.1fK/Accum%.1fK\n%s:Up%.1fK/Accum%.1fK"
                        }
                        String.format(Locale.ROOT, pattern, targetPackage, rxRate, rx, targetPackage, txRate, tx)
                    } else null
                }
                "FPS" -> {
                    val fps = number("legacyFpsEstimate")
                    val count = number("legacyJankyFrames")
                    val max = number("legacyMaxFrameMs")
                    val percent = number("legacyJankPercent")
                    if (fps != null && fps > 0 && count != null && max != null && percent != null) {
                        val pattern = when (language) {
                            "zh-CN" -> "帧率:%.0f/延迟数:%.0f/最长延迟:%.0fms/延迟占比:%.2f%%"
                            "zh-TW" -> "影格率：%.0f/延遲次數：%.0f/最長延遲：%.0fms/延遲比例：%.2f%%"
                            else -> "Framerate:%.0f/Jank Count:%.0f/Max Jank Time:%.0fms/Jank Percentage:%.2f%%"
                        }
                        String.format(Locale.ROOT, pattern, fps, count, max, percent)
                    } else null
                }
                else -> null
            }
            val fields = when (key) {
                "CPU" -> listOf("appCpuPercent" to "App CPU (single-core %)", "totalCpuPercent" to "Device CPU (%)")
                "Memory" -> listOf("appPssMb" to "PSS (MB)", "appPrivateDirtyMb" to "Private dirty (MB)", "availMemMb" to "Available (MB)", "totalMemMb" to "Total (MB)")
                "Status" -> listOf("processVmSizeMb" to "VmSize (MB)", "processVmRssMb" to "VmRSS (MB)", "processThreadCount" to "Threads")
                "FPS" -> listOf("legacyFpsEstimate" to "FPS (estimate)", "legacyJankyFrames" to "Janky frames", "legacyMaxFrameMs" to "Max jank (ms)", "legacyJankPercent" to "Jank (%)")
                "Network" -> listOf("rxSpeedKbS" to "Receive (KB/s)", "txSpeedKbS" to "Send (KB/s)", "appUidRxBytes" to "UID received (bytes)", "appUidTxBytes" to "UID sent (bytes)")
                "Battery" -> listOf("batteryCurrentMa" to "Current (mA)", "batteryPowerMw" to "Power (mW)")
                "Temperature" -> listOf("cpuTemperatureC" to "CPU (°C)", "batteryTemperatureC" to "Battery (°C)")
                "Response" -> listOf("responseTimeMs" to "Response (ms)", "refreshTimeMs" to "Refresh (ms)")
                else -> emptyList()
            }
            val parts = fields.mapNotNull { (field, label) ->
                val value = data?.get(field)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } ?: return@mapNotNull null
                val number = runCatching { value.asDouble }.getOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null
                "$label: ${String.format(Locale.ROOT, "%.2f", number)}"
            }
            val name = names[key] ?: key
            if (legacyText != null) addProperty(name, legacyText)
            else if (parts.isEmpty()) add(name, JsonNull.INSTANCE) else addProperty(name, parts.joinToString(" / "))
        }
    }
}
