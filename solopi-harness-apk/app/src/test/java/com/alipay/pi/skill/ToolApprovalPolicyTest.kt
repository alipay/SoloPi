package com.alipay.pi.skill

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolApprovalPolicyTest {
    @Test fun permissionStatusIsReadOnlyButOpeningSettingsIsNot() {
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "get_permission_status"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "open_permission_settings"))
    }

    @org.junit.Test fun namedScreenshotRequiresStrictApproval() {
        org.junit.Assert.assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_screenshot"))
        org.junit.Assert.assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_screenshot", namedScreenshot = true))
        org.junit.Assert.assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "secondary_screenshot", namedScreenshot = true))
        org.junit.Assert.assertFalse(ToolApprovalPolicy.requiresApproval("AUTO", "phone_screenshot", namedScreenshot = true))
    }
    @org.junit.Test fun manualWechatMutationsRemainApprovalGated() {
        for (name in listOf("secondary_wechat_prepare_message", "secondary_wechat_write_message", "secondary_wechat_adopt_draft", "secondary_wechat_send_prepared")) {
            org.junit.Assert.assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", name))
            org.junit.Assert.assertTrue(ToolApprovalPolicy.requiresApproval("SMART", name))
            org.junit.Assert.assertFalse(ToolApprovalPolicy.requiresApproval("AUTO", name))
        }
    }

    @Test
    fun secondaryAliasesRetainOriginalApprovalLevels() {
        for (level in listOf("STRICT", "SMART", "AUTO", "OFF")) {
            for ((alias, original) in listOf("secondary_input_text_at" to "phone_input_text_at",
                "secondary_click" to "phone_click", "secondary_screenshot" to "phone_screenshot",
                "secondary_handle_alert" to "phone_handle_alert")) {
                org.junit.Assert.assertEquals("$level $alias", ToolApprovalPolicy.requiresApproval(level, original),
                    ToolApprovalPolicy.requiresApproval(level, alias))
            }
        }
    }

    @Test
    fun customInstructionPrivilegesRequireValidatedOwnerAndScriptsUseCodeApproval() {
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "load_skill_fake"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "load_skill_owned", instructionRead = true))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "execute_skill_script_owned", scriptExecution = true))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "execute_skill_script_owned", scriptExecution = true))
        assertFalse(ToolApprovalPolicy.requiresApproval("AUTO", "execute_skill_script_owned", scriptExecution = true))
    }

    @Test
    fun autoAndOffPreserveAutomaticExecution() {
        assertFalse(ToolApprovalPolicy.requiresApproval("AUTO", "phone_shell"))
        assertFalse(ToolApprovalPolicy.requiresApproval("OFF", "phone_shell"))
    }

    @Test
    fun smartBlocksHighRiskButAllowsStructuredPhoneAction() {
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "phone_shell"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "phone_input_text_at"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_input_text_at"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "phone_clear_app_data"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "phone_force_stop_app"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "phone_handle_alert"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "start_performance_session"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "stop_performance_session"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "upload_performance_session"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "start_performance_stress"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "stop_performance_stress"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "start_screen_recording"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "mark_screen_recording_action"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "stop_screen_recording"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "upload_screen_recording_analysis"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "delete_screen_recording"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "execute_solopi_scheme"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "start_network_restriction"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "stop_network_restriction"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "start_test_case_recording"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "stop_test_case_recording"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "discard_test_case_recording"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "phone_click_element"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "list_performance_sessions"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "get_performance_stress_status"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "get_screen_recording_status"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "list_screen_recordings"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "get_network_restriction_status"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "export_screen_recording"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "phone_find_image"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "phone_assert_image"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "phone_gesture"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "get_test_case"))
        assertFalse(ToolApprovalPolicy.requiresApproval("SMART", "get_test_case_recording_status"))
    }

    @Test
    fun strictAllowsReadOnlyAndBlocksMutation() {
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "secondary_wechat_observe_visible_contact"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_get_ui_tree"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_get_element"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_wait_for_element"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_wait_for_image"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_reveal_and_wait_for_element"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "export_performance_session"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "get_performance_stress_status"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "get_screen_recording_status"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "export_screen_recording"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_find_image"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "phone_assert_image"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "get_test_case"))
        assertFalse(ToolApprovalPolicy.requiresApproval("STRICT", "get_test_case_recording_status"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_click_image"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_long_click_element"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_multi_click_element"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_long_click_image"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_multi_click_image"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_click_element_at"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_click_image_at"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_click_element_if_exists_at"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_click_image_if_exists"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_hide_keyboard_if_visible"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_legacy_replace_text"))
        assertTrue(ToolApprovalPolicy.requiresApproval("SMART", "phone_legacy_input_node"))
        assertTrue(ToolApprovalPolicy.requiresApproval("STRICT", "phone_click"))
    }
}
