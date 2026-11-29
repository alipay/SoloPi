package com.alipay.pi.data.model

/**
 * Compatibility settings with a concrete SoloPi-AI runtime consumer.
 * Obsolete getevent, arbitrary patch, and legacy text-export switches are intentionally absent.
 */
data class SoloPiSettings(

    // === 录制回放设置 ===
    /** 录制和回放使用悬浮控制 */
    val automationFloatingControls: Boolean = false,
    /** 允许回放不同应用 */
    val allowReplayDifferentApp: Boolean = false,

    /** 回放前重启应用 */
    val restartAppOnPlay: Boolean = true,

    /** 最大等待时间(ms) */
    val maxWaitTimeMs: Long = 10000L,

    /** 最大滚动查找次数 */
    val maxScrollFindCount: Int = 2,

    /** 回放元素动作前短暂高亮定位到的节点 */
    val highlightReplayNode: Boolean = true,

    /** 全局参数 (JSON string) */
    val globalSettings: String = "{}",

    // === 显示设置 ===
    /** 截图分辨率 */
    val screenshotResolution: Int = 720,

    /** 显示系统应用 */
    val displaySystemApp: Boolean = false,

    /** 允许使用副屏操控手机 */
    val secondaryDisplayControlEnabled: Boolean = true,

    /** 显示副屏悬浮预览 */
    val secondaryDisplayPreviewEnabled: Boolean = true,

    /** 聊天副屏允许获得系统输入焦点 */
    val secondaryDisplayInteractiveFocusEnabled: Boolean = false,

    // === 数据设置 ===
    /** 自动清理文件天数（-1=不清理） */
    val autoClearFilesDays: Int = 3,

    /** ADB服务器地址 */
    val adbServer: String = "localhost:5555",

    /** 性能数据上传URL */
    val performanceUploadUrl: String = "",

    /** 录屏上传URL */
    val recordScreenUploadUrl: String = ""
) {
    fun normalized(): SoloPiSettings = copy(
        maxWaitTimeMs = maxWaitTimeMs.coerceIn(100L, 120_000L),
        maxScrollFindCount = maxScrollFindCount.coerceIn(0, 20),
        screenshotResolution = screenshotResolution.coerceIn(240, 2160),
        autoClearFilesDays = autoClearFilesDays.coerceIn(-1, 3650),
        adbServer = adbServer.trim().take(500).ifBlank { "localhost:5555" },
        performanceUploadUrl = performanceUploadUrl.trim().take(4_000),
        recordScreenUploadUrl = recordScreenUploadUrl.trim().take(4_000)
    )
}
