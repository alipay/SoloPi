package com.alipay.pi.testing

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.QwenPawApplication
import com.alipay.pi.R
import com.alipay.pi.data.db.PerformanceSessionStatus
import com.alipay.pi.data.model.ScreenRecordingConfig
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.debug.PhoneGateTestEntryPoint
import com.alipay.pi.ui.MainActivity
import com.alipay.pi.ui.UiMessage
import com.alipay.pi.ui.performance.PerformanceViewModel
import com.alipay.pi.ui.performance.ScreenRecordingViewModel
import com.google.gson.JsonParser
import dagger.hilt.android.EntryPointAccessors
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in device test. Run only on a disposable emulator with a local ADB transport. */
@RunWith(AndroidJUnit4::class)
class PerformanceLiveWorkflowInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as QwenPawApplication
    private val deps = EntryPointAccessors.fromApplication(app, PhoneGateTestEntryPoint::class.java)
    private val target = "com.alipay.pi.test"

    @Test fun previewRecordsTwiceFromOverlayAndAdjustsPressure() = runBlocking {
        requireDisposableDevice()
        val ui = automation()
        val repository = deps.performanceSessions()
        val resetEvents = deps.database().performanceResetEventDao()
        val state = deps.performancePreview().state
        val stress = deps.performanceStress().state
        val existing = repository.getHistorySessionIds().toSet()
        val hadOverlayPermission = Settings.canDrawOverlays(app)
        val ids = mutableSetOf<String>()
        var previewId: String? = null
        var failure: Throwable? = null
        try {
            val activity = openPerformancePage()
            val model = onMain { ViewModelProvider(activity)[PerformanceViewModel::class.java] }
            await("performance form ready") { model.state.value.formEnabled }
            onMain {
                model.setTargetPackage(target)
                model.setInterval(1_000)
            }
            shell(ui, "appops set com.alipay.pi SYSTEM_ALERT_WINDOW deny")
            await("overlay permission denied") { !Settings.canDrawOverlays(app) }
            click(ui, R.string.perf_monitor_direct)
            click(ui, R.string.perf_preview_start)
            assertNull(deps.performancePreview().state.value?.phase)
            assertNull(repository.runningSession())
            click(ui, R.string.perf_start_collection)
            await("preview requests overlay permission") {
                (model.state.value.error as? UiMessage.Resource)?.resId == R.string.perf_overlay_permission_required
            }
            assertEquals(existing, repository.getHistorySessionIds().toSet())
            shell(ui, "appops set com.alipay.pi SYSTEM_ALERT_WINDOW allow")
            await("overlay permission granted") { Settings.canDrawOverlays(app) }
            click(ui, R.string.perf_start_collection)
            await("preview opened target") {
                state.value?.phase == PerformancePreviewPhase.OBSERVING && foreground(ui) == target
            }
            previewId = requireNotNull(state.value).id
            await("live data") { find(ui, "PSS: ", exact = false) { it.text?.contains(" MB") == true } != null }
            assertEquals(existing, repository.getHistorySessionIds().toSet())
            assertNull(repository.runningSession())

            click(ui, R.string.perf_stress)
            slide(ui, R.string.perf_cpu_load, 15f)
            slide(ui, R.string.perf_memory_usage, 2f)
            slide(ui, R.string.perf_auto_stop, 35f)
            click(ui, R.string.perf_start_stress)
            await("pressure applied") {
                stress.value.active && stress.value.config?.cpuPercent == 15 && stress.value.allocatedMemoryMb == 2
            }
            val deadline = stress.value.endsAtMs
            slide(ui, R.string.perf_memory_usage, 4f)
            click(ui, R.string.perf_stress_apply)
            await("pressure adjusted") { stress.value.allocatedMemoryMb == 4 }
            assertEquals(deadline, stress.value.endsAtMs)
            click(ui, R.string.perf_stop_release)
            await("pressure released") { !stress.value.active && PerformanceStressService.gate.current() == null }
            slide(ui, R.string.perf_auto_stop, 3f)
            click(ui, R.string.perf_start_stress)
            await("timed pressure active") { stress.value.active }
            await("timed pressure released") {
                !stress.value.active && stress.value.stopReason == "duration_elapsed" && PerformanceStressService.gate.current() == null
            }
            click(ui, R.string.perf_preview_metrics)

            val overlay = click(ui, R.string.perf_preview_begin_record)
            await("first recording") { state.value?.phase == PerformancePreviewPhase.RECORDING }
            val first = requireNotNull(state.value?.sessionId).also(ids::add)
            PerformanceSessionService.beginPreviewRecording(app, previewId)
            await("first foreground process recorded") {
                repository.getSnapshots(first).any { sample ->
                    sample.processes.orEmpty().any { it.name == target && it.foreground && (it.pssMb ?: 0f) > 0f }
                }
            }
            shell(ui, "am start -n $target/com.alipay.pi.testing.PerformanceWorkerFixtureActivity --el busy_ms 6500")
            await("worker foreground process recorded") {
                repository.getSnapshots(first).any { sample ->
                    sample.processes.orEmpty().any { process ->
                        process.foreground && process.name == "$target:performance_worker" &&
                            (process.threadCount ?: 0) > 0 && (process.cpuPercent ?: 0f) > 0f
                    }
                }
            }
            val frameActivity = "$target/com.alipay.pi.testing.PerformanceFrameFixtureActivity"
            val launchFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            val launch = shell(ui, "am start -W -f $launchFlags -n $frameActivity --el slow_frame_ms 45 2>&1")
            assertTrue(launch, launch.contains("Status: ok") && launch.contains(frameActivity))
            await("window frames recorded") {
                repository.getSnapshots(first).any { it.fps != null && it.windowMaxFrameMs != null &&
                    (it.windowJankyFrames ?: 0) > 0 }
            }
            click(ui, R.string.perf_reset_network)
            await("reset boundary committed") { resetEvents.getBySession(first).any { it.metric == "Network" } }
            assertEquals(overlay, click(ui, R.string.perf_preview_stop_record))
            await("first recording saved and preview resumed") {
                state.value?.phase == PerformancePreviewPhase.OBSERVING &&
                    repository.getSession(first)?.status == PerformanceSessionStatus.COMPLETED
            }
            assertEquals(existing + first, repository.getHistorySessionIds().toSet())

            assertEquals(overlay, click(ui, R.string.perf_preview_begin_record))
            await("second recording") { state.value?.phase == PerformancePreviewPhase.RECORDING }
            val second = requireNotNull(state.value?.sessionId).also(ids::add)
            assertNotEquals(first, second)
            PerformanceSessionService.stop(app, first)
            await("second session samples") { repository.getSnapshots(second).size >= 2 }
            assertEquals(overlay, click(ui, R.string.perf_preview_stop_record))
            await("second recording saved and preview resumed") { state.value?.phase == PerformancePreviewPhase.OBSERVING }
            assertEquals(PerformanceSessionStatus.COMPLETED, repository.getSession(second)?.status)
            assertEquals(existing + setOf(first, second), repository.getHistorySessionIds().toSet())
            assertEquals(0, resetEvents.getBySession(second).size)
            for (id in ids) {
                val session = requireNotNull(repository.getSession(id))
                val samples = repository.getSnapshots(id)
                assertTrue(samples.isNotEmpty())
                assertTrue(samples.all { it.timestampMs >= session.startedAt })
                assertNull(samples.first().rxSpeedKbS)
                assertTrue(samples.first().deviceRxBytes == 0L)
                val json = JsonParser.parseString(requireNotNull(repository.exportSessionJson(id))).asJsonObject
                assertEquals(samples.size, json.getAsJsonArray("samples").size())
                val output = ByteArrayOutputStream()
                assertTrue(repository.exportSessionCsvZip(id, output))
                val network = ZipInputStream(ByteArrayInputStream(output.toByteArray())).use { zip ->
                    generateSequence { zip.nextEntry }.first { it.name.startsWith("sessionDeviceRx_Network_") }
                    zip.readBytes().toString(Charsets.UTF_8)
                }
                assertTrue(network.lineSequence().drop(1).first().contains(",0.0,"))
            }
            assertEquals(overlay, click(ui, R.string.perf_preview_end))
            await("preview closed") { state.value?.active != true }
            assertEquals(existing + ids, repository.getHistorySessionIds().toSet())
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            val cleanup = runCatching {
                shell(ui, "appops set com.alipay.pi SYSTEM_ALERT_WINDOW ${if (hadOverlayPermission) "allow" else "deny"}")
                state.value?.sessionId?.let { id -> ids += id; PerformanceSessionService.stop(app, id) }
                previewId?.let { id ->
                    await("finish recording cleanup") { state.value?.sessionId == null }
                    PerformanceSessionService.endPreview(app, id)
                    await("release preview cleanup") { state.value?.active != true }
                }
                val lease = PerformanceStressService.gate.current()
                if (lease?.adjustable == true) PerformanceStressService.stop(app, lease.generation)
                ids.forEach { repository.deleteSession(it) }
            }
            app.adbManager.disconnect()
            cleanup.exceptionOrNull()?.let { error -> if (failure == null) throw error else failure.addSuppressed(error) }
        }
    }

    @Test fun wholeDeviceCanBeSelectedAndRecordedWithoutLaunchingAnApp() = runBlocking {
        requireDisposableDevice()
        val ui = automation()
        check(Settings.canDrawOverlays(app))
        val repository = deps.performanceSessions()
        val preview = deps.performancePreview().state
        var id: String? = null
        var previewId: String? = null
        try {
            val activity = openPerformancePage()
            val model = onMain { ViewModelProvider(activity)[PerformanceViewModel::class.java] }
            click(ui, R.string.perf_choose_target)
            click(ui, R.string.perf_device_target)
            await("whole device selected") { model.state.value.targetPackage == PerformanceMetrics.DEVICE_TARGET }
            onMain { model.setInterval(1_000); model.startPreview() }
            await("whole device preview") { model.state.value.preview?.phase == PerformancePreviewPhase.OBSERVING }
            previewId = requireNotNull(preview.value).id
            assertEquals(app.packageName, foreground(ui))
            onMain { model.beginPreviewRecording() }
            await("whole device recording") { preview.value?.phase == PerformancePreviewPhase.RECORDING }
            val sessionId = requireNotNull(preview.value?.sessionId)
            id = sessionId
            await("device CPU, memory and traffic") {
                repository.getSnapshots(sessionId).any {
                    it.totalCpuPercent != null && it.totalMemMb != null && it.availMemMb != null &&
                        it.deviceRxBytes != null && it.deviceTxBytes != null
                }
            }
            PerformanceSessionService.stop(app, sessionId)
            await("saved device recording") {
                preview.value?.phase == PerformancePreviewPhase.OBSERVING &&
                    repository.getSession(sessionId)?.status == PerformanceSessionStatus.COMPLETED
            }
            val session = requireNotNull(repository.getSession(sessionId))
            assertEquals(PerformanceMetrics.DEVICE_TARGET, session.targetPackage)
            assertEquals(setOf("CPU", "Memory", "Network", "Battery", "Temperature"),
                PerformanceMetrics.parse(session.selectedItems))
            assertTrue(repository.getSnapshots(sessionId).all {
                it.appCpuPercent == null && it.appPssMb == null && it.processes.isNullOrEmpty() &&
                    it.appUidRxBytes == null && it.fps == null
            })
        } finally {
            val activeId = preview.value?.sessionId
            if (activeId != null) {
                id = activeId
                PerformanceSessionService.stop(app, activeId)
                await("finish whole device recording") { preview.value?.sessionId == null }
            }
            previewId?.let {
                PerformanceSessionService.endPreview(app, it)
                await("close whole device preview") { preview.value?.active != true }
            }
            id?.let { repository.deleteSession(it) }
            app.adbManager.disconnect()
        }
    }

    @Test fun coldLaunchKeepsARealVideoAndTimingResult() = runBlocking {
        requireDisposableDevice()
        val ui = automation()
        check(Settings.canDrawOverlays(app))
        val repository = deps.screenRecordings()
        var sessionId: String? = null
        try {
            shell(ui, "am start -n $target/com.alipay.pi.service.accessibility.ScrollFixtureActivity")
            await("fixture launched before cold start") { foreground(ui) == target }
            val oldPid = pidOf(ui, target)
            val activity = openPerformancePage()
            await("performance page foreground") { foreground(ui) == app.packageName }
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 480).apply {
                setInteger(MediaFormat.KEY_FRAME_RATE, 25)
                setInteger(MediaFormat.KEY_BIT_RATE, 1_600_000)
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            }
            val encoder = requireNotNull(MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format))
            val model = onMain { ViewModelProvider(activity)[ScreenRecordingViewModel::class.java] }
            onMain {
                model.setName("Cold start fixture")
                model.setVideoOptions(ScreenRecordingConfig(outputWidth = 720, outputHeight = 480,
                    bitrateKbps = 1600, frameRate = 25, encoderName = encoder))
                model.start(coldStartTarget = target)
            }
            await("consent requested for cold start") {
                sessionId = repository.activeSession()?.takeIf { it.config.coldStartTarget == target }?.id
                sessionId != null
            }
            val id = requireNotNull(sessionId)
            await("projection approval") {
                val button = setOf("Start now", "Start recording", "Share", "Share screen", "立即开始", "開始錄製")
                button.any { text -> find(ui, text) {
                    it.packageName?.toString() == "com.android.systemui" && it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } != null }
            }
            await("cold target relaunched with marker") {
                val session = repository.getSession(id)
                check(session?.status != ScreenRecordingStatus.FAILED) { session?.errorMessage.orEmpty() }
                session?.actionOffsetMs != null && foreground(ui) == target && pidOf(ui, target) != oldPid
            }
            delay(1_300)
            click(ui, R.string.screen_record_manual_stop)
            await("video finalized and automatically analyzed", 45_000) {
                repository.getSession(id)?.let { it.status == ScreenRecordingStatus.COMPLETED && it.analysis != null } == true
            }
            val saved = requireNotNull(repository.getSession(id))
            assertTrue((saved.actionOffsetMs ?: -1) > 0)
            assertTrue((saved.videoSizeBytes ?: 0) > 0)
            assertEquals(25, saved.config.frameRate)
            assertEquals(1600, saved.config.bitrateKbps)
            assertEquals(encoder, saved.config.encoderName)
            val video = requireNotNull(repository.managedVideoFile(saved))
            val metadata = MediaMetadataRetriever()
            try {
                metadata.setDataSource(video.absolutePath)
                assertEquals("720", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH))
                assertEquals("480", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
            } finally {
                metadata.release()
            }
            val analysis = requireNotNull(saved.analysis)
            assertTrue(analysis.sampledFrames > 1)
            assertTrue((analysis.firstResponseTimeMs ?: -1) >= 0)
        } finally {
            sessionId?.let { id ->
                if (repository.getSession(id)?.status == ScreenRecordingStatus.RECORDING) ScreenRecordingService.stop(app, id)
                await("recording cleanup") { repository.getSession(id)?.status !in
                    setOf(ScreenRecordingStatus.RECORDING, ScreenRecordingStatus.STARTING) }
                repository.delete(id)
            }
            app.adbManager.disconnect()
        }
    }

    private suspend fun requireDisposableDevice() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposablePerformanceLive") == "1")
        val port = requireNotNull(args.getString("localAdbPort")?.toIntOrNull())
        await("loopback ADB", 20_000) {
            if (!app.adbManager.isLocalConnected) app.adbManager.connect("127.0.0.1", port)
            app.adbManager.isLocalConnected
        }
    }

    private fun automation(): UiAutomation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        .also { ui ->
            val info = ui.serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            ui.serviceInfo = info
        }

    private fun openPerformancePage() = instrumentation.startActivitySync(Intent(app, MainActivity::class.java)
        .putExtra(MainActivity.EXTRA_NAV_TAB, "performance")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity

    private fun <T> onMain(action: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(action) }
        return requireNotNull(value).getOrThrow()
    }

    private suspend fun await(label: String, timeoutMs: Long = 25_000, condition: suspend () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!condition()) delay(100) }
        } catch (_: TimeoutCancellationException) {
            throw AssertionError("Timed out waiting for $label")
        }
    }

    private fun shell(ui: UiAutomation, command: String): String =
        ui.executeShellCommand(command).use { fd -> FileInputStream(fd.fileDescriptor).bufferedReader().readText() }

    private fun foreground(ui: UiAutomation): String? =
        PerformanceCollector.parseForegroundActivity(shell(ui,
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'"))?.substringBefore('/')

    private fun pidOf(ui: UiAutomation, packageName: String): String =
        shell(ui, "pidof $packageName").trim()

    private suspend fun click(ui: UiAutomation, label: Int): Int {
        var window = -1
        await(app.getString(label)) {
            window = find(ui, app.getString(label), action = ::clickNode) ?: -1
            window != -1
        }
        return window
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        var parent = node.parent
        while (parent != null) {
            val current = parent
            try {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                parent = current.parent
            } finally {
                current.recycle()
            }
        }
        return false
    }

    private suspend fun slide(ui: UiAutomation, label: Int, progress: Float) {
        await(app.getString(label)) {
            find(ui, app.getString(label)) { node ->
                node.contentDescription?.toString() == app.getString(label) &&
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, progress) })
            } != null
        }
    }

    private fun find(ui: UiAutomation, text: String, exact: Boolean = true, action: (AccessibilityNodeInfo) -> Boolean): Int? {
        fun visit(node: AccessibilityNodeInfo): Boolean {
            val value = node.text?.toString() ?: node.contentDescription?.toString().orEmpty()
            if ((if (exact) value.equals(text, ignoreCase = true) else value.contains(text)) && action(node)) return true
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try {
                    if (visit(child)) return true
                } finally {
                    child.recycle()
                }
            }
            return false
        }
        val windows = ui.windows
        try {
            for (window in windows) {
                val root = window.root ?: continue
                try {
                    if (visit(root)) return window.id
                } finally { root.recycle() }
            }
        } finally { windows.forEach { it.recycle() } }
        return null
    }
}
