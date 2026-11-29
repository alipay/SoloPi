package com.alipay.pi.compat

data class SoloPiCompatibilityCapability(
    val sourcePluginId: String,
    val sourceArtifacts: List<String>,
    val capability: String,
    val replacement: String,
    val replacementTools: List<String>,
    val status: String = STATUS_BUILT_IN
) {
    companion object {
        const val STATUS_BUILT_IN = "built_in"
    }
}

/** Audited replacements for every plugin artifact shipped in the SoloPi source baseline. */
object SoloPiCompatibilityCatalog {
    const val DYNAMIC_CODE_POLICY = "unsigned_dynamic_code_rejected"

    val capabilities: List<SoloPiCompatibilityCapability> = listOf(
        SoloPiCompatibilityCapability(
            sourcePluginId = "hulu_imageCompare",
            sourceArtifacts = listOf(
                "hulu_imageCompare.zip",
                "hulu_imageCompare_v7a.zip",
                "hulu_imageCompare_v8a.zip"
            ),
            capability = "截图模板查找、断言和点击",
            replacement = "LocalImageMatcher",
            replacementTools = listOf("phone_find_image", "phone_assert_image", "phone_click_image")
        ),
        SoloPiCompatibilityCapability(
            sourcePluginId = "hulu_screenRecord",
            sourceArtifacts = listOf(
                "hulu_screenRecord_armeabi.zip",
                "hulu_screenRecord_v7a.zip",
                "hulu_screenRecord_v8a.zip"
            ),
            capability = "录屏与首响/稳定耗时分析",
            replacement = "ScreenRecordingService + ScreenRecordingAnalyzer",
            replacementTools = listOf(
                "start_screen_recording",
                "mark_screen_recording_action",
                "stop_screen_recording",
                "analyze_screen_recording",
                "export_screen_recording"
            )
        ),
        SoloPiCompatibilityCapability(
            sourcePluginId = "minicap",
            sourceArtifacts = listOf("hulu_minicap_7.zip"),
            capability = "屏幕采集",
            replacement = "Accessibility screenshot + protected ADB/shell fallback",
            replacementTools = listOf("phone_screenshot", "phone_get_ui_tree")
        ),
        SoloPiCompatibilityCapability(
            sourcePluginId = "scrcpytouch",
            sourceArtifacts = listOf("scrcpytouch.zip"),
            capability = "触控与文本注入",
            replacement = "Accessibility gestures + protected ADB/shell fallback",
            replacementTools = listOf(
                "phone_click",
                "phone_long_click",
                "phone_swipe",
                "phone_gesture",
                "phone_pinch",
                "phone_input_text"
            )
        )
    )
}
