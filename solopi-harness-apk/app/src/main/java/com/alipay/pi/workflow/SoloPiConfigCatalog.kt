package com.alipay.pi.workflow

import com.alipay.pi.data.model.SoloPiSettings

internal data class WorkflowConfigSpec(
    val key: String,
    val alias: String,
    val type: String,
    val description: String,
    val sensitive: Boolean = false,
    val appLanguage: Boolean = false,
    val min: Long? = null,
    val max: Long? = null,
    val read: ((SoloPiSettings) -> Any)? = null,
    val write: ((SoloPiSettings, Any) -> SoloPiSettings)? = null
) {
    val writable: Boolean get() = write != null || appLanguage

    fun parse(value: String): Any = when (type) {
        "boolean" -> when {
            value.equals("true", ignoreCase = true) -> true
            value.equals("false", ignoreCase = true) -> false
            else -> error("Boolean config requires true or false")
        }
        "int", "long" -> {
            val number = value.toLongOrNull() ?: error("Numeric config requires an integer")
            require((min == null || number >= min) && (max == null || number <= max)) {
                "Config value is outside the supported range"
            }
            if (type == "int") number.toInt() else number
        }
        else -> error("This config must be changed in Settings")
    }
}

internal object SoloPiConfigCatalog {
    val entries = listOf(
        WorkflowConfigSpec("KEY_USE_LANGUAGE", "language", "int", "App language", appLanguage = true, min = 0, max = 3),
        WorkflowConfigSpec("KEY_ALLOW_REPLAY_DIFFERENT_APP", "allowReplayDifferentApp", "boolean", "Allow cross-app replay", read = { it.allowReplayDifferentApp }, write = { s, v -> s.copy(allowReplayDifferentApp = v as Boolean) }),
        WorkflowConfigSpec("KEY_RESTART_APP_ON_PLAY", "restartAppOnPlay", "boolean", "Restart before replay", read = { it.restartAppOnPlay }, write = { s, v -> s.copy(restartAppOnPlay = v as Boolean) }),
        WorkflowConfigSpec("KEY_MAX_WAIT_TIME", "maxWaitTimeMs", "long", "Maximum wait time (ms)", min = 100, max = 120_000, read = { it.maxWaitTimeMs }, write = { s, v -> s.copy(maxWaitTimeMs = v as Long) }),
        WorkflowConfigSpec("KEY_MAX_SCROLL_FIND_COUNT", "maxScrollFindCount", "int", "Maximum scroll attempts", min = 0, max = 20, read = { it.maxScrollFindCount }, write = { s, v -> s.copy(maxScrollFindCount = v as Int) }),
        WorkflowConfigSpec("KEY_HIGHLIGHT_REPLAY_NODE", "highlightReplayNode", "boolean", "Highlight replay node", read = { it.highlightReplayNode }, write = { s, v -> s.copy(highlightReplayNode = v as Boolean) }),
        WorkflowConfigSpec("KEY_DISPLAY_SYSTEM_APP", "displaySystemApp", "boolean", "Show system apps", read = { it.displaySystemApp }, write = { s, v -> s.copy(displaySystemApp = v as Boolean) }),
        WorkflowConfigSpec("KEY_SCREENSHOT_RESOLUTION", "screenshotResolution", "int", "Screenshot resolution", min = 240, max = 2160, read = { it.screenshotResolution }, write = { s, v -> s.copy(screenshotResolution = v as Int) }),
        WorkflowConfigSpec("KEY_AUTO_CLEAR_FILES_DAYS", "autoClearFilesDays", "int", "Automatic cleanup age", min = -1, max = 3650, read = { it.autoClearFilesDays }, write = { s, v -> s.copy(autoClearFilesDays = v as Int) }),
        WorkflowConfigSpec("KEY_GLOBAL_SETTINGS", "globalSettings", "json", "Global replay parameters", sensitive = true, read = { it.globalSettings }),
        WorkflowConfigSpec("KEY_ADB_SERVER", "adbServer", "string", "ADB server", read = { it.adbServer }),
        WorkflowConfigSpec("KEY_PERFORMANCE_UPLOAD", "performanceUploadUrl", "string", "Performance upload URL", read = { it.performanceUploadUrl }),
        WorkflowConfigSpec("KEY_RECORD_SCREEN_UPLOAD", "recordScreenUploadUrl", "string", "Screen recording upload URL", read = { it.recordScreenUploadUrl })
    )

    fun find(key: String): WorkflowConfigSpec? = entries.firstOrNull { it.key == key || it.alias == key }
}
