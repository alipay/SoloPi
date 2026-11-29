package com.alipay.pi.skill.builtin

import com.alipay.pi.skill.ToolDefinition

internal object SecondaryDisplayToolPolicy {
    private val unsupported = setOf(
        "phone_press_home", "phone_press_recents",
        "phone_open_notifications", "phone_assert_toast", "phone_shell", "phone_force_stop_app", "phone_clear_app_data", "phone_reload_app",
        "phone_adb_connect", "phone_adb_disconnect", "phone_adb_pair"
    )

    fun isUnsupported(name: String): Boolean = name in unsupported

    fun allowsAutomaticElementScroll(secondaryDisplay: Boolean): Boolean = !secondaryDisplay

    fun visibleDefinitions(definitions: List<ToolDefinition>, secondaryDisplay: Boolean): List<ToolDefinition> =
        if (secondaryDisplay) definitions.filterNot { it.name.startsWith("phone_") || it.name == "check_accessibility_status" }
        else definitions.filterNot { SecondaryDisplayTools.isAlias(it.name) }
}
