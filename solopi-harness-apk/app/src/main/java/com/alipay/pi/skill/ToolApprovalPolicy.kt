package com.alipay.pi.skill

import com.alipay.pi.skill.builtin.SecondaryDisplayTools
import com.alipay.pi.skill.builtin.PermissionSetupSkill

/** Deterministic execution gate driven by RunningConfig.approvalLevel. */
object ToolApprovalPolicy {

    private val highRiskTools = setOf(
        "phone_shell", "phone_input_text", "phone_input_text_at", "phone_legacy_input_node", "secondary_wechat_prepare_message", "secondary_wechat_write_message", "secondary_wechat_adopt_draft", "secondary_wechat_send_prepared", "write_clipboard", "send_notification",
        "execute_python", "execute_python_file", "install_python_package",
        "uninstall_python_package", "execute_javascript", "run_npm_command",
        "install_node_package", "memory_delete",
        "phone_force_stop_app", "phone_reload_app", "phone_clear_app_data",
        "phone_handle_alert", "start_performance_session", "stop_performance_session",
        "upload_performance_session", "start_performance_stress", "stop_performance_stress",
        "start_screen_recording", "mark_screen_recording_action", "stop_screen_recording",
        "upload_screen_recording_analysis", "delete_screen_recording", "execute_solopi_scheme",
        "start_network_restriction", "stop_network_restriction",
        "start_test_case_recording", "stop_test_case_recording", "discard_test_case_recording", "cancel_test_run"
    )

    private val readOnlyTools = setOf(
        PermissionSetupSkill.STATUS,
        com.alipay.pi.skill.builtin.SecondaryTakeoverSkill.NAME, // Requests user action; never moves a task without it.
        "get_current_time", "get_device_info", "read_clipboard", "memory_search",
        "list_agents", "list_configured_agents", "list_wechat_reply_candidates", "list_wechat_reply_rules", "list_python_packages", "check_accessibility_status",
        "phone_adb_status", "phone_get_ui_tree", "phone_get_element", "phone_screenshot", "phone_read_screen_text", "phone_list_apps", "secondary_wechat_observe_visible_contact",
        "phone_find_image", "phone_assert_image", "phone_wait_for_image",
        "phone_wait", "phone_wait_for_element", "list_test_cases", "get_test_case",
        "get_test_case_recording_status", "collect_performance", "web_search",
        "list_performance_sessions", "get_performance_session", "export_performance_session",
        "get_performance_stress_status", "get_screen_recording_status", "list_screen_recordings",
        "export_screen_recording", "get_network_restriction_status"
    )

    fun requiresApproval(
        level: String,
        toolName: String,
        instructionRead: Boolean = false,
        scriptExecution: Boolean = false,
        namedScreenshot: Boolean = false
    ): Boolean = when (level.uppercase()) {
        "STRICT" -> scriptExecution || namedScreenshot || (!instructionRead && (SecondaryDisplayTools.originalFor(toolName) ?: toolName) !in readOnlyTools)
        "SMART" -> scriptExecution || (SecondaryDisplayTools.originalFor(toolName) ?: toolName) in highRiskTools
        else -> false // AUTO and OFF preserve automatic execution.
    }
}
