package com.alipay.pi.testing

object PerformanceMetrics {
    internal const val DEVICE_TARGET = "-"
    val all = listOf("CPU", "Memory", "Status", "FPS", "Network", "Battery", "Temperature", "Response")
    private val deviceItems = listOf("CPU", "Memory", "Network", "Battery", "Temperature")

    internal fun availableFor(target: String): List<String> = if (target == DEVICE_TARGET) deviceItems else all

    fun legacyItemNames(items: List<String>, language: String): List<String> {
        val names = legacyItems(language).associate { it.getValue("key") as String to it.getValue("name") as String }
        return items.map { names[it] ?: it }
    }
    fun legacyItems(language: String): List<Map<String, Any>> {
        val names = when (language) {
            "zh-TW" -> listOf("CPU", "記憶體", "處理程序狀態", "影格率", "網路", "電池", "溫度 (BETA)", "回應時間")
            "zh-CN" -> listOf("CPU", "内存", "进程状态", "帧率", "网络", "电池", "温度(BETA)", "响应耗时")
            else -> listOf("CPU", "Memory", "Process Status", "Frame Rate", "Network", "Battery", "Temperature(BETA)", "Response Time")
        }
        return all.mapIndexed { index, key ->
            val permissions = when (key) {
                "Battery" -> emptyList()
                "Response" -> listOf("android.settings.ACCESSIBILITY_SETTINGS")
                "FPS" -> listOf("adb", "toast:\${com.alipay.hulu.shared.R\$string.toast_message__turn_on_gfx_info}")
                else -> listOf("adb")
            }
            mapOf("key" to key, "name" to names[index], "permissions" to permissions,
                "tip" to "", "trigger" to if (key == "Battery" || key == "Network") "清零" else "")
        }
    }
    private val legacyNames = mapOf(
        "内存" to "Memory", "記憶體" to "Memory",
        "Response Time" to "Response", "响应耗时" to "Response", "回應時間" to "Response",
        "Frame Rate" to "FPS", "帧率" to "FPS", "影格率" to "FPS",
        "电池" to "Battery", "電池" to "Battery",
        "网络" to "Network", "網路" to "Network",
        "Process Status" to "Status", "进程状态" to "Status", "處理程序狀態" to "Status",
        "Temperature(BETA)" to "Temperature", "温度(BETA)" to "Temperature", "溫度 (BETA)" to "Temperature"
    )

    fun parse(raw: String?, requireNonEmptyEntries: Boolean = false): Set<String> {
        if (raw == null) return all.toSet()
        val entries = raw.split(',').map(String::trim)
        require(!requireNonEmptyEntries || entries.none(String::isEmpty)) { "Performance items cannot contain empty entries" }
        val values = entries.filter(String::isNotEmpty)
        require(values.isNotEmpty()) { "At least one performance item is required" }
        return values.map { value ->
            all.singleOrNull { it.equals(value, ignoreCase = true) }
                ?: legacyNames.entries.singleOrNull { it.key.equals(value, ignoreCase = true) }?.value
                ?: throw IllegalArgumentException("Unsupported performance item: $value")
        }.toSet()
    }
}
