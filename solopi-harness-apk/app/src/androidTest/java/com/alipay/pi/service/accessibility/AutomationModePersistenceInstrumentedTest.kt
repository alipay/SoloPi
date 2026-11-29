package com.alipay.pi.service.accessibility

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import com.alipay.pi.R
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AutomationModePersistenceInstrumentedTest {
    @Test fun recordingPageShowsSettingsAndActiveSessionMode() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableModePage") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val settings = deps.soloPiSettings()
        val recording = deps.recording()
        val previous = settings.settingsFlow.first().automationFloatingControls
        val automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun matchLabel(node: AccessibilityNodeInfo, expected: String, click: Boolean = false): Boolean {
            val matches = node.text?.toString()?.contains(expected) == true ||
                node.contentDescription?.toString()?.contains(expected) == true
            if (matches && node.isVisibleToUser) {
                if (!click || node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                val parent = node.parent
                try {
                    if (parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
                } finally { parent?.recycle() }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try { if (matchLabel(child, expected, click)) return true } finally { child.recycle() }
            }
            return false
        }
        suspend fun awaitLabel(resource: Int, click: Boolean = false) {
            val expected = app.getString(resource)
            val found = withTimeoutOrNull(10_000) {
                while (true) {
                    val root = automation.rootInActiveWindow
                    val matched = try {
                        root != null && root.packageName?.toString() == app.packageName && matchLabel(root, expected, click)
                    } finally { root?.recycle() }
                    if (matched) break
                    delay(100)
                }
                true
            } ?: false
            assertTrue("Unable to ${if (click) "click" else "find"} $expected", found)
        }
        fun isLabelPresent(resource: Int): Boolean {
            val root = automation.rootInActiveWindow
            return try { root != null && root.packageName?.toString() == app.packageName && matchLabel(root, app.getString(resource)) }
            finally { root?.recycle() }
        }
        try {
            settings.updateSetting { it.copy(automationFloatingControls = false) }
            InstrumentationRegistry.getInstrumentation().startActivitySync(Intent().setClassName(app.packageName, "com.alipay.pi.ui.MainActivity")
                .putExtra("nav_tab", "record").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            awaitLabel(R.string.record_mode_direct)
            assertFalse("Mode details start closed", isLabelPresent(R.string.record_raw_mode))
            awaitLabel(R.string.record_mode_direct, click = true)
            awaitLabel(R.string.record_raw_mode)
            awaitLabel(R.string.test_report_close, click = true)
            settings.updateSetting { it.copy(automationFloatingControls = true) }
            awaitLabel(R.string.record_mode_floating, click = true)
            awaitLabel(R.string.record_mode_floating_hint)
            assertFalse("Floating mode must not offer raw touch recording", isLabelPresent(R.string.record_raw_mode))
            awaitLabel(R.string.test_report_close, click = true)
            assertTrue(recording.start("com.alipay.pi.test", floatingControlsEnabled = false))
            awaitLabel(R.string.record_mode_direct, click = true)
            awaitLabel(R.string.record_raw_mode)
            awaitLabel(R.string.test_report_close, click = true)
            recording.discard()
            awaitLabel(R.string.record_mode_floating, click = true)
            awaitLabel(R.string.record_mode_floating_hint)
            assertFalse("The next floating session must not offer raw touch recording", isLabelPresent(R.string.record_raw_mode))
            awaitLabel(R.string.test_report_close, click = true)
        } finally {
            recording.discard()
            settings.updateSetting { it.copy(automationFloatingControls = previous) }
        }
    }

    @Test fun verifyModeAcrossIndependentProcesses() = runBlocking {
        val stage = InstrumentationRegistry.getArguments().getString("disposableModeStage")
        assumeTrue(stage in setOf("initial", "verify_enabled", "verify_disabled"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val settings = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java).soloPiSettings()
        when (stage) {
            "initial" -> {
                assertFalse(settings.settingsFlow.first().automationFloatingControls)
                settings.updateSetting { it.copy(automationFloatingControls = true) }
                assertTrue(settings.settingsFlow.first().automationFloatingControls)
            }
            "verify_enabled" -> {
                assertTrue(settings.settingsFlow.first().automationFloatingControls)
                settings.updateSetting { it.copy(automationFloatingControls = false) }
            }
            "verify_disabled" -> assertFalse(settings.settingsFlow.first().automationFloatingControls)
        }
    }
}
