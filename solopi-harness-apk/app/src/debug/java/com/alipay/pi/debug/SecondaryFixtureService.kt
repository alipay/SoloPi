package com.alipay.pi.debug

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Rect
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.GestureController
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.SecondaryDisplaySession
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonObject
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.*
import javax.inject.Inject

@AndroidEntryPoint
class SecondaryFixtureService : Service() {
    @Inject lateinit var manager: SecondaryDisplayManager
    @Inject lateinit var adb: AdbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("secondary_fixture", "Secondary fixture", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(this, "secondary_fixture")
            .setSmallIcon(android.R.drawable.ic_menu_info_details).setContentTitle("Secondary fixture diagnostic").build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(3901, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(3901, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("request_id") ?: return START_NOT_STICKY
        val job = scope.launch(start = CoroutineStart.LAZY) { runFixture(id) }
        if (FixtureCoordinator.attach(id, job)) {
            job.invokeOnCompletion { cause ->
                FixtureCoordinator.jobFinished(id, cause)
                stopSelf(startId)
            }
            job.start()
        } else {
            job.cancel()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private suspend fun runFixture(id: String) {
        var stage = "accessibility"
        var error: String? = null
        var cancelled = false
        var session: SecondaryDisplaySession? = null
        var taskId = -1
        var launched = false
        var mainBefore: String? = null
        try {
            val service = checkNotNull(AccessibilityCoreService.instance) { "accessibility_unavailable" }
            mainBefore = activePackage(service, Display.DEFAULT_DISPLAY)
            check(mainBefore != null) { "primary_unobservable" }
            stage = "adb"; FixtureCoordinator.stage(id, stage)
            if (!adb.isConnected) adb.connect()
            check(adb.isConnected) { "adb_unavailable" }
            stage = "display"; FixtureCoordinator.stage(id, stage)
            val activeSession = manager.start().getOrThrow()
            session = activeSession
            check(activeSession.fixtureTaskId() == -1) { "fixture_identity_or_prior_task_uncertain" }
            val component = ComponentName("$packageName.test", "com.alipay.pi.service.accessibility.SecondaryUnseenInputFixtureActivity")
            stage = "launch"; FixtureCoordinator.stage(id, stage)
            launched = true
            check(activeSession.startActivity(Intent(Intent.ACTION_MAIN).setComponent(component)) == 0) { "fixture_launch_failed" }
            taskId = activeSession.fixtureTaskId()
            check(taskId >= 0) { "fixture_task_uncertain" }
            stage = "ready"; FixtureCoordinator.stage(id, stage)
            check(waitMarker(service, activeSession.displayId, "unseen-input-ready")) { "fixture_not_ready" }
            val bounds = Rect()
            val root = checkNotNull(service.getActiveWindowRoot(activeSession.displayId)) { "fixture_root_unavailable" }
            try { root.getBoundsInScreen(bounds) } finally { root.recycle() }
            check(bounds.width() > 0 && bounds.height() > 700) { "fixture_bounds_invalid" }
            stage = "touch"; FixtureCoordinator.stage(id, stage)
            val touch = withTimeoutOrNull(5_000) {
                suspendCancellableCoroutine<Boolean> { continuation ->
                    GestureController().click(bounds.centerX(), 590, { success ->
                        if (continuation.isActive) continuation.resume(success) {}
                    }, activeSession.displayId)
                }
            } == true
            check(touch) { "touch_failed" }
            val clipboardReadable = waitMarker(service, activeSession.displayId, "unseen-input-touched-clip-readable")
            check(clipboardReadable || waitMarker(service, activeSession.displayId, "unseen-input-touched")) { "touch_not_delivered" }
            stage = "input_and_ocr"; FixtureCoordinator.stage(id, stage)
            val control = DisplayControlContext { Result.success(activeSession) }
            val result = withContext(control) {
                PhoneAutomationSkill(applicationContext).execute(ToolCall("fixture-input", "phone_input_text_at", JsonObject().apply {
                    addProperty("package_name", component.packageName); addProperty("text", "中文测试")
                    addProperty("x", bounds.centerX()); addProperty("y", 590)
                }))
            }
            check(waitMarker(service, activeSession.displayId, "unseen-input-pasted-match")) { "input_not_delivered" }
            val resultJson = runCatching { com.google.gson.JsonParser.parseString(result.content).asJsonObject }.getOrNull()
            check(resultJson?.get("observation")?.asString == "observed_on_screen" || resultJson?.get("field_verified")?.asBoolean == true) { "ocr_not_verified" }
            stage = "clipboard"; FixtureCoordinator.stage(id, stage)
            check(activeSession.fixtureKey(taskId, KeyEvent.KEYCODE_ENTER)) { "clipboard_check_key_failed" }
            val expectedClipboard = if (clipboardReadable) "unseen-input-clipboard-restored" else "unseen-input-clipboard-unavailable"
            check(waitMarker(service, activeSession.displayId, expectedClipboard)) { "clipboard_changed_or_unobservable" }
        } catch (_: CancellationException) { cancelled = true }
        catch (e: Exception) { error = e.message ?: "diagnostic_failed" }
        finally {
            withContext(NonCancellable) {
                val active = session
                var cleanupConfirmed = !launched
                if (active != null && launched) {
                    val current = active.fixtureTaskId()
                    if (FixtureProtocol.mayCloseTask(taskId, current)) active.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                    val deadline = SystemClock.uptimeMillis() + 5000
                    while (taskId >= 0 && SystemClock.uptimeMillis() < deadline) {
                        if (active.fixtureTaskId() == -1) { cleanupConfirmed = true; break }
                        delay(100)
                    }
                }
                val released = runCatching { active?.release() }.isSuccess
                val service = AccessibilityCoreService.instance
                val mainAfter = service?.let { activePackage(it, Display.DEFAULT_DISPLAY) }
                if (!cleanupConfirmed || !released) { stage = "cleanup"; error = "cleanup_uncertain" }
                else if (mainBefore != null && mainAfter != mainBefore) { stage = "primary"; error = "primary_changed_or_unobservable" }
                FixtureCoordinator.finish(id, if (error != null) "failed" else if (cancelled) "cancelled" else "completed", stage, error)
            }
        }
    }

    private fun activePackage(service: AccessibilityCoreService, display: Int): String? =
        service.getActiveWindowRoot(display)?.let { try { it.packageName?.toString() } finally { it.recycle() } }

    private suspend fun waitMarker(service: AccessibilityCoreService, display: Int, marker: String): Boolean {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(display)
            val found = root?.let { try { hasMarker(it, marker) } finally { it.recycle() } } == true
            if (found) return true
            delay(100)
        }
        return false
    }
    private fun hasMarker(node: AccessibilityNodeInfo, marker: String): Boolean {
        if (node.contentDescription?.toString() == marker) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try { if (hasMarker(child, marker)) return true } finally { child.recycle() }
        }
        return false
    }
}
