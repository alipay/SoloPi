package com.alipay.pi.testing

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ManualResponseRecordingInstrumentedTest {
    @Test fun realTouchMarksAndStopCompletesRecording() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposableManualResponse") == "1")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as QwenPawApplication
        val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
        val repository = deps.screenRecordings()
        val adb = app.adbManager
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        var id: String? = null
        var automation: android.app.UiAutomation? = null
        try {
            withTimeout(20_000) { while (!adb.isLocalConnected) { adb.connect("127.0.0.1", port); if (!adb.isLocalConnected) delay(200) } }
            if (args.getString("disposableManualEditable") == "1") adb.executeShell("run-as com.alipay.pi.test touch files/solopi-manual-editable-fixture")
            automation = InstrumentationRegistry.getInstrumentation().getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            adb.executeShell("settings delete secure enabled_accessibility_services")
            adb.executeShell("settings put secure enabled_accessibility_services com.alipay.pi/com.alipay.pi.service.accessibility.AccessibilityCoreService")
            adb.executeShell("settings put secure accessibility_enabled 1")
            adb.executeShell("am start -n com.alipay.pi/.ui.MainActivity")
            android.util.Log.i("ManualResponseFixture", "waiting for accessibility")
            withTimeout(20_000) { while (!AccessibilityCoreService.isRunning()) delay(100) }
            val config = ScreenRecordingConfig(name = "manual response fixture", manualResponseTarget = "com.alipay.pi.test")
            id = repository.reserve(config).id
            deps.screenRecordingConsent().launch(app, requireNotNull(id), config)
            android.util.Log.i("ManualResponseFixture", "waiting for consent")
            fun click(node: AccessibilityNodeInfo?, labels: Set<String>): Boolean {
                node ?: return false
                if (node.text?.toString() in labels) {
                    if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                    var parent = node.parent
                    while (parent != null) {
                        val current = parent
                        try { if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true; parent = current.parent }
                        finally { current.recycle() }
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    try { if (click(child, labels)) return true } finally { child.recycle() }
                }
                return false
            }
            var entireScreen = android.os.Build.VERSION.SDK_INT < 34
            withTimeout(20_000) { while (true) {
                val root = automation.rootInActiveWindow
                val done = try {
                    if (!entireScreen) {
                        if (click(root, setOf("Share entire screen"))) entireScreen = true
                        else click(root, setOf("Share one app"))
                        false
                    } else click(root, setOf("Start now", "Start recording", "SHARE SCREEN"))
                } finally { root?.recycle() }
                if (done) break
                delay(100)
            } }
            automation = null
            android.util.Log.i("ManualResponseFixture", "waiting for target")
            withTimeout(30_000) { while (true) {
                val session = repository.getSession(requireNotNull(id))
                check(session?.status != ScreenRecordingStatus.FAILED) { session?.errorMessage.orEmpty() }
                val root = AccessibilityCoreService.instance?.rootInActiveWindow
                val target = try { root?.packageName?.toString() == "com.alipay.pi.test" } finally { root?.recycle() }
                if (session?.status == ScreenRecordingStatus.RECORDING && target) break
                delay(100)
            } }
            delay(1_000)
            if (args.getString("disposableManualWindowChange") == "1") {
                val previousWindowChange = requireNotNull(AccessibilityCoreService.instance).lastWindowChangeUptimeMs
                InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("manualResponse", "WINDOW_READY") })
                withTimeout(15_000) { while (adb.executeShell("test -f /data/local/tmp/solopi-manual-window-done") !is com.alipay.pi.service.adb.AdbResult.Success) delay(100) }
                delay(1_000)
                assertTrue("Window change must be observed", requireNotNull(AccessibilityCoreService.instance).lastWindowChangeUptimeMs > previousWindowChange)
                assertNull(repository.getSession(requireNotNull(id))?.actionOffsetMs)
                val failed = app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any {
                    it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString() ==
                        app.getString(com.alipay.pi.R.string.screen_record_manual_failed_stop)
                }
                assertTrue("Window change must be reported", failed)
                ScreenRecordingService.stop(app, requireNotNull(id))
                withTimeout(30_000) { while (repository.getSession(requireNotNull(id))?.status == ScreenRecordingStatus.RECORDING) delay(100) }
                val session = requireNotNull(repository.getSession(requireNotNull(id)))
                assertEquals(session.errorMessage, ScreenRecordingStatus.COMPLETED, session.status)
                assertNull(session.actionOffsetMs)
                assertTrue((session.videoSizeBytes ?: 0) > 0)
                return@runBlocking
            }
            if (args.getString("disconnectManualResponse") == "1") {
                ScreenRecordingService.stop(app, "stale-session")
                delay(500)
                assertEquals(ScreenRecordingStatus.RECORDING, repository.getSession(requireNotNull(id))?.status)
                adb.disconnect()
                var stopAction: android.app.PendingIntent? = null
                withTimeout(15_000) { while (true) {
                    val found = app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.firstOrNull {
                        it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString() ==
                            app.getString(com.alipay.pi.R.string.screen_record_manual_failed_stop)
                    }
                    if (found != null) {
                        stopAction = found.notification.actions?.singleOrNull { it.title == app.getString(com.alipay.pi.R.string.screen_record_stop) }?.actionIntent
                        if (stopAction != null) break
                    }
                    delay(100)
                } }
                requireNotNull(stopAction).send()
                withTimeout(30_000) { while (repository.getSession(requireNotNull(id))?.status == ScreenRecordingStatus.RECORDING) delay(100) }
                val failedCapture = requireNotNull(repository.getSession(requireNotNull(id)))
                assertEquals(failedCapture.errorMessage, ScreenRecordingStatus.COMPLETED, failedCapture.status)
                assertNull(failedCapture.actionOffsetMs)
                assertTrue((failedCapture.videoSizeBytes ?: 0) > 0)
                return@runBlocking
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("manualResponse", "OVERLAY_READY") })
            withTimeout(20_000) { while (adb.executeShell("test -f /data/local/tmp/solopi-manual-overlay-done") !is com.alipay.pi.service.adb.AdbResult.Success) delay(100) }
            delay(500)
            assertNull("Touch on the control must not become the action marker", repository.getSession(requireNotNull(id))?.actionOffsetMs)
            val readyElapsed = android.os.SystemClock.elapsedRealtime()
            InstrumentationRegistry.getInstrumentation().sendStatus(1, Bundle().apply { putString("manualResponse", "READY") })
            withTimeout(20_000) { while (repository.getSession(requireNotNull(id))?.actionOffsetMs == null) delay(100) }
            val observedElapsed = android.os.SystemClock.elapsedRealtime()
            val marked = requireNotNull(repository.getSession(requireNotNull(id)))
            val markerElapsed = requireNotNull(marked.startedElapsedRealtimeMs) + requireNotNull(marked.actionOffsetMs)
            assertTrue("Touch release should be timed between ready and observation", markerElapsed in readyElapsed..observedElapsed)
            delay(1_000)
            val stopY = args.getString("manualStopY")?.toIntOrNull() ?: 260
            require(stopY in 0..3000)
            adb.executeShell("input tap 1000 $stopY")
            withTimeout(30_000) { while (repository.getSession(requireNotNull(id))?.status == ScreenRecordingStatus.RECORDING) delay(100) }
            val session = requireNotNull(repository.getSession(requireNotNull(id)))
            assertEquals(session.errorMessage, ScreenRecordingStatus.COMPLETED, session.status)
            assertNotNull(session.actionOffsetMs)
            assertTrue((session.videoSizeBytes ?: 0) > 0)
            val analysis = deps.screenRecordingAnalyzer().analyzeAndPersist(requireNotNull(id))
            assertEquals(session.actionOffsetMs, analysis.actionOffsetMs)
        } finally {
            if (args.getString("disposableManualEditable") == "1" && adb.isLocalConnected) adb.executeShell("run-as com.alipay.pi.test rm -f files/solopi-manual-editable-fixture")
            id?.let { recordingId ->
                val session = repository.getSession(recordingId)
                if (session?.status == ScreenRecordingStatus.PENDING_PERMISSION) repository.cancelPending(recordingId)
                if (session?.status == ScreenRecordingStatus.RECORDING || session?.status == ScreenRecordingStatus.STARTING) {
                    ScreenRecordingService.stop(app, recordingId)
                    withTimeout(30_000) { while (repository.getSession(recordingId)?.status in setOf(ScreenRecordingStatus.RECORDING, ScreenRecordingStatus.STARTING)) delay(100) }
                }
                repository.getSession(recordingId)?.let { repository.delete(recordingId) }
            }
            adb.executeShell("rm -f /data/local/tmp/solopi-manual-overlay-done")
            adb.executeShell("rm -f /data/local/tmp/solopi-manual-window-done")
            adb.disconnect()
        }
    }
}
