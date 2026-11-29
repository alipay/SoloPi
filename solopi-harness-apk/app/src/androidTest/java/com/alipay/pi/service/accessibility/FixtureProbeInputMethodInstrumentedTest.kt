package com.alipay.pi.service.accessibility

import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.UiAutomation
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Handler
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Observes the debug IME only; this never injects text or sends a message. */
@RunWith(AndroidJUnit4::class)
class FixtureProbeInputMethodInstrumentedTest {
    @Test fun retainedFocusReportsEditorBoundsAfterTouch() = runBlocking {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val expectedIme = ComponentName(context.packageName, "com.alipay.pi.debug.FixtureProbeInputMethod")
        val selected = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.let(ComponentName::unflattenFromString)
        assertEquals("Select the isolated fixture probe IME before running this diagnostic", expectedIme, selected)

        val args = InstrumentationRegistry.getArguments()
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "SoloPi accessibility service must be connected" }
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires a paired internal ADB connection", adb.connectionState.value is AdbConnectionState.Connected)
            val mainPackage = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            var taskId = -1
            var launched = false
            var primaryFailure: Throwable? = null
            try {
                assertEquals("A previous fixture task must not exist", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://retained-focus-ime"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals("Fixture must open on the secondary display", 0, session.startActivity(intent))
                taskId = session.fixtureTaskId()
                assertTrue("Fixture task identity unavailable", taskId >= 0)
                val initialMarker = waitFor(service, session.displayId, "retained-focus-ime-active",
                    "retained-focus-ime-requested", "retained-focus-ime-unavailable", "retained-focus-request-failed")
                assertTrue("Fixture could not focus B", initialMarker != "retained-focus-request-failed")
                val before = waitForProbe()
                val currentService = AccessibilityCoreService.instance
                val currentTaskId = session.fixtureTaskId()
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stage", "BEFORE_ROOT")
                    putString("probe_before", classify(before))
                    putString("request_before", request(before))
                    putString("input_before", inputKind(before))
                    putString("ime_display_before", displayRelation(before, session.displayId))
                    putString("lifecycle_before", lifecycle(before))
                    putString("trust_before", trust(before))
                    putString("package_before", packageCategory(before))
                    putString("receiver_process_before", processRelation(before))
                    putString("accessibility", when {
                        currentService == null -> "DISCONNECTED"
                        currentService !== service -> "RECONNECTED"
                        else -> "SAME_SERVICE"
                    })
                    putString("fixture_task", when {
                        currentTaskId == taskId -> "SAME"
                        currentTaskId == -1 -> "ABSENT"
                        currentTaskId < 0 -> "UNAVAILABLE"
                        else -> "CHANGED"
                    })
                })
                val bounds = android.graphics.Rect()
                val root = currentService?.getActiveWindowRoot(session.displayId)
                if (root == null) {
                    instrumentation.sendStatus(0, Bundle().apply { putString("stage", "ROOT_UNAVAILABLE") })
                    error("Secondary fixture root is unavailable after the IME probe")
                }
                try {
                    assertEquals("Fixture window must remain the target", instrumentation.context.packageName, root.packageName?.toString())
                    root.getBoundsInScreen(bounds)
                } finally { root.recycle() }
                assertTrue("Fixture bounds must contain both fixed fields", bounds.height() > 980 && bounds.width() > 0)
                val points = intArrayOf(bounds.centerX(), bounds.top + 590, bounds.centerX(), bounds.top + 890)
                val latch = CountDownLatch(1)
                var delivered = false
                val touchAt = SystemClock.elapsedRealtimeNanos()
                GestureController().click(points[0], points[1], { success ->
                    delivered = success
                    latch.countDown()
                }, session.displayId)
                assertTrue("Touch callback timed out", latch.await(10, TimeUnit.SECONDS))
                assertTrue("Touch dispatch failed", delivered)
                assertEquals("Touching A must leave B focused", "retained-focus-target-touched",
                    waitFor(service, session.displayId, "retained-focus-target-touched", "retained-focus-not-retained"))
                assertEquals("Fixture task changed after touch", taskId, session.fixtureTaskId())
                val afterTouchAt = SystemClock.elapsedRealtimeNanos()
                val requested = readProbe(points)
                val after = if (requested.get("request_triggered").asBoolean) waitForNewCallback(requested) else requested
                val epoch = requested.get("request_epoch").asLong
                val requestSeq = requested.get("request_seq").asLong
                val callbackSeq = after.get("callback_seq").asLong
                val requestAt = requested.get("request_elapsed_nanos").asLong
                val callbackAt = after.get("callback_elapsed_nanos").asLong
                val temporalMatch = requested.get("request_triggered").asBoolean && epoch > 0 &&
                    epoch == before.get("editor_epoch").asLong && epoch == requested.get("editor_epoch").asLong &&
                    epoch == after.get("editor_epoch").asLong && trust(before) == "TRUSTED" &&
                    trust(requested) == "TRUSTED" && trust(after) == "TRUSTED" &&
                    before.get("probe_pid").asInt == requested.get("probe_pid").asInt &&
                    requested.get("probe_pid").asInt == after.get("probe_pid").asInt &&
                    callbackSeq > requestSeq && touchAt <= afterTouchAt && afterTouchAt <= requestAt && requestAt <= callbackAt
                val observed = Bundle().apply {
                    putString("fixture_ime_request", when (initialMarker) {
                        "retained-focus-ime-active" -> "ACTIVE"
                        "retained-focus-ime-requested" -> "REQUESTED"
                        else -> "UNAVAILABLE"
                    })
                    putString("probe_before", classify(before))
                    putString("probe_after", classify(after))
                    putString("request_before", request(before))
                    putString("request_after", request(after))
                    putString("input_before", inputKind(before))
                    putString("input_after", inputKind(after))
                    putString("ime_display_before", displayRelation(before, session.displayId))
                    putString("ime_display_after", displayRelation(after, session.displayId))
                    putString("lifecycle_before", lifecycle(before))
                    putString("lifecycle_after", lifecycle(after))
                    putString("trust_before", trust(before))
                    putString("trust_after", trust(after))
                    putString("package_before", packageCategory(before))
                    putString("package_after", packageCategory(after))
                    putString("receiver_process_before", processRelation(before))
                    putString("receiver_process_after", processRelation(after))
                    putString("editor_display", "unknown")
                    putString("freshness", if (temporalMatch) "DELIVERED_AFTER_REQUEST_SAME_EPOCH_DATA_FRESHNESS_UNVERIFIED" else "UNVERIFIED")
                    putLong("touch_elapsed_nanos", touchAt)
                    putLong("touch_confirmed_elapsed_nanos", afterTouchAt)
                    putLong("request_elapsed_nanos", requestAt)
                    putLong("callback_elapsed_nanos", callbackAt)
                    putLong("editor_epoch_before", before.get("editor_epoch").asLong)
                    putLong("editor_epoch_request", epoch)
                    putLong("editor_epoch_after", after.get("editor_epoch").asLong)
                    putLong("callback_seq_request", requestSeq)
                    putLong("callback_seq_after", callbackSeq)
                    putString("fixture_points", "A=(${points[0]},${points[1]});B=(${points[2]},${points[3]})")
                    putString("mapped_bounds", mappedBounds(after))
                    putBoolean("request_triggered", requested.get("request_triggered").asBoolean)
                }
                instrumentation.sendStatus(0, observed)
                for (snapshot in listOf(before, after)) {
                    assertEquals("Editor display must not be inferred from IME display", "unknown", snapshot.get("editor_display").asString)
                    assertEquals("A stale callback must not be treated as verified", "unverified", snapshot.get("freshness").asString)
                }
                if (temporalMatch && after.get("state").asString == "bounds_reported") {
                    assertTrue("A coverage result must be a boolean", after.get("covers_fixture_a")?.asJsonPrimitive?.isBoolean == true)
                    assertTrue("B coverage result must be a boolean", after.get("covers_fixture_b")?.asJsonPrimitive?.isBoolean == true)
                }
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                var closed = !launched
                var lastTaskId = -2
                var backAttempts = 0
                var cleanupFailure: Throwable? = null
                try {
                    for (attempt in 0 until 4) {
                        lastTaskId = session.fixtureTaskId()
                        if (lastTaskId == -1) { closed = true; break }
                        if (taskId < 0 || lastTaskId != taskId) break
                        backAttempts++
                        if (!session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)) break
                        val closeDeadline = SystemClock.uptimeMillis() + 2_000
                        do {
                            SystemClock.sleep(100)
                            lastTaskId = session.fixtureTaskId()
                        } while (lastTaskId == taskId && SystemClock.uptimeMillis() < closeDeadline)
                        if (lastTaskId == -1) { closed = true; break }
                        if (lastTaskId != taskId) break
                    }
                } catch (failure: Throwable) {
                    cleanupFailure = failure
                } finally {
                    try { session.release() } catch (failure: Throwable) {
                        if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure.addSuppressed(failure)
                    }
                }
                val mainAfter = runCatching { activePackage(service, Display.DEFAULT_DISPLAY) }.getOrNull()
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("fixture_cleanup", "closed=$closed;lastTask=$lastTaskId;backAttempts=$backAttempts;primaryUnchanged=${mainAfter == mainPackage}")
                })
                if (!closed) {
                    val failure = AssertionError("Fixture task cleanup could not be confirmed before display release")
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure.addSuppressed(failure)
                }
                if (mainAfter != mainPackage) {
                    val failure = AssertionError("Primary display foreground changed after fixture cleanup")
                    if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure.addSuppressed(failure)
                }
                if (cleanupFailure != null) {
                    if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure) else throw cleanupFailure
                }
            }
        } finally { adb.disconnect() }
    }

    private fun waitForProbe(): JsonObject {
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            val snapshot = readProbe()
            if (snapshot.get("state").asString == "bounds_reported") return snapshot
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return readProbe()
    }

    private fun waitForNewCallback(requested: JsonObject): JsonObject {
        val epoch = requested.get("request_epoch").asLong
        val seq = requested.get("request_seq").asLong
        val deadline = SystemClock.uptimeMillis() + 5_000
        do {
            val snapshot = readProbe()
            if (snapshot.get("editor_epoch").asLong != epoch || snapshot.get("callback_seq").asLong > seq) return snapshot
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        return readProbe()
    }

    private fun mappedBounds(snapshot: JsonObject): String {
        val names = listOf("bounds_left", "bounds_top", "bounds_right", "bounds_bottom")
        return if (names.all { snapshot.has(it) }) names.joinToString(",") { snapshot.get(it).asString } else "unavailable"
    }

    private fun readProbe(points: IntArray? = null): JsonObject {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val latch = CountDownLatch(1)
        var payload: String? = null
        var result = -1
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                result = resultCode
                payload = resultData
                latch.countDown()
            }
        }
        val intent = Intent("com.alipay.pi.DEBUG_FIXTURE_IME_STATUS")
            .setComponent(ComponentName(context.packageName, "com.alipay.pi.debug.FixtureProbeReceiver"))
            .putExtra("observer_pid", Process.myPid())
        if (points != null) intent.putExtra("command", "request")
            .putExtra("a_x", points[0]).putExtra("a_y", points[1])
            .putExtra("b_x", points[2]).putExtra("b_y", points[3])
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        automation.adoptShellPermissionIdentity("android.permission.DUMP")
        try {
            context.sendOrderedBroadcast(intent, null, receiver, Handler(Looper.getMainLooper()), -1, null, null)
            assertTrue("Probe receiver timed out", latch.await(5, TimeUnit.SECONDS))
            assertEquals("Probe receiver failed", 0, result)
            return JsonParser.parseString(requireNotNull(payload)).asJsonObject
        } finally { automation.dropShellPermissionIdentity() }
    }

    private fun classify(snapshot: JsonObject): String = when (snapshot.get("state").asString) {
        "bounds_reported" -> {
            if (!snapshot.has("covers_fixture_a") || !snapshot.has("covers_fixture_b")) "NO_POINTS"
            else {
                val a = snapshot.get("covers_fixture_a")?.asBoolean == true
                val b = snapshot.get("covers_fixture_b")?.asBoolean == true
                when { a && b -> "BOTH"; a -> "A"; b -> "B"; else -> "NEITHER" }
            }
        }
        "fixture_input" -> "NO_CALLBACK"
        "bounds_unavailable" -> "BOUNDS_UNAVAILABLE"
        else -> "INACTIVE"
    }

    private fun request(snapshot: JsonObject): String = when (snapshot.get("request").asString) {
        "accepted" -> "ACCEPTED"
        "unsupported_api" -> "UNSUPPORTED_API"
        "unavailable" -> "UNAVAILABLE"
        else -> "NOT_REQUESTED"
    }

    private fun inputKind(snapshot: JsonObject): String = when (snapshot.get("input_kind").asString) {
        "null" -> "NULL"
        "password" -> "PASSWORD"
        "other" -> "OTHER"
        else -> "UNKNOWN"
    }

    private fun lifecycle(snapshot: JsonObject): String = when (snapshot.get("lifecycle")?.asString) {
        "service_created" -> "SERVICE_CREATED"
        "input_started" -> "INPUT_STARTED"
        "input_finished" -> "INPUT_FINISHED"
        else -> "SERVICE_NOT_STARTED"
    }

    private fun trust(snapshot: JsonObject): String = when (snapshot.get("trust")?.asString) {
        "trusted" -> "TRUSTED"
        "package_mismatch" -> "PACKAGE_MISMATCH"
        "signature_mismatch" -> "SIGNATURE_MISMATCH"
        "instrumentation_mismatch" -> "INSTRUMENTATION_MISMATCH"
        "inspection_unavailable" -> "INSPECTION_UNAVAILABLE"
        else -> "NOT_CHECKED"
    }

    private fun processRelation(snapshot: JsonObject): String =
        if (snapshot.get("same_process_as_observer")?.asBoolean == true) "SAME" else "DIFFERENT"

    private fun packageCategory(snapshot: JsonObject): String = when (snapshot.get("package_category")?.asString) {
        "fixture" -> "FIXTURE"
        "target" -> "TARGET"
        "other" -> "OTHER"
        "null" -> "NULL"
        else -> "NOT_CHECKED"
    }

    private fun displayRelation(snapshot: JsonObject, fixtureDisplayId: Int): String {
        val id = snapshot.get("ime_display_id")?.asInt ?: return "UNKNOWN"
        return when (id) {
            fixtureDisplayId -> "SECONDARY"
            Display.DEFAULT_DISPLAY -> "PRIMARY"
            else -> "OTHER"
        }
    }

    private fun activePackage(service: AccessibilityCoreService, displayId: Int): String? {
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private fun waitFor(service: AccessibilityCoreService, displayId: Int, vararg expected: String): String {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(displayId)
            if (root != null) try {
                fun contains(node: AccessibilityNodeInfo, value: String): Boolean {
                    if (node.contentDescription?.toString() == value) return true
                    for (index in 0 until node.childCount) {
                        val child = node.getChild(index) ?: continue
                        if (try { contains(child, value) } finally { child.recycle() }) return true
                    }
                    return false
                }
                expected.firstOrNull { contains(root, it) }?.let { return it }
            } finally { root.recycle() }
            SystemClock.sleep(100)
        }
        error("Expected fixed fixture marker was not observed")
    }
}
