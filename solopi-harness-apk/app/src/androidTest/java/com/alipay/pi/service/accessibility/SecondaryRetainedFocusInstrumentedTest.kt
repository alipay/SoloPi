package com.alipay.pi.service.accessibility

import android.app.Activity
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.SecondaryDisplayFocusMode
import com.alipay.pi.service.display.SecondaryPasteResult
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val READY = "retained-focus-ready"
private const val STARTING = "retained-focus-starting"
private const val FOCUS_REQUEST_FAILED = "retained-focus-request-failed"
private const val IME_ACTIVE = "retained-focus-ime-active"
private const val IME_REQUESTED = "retained-focus-ime-requested"
private const val IME_UNAVAILABLE = "retained-focus-ime-unavailable"
private const val TOUCHED = "retained-focus-target-touched"
private const val FOCUSED_FIELD_TOUCHED = "retained-focus-focused-field-touched"
private const val OTHER_CHANGED = "retained-focus-other-changed"
private const val FOCUS_LOST = "retained-focus-not-retained"
private const val CLIP_UNREADABLE = "retained-focus-clipboard-unreadable"
private const val PASTE_RECEIVED = "retained-focus-paste-received"
private const val BASELINE = "fixture original"
private const val TEST_TEXT = "fixture replacement"

/** Touching the first hidden field deliberately leaves focus on the second field. */
internal fun setRetainedFocusFixtureContent(activity: Activity) {
    setRetainedFocusFixtureContent(activity, false)
}

internal fun setRetainedFocusImeFixtureContent(activity: Activity) {
    setRetainedFocusFixtureContent(activity, true)
}

private fun setRetainedFocusFixtureContent(activity: Activity, requestIme: Boolean) {
    activity.window.setSoftInputMode(if (requestIme) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    val layout = FrameLayout(activity)
    val marker = TextView(activity)
    marker.text = "Retained focus fixture"
    marker.contentDescription = STARTING
    val markerParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
    markerParams.topMargin = 200
    layout.addView(marker, markerParams)
    val second = EditText(activity)
    second.setText(BASELINE)
    second.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    if (requestIme) second.setOnTouchListener(object : View.OnTouchListener {
        override fun onTouch(view: View?, event: MotionEvent?): Boolean {
            if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN && second.hasFocus()) {
                marker.contentDescription = FOCUSED_FIELD_TOUCHED
            }
            return false
        }
    })
    second.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (s == null || !BASELINE.equals(s.toString())) marker.contentDescription = OTHER_CHANGED
        }
        override fun afterTextChanged(s: Editable?) {}
    })
    val first = EditText(activity)
    first.hint = "Target field"
    first.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    first.setOnTouchListener(object : View.OnTouchListener {
        override fun onTouch(view: View?, event: MotionEvent?): Boolean {
            if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
                marker.contentDescription = if (second.hasFocus()) TOUCHED else FOCUS_LOST
            }
            return true
        }
    })
    val firstParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
    firstParams.topMargin = 500
    layout.addView(first, firstParams)
    val secondParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
    secondParams.topMargin = 800
    layout.addView(second, secondParams)
    activity.setContentView(layout)
    val initializer = RetainedFocusInitializer(activity, second, marker, requestIme)
    layout.viewTreeObserver.addOnWindowFocusChangeListener(initializer)
    second.post(initializer)
}

private class RetainedFocusInitializer(
    private val activity: Activity,
    private val field: View,
    private val marker: TextView,
    private val requestIme: Boolean,
) : Runnable, ViewTreeObserver.OnWindowFocusChangeListener {
    private var initialized = false
    override fun onWindowFocusChanged(hasFocus: Boolean) { if (hasFocus) run() }
    override fun run() {
        if (initialized || !activity.window.decorView.hasWindowFocus()) return
        initialized = field.requestFocus() && field.hasFocus()
        marker.contentDescription = if (initialized) READY else FOCUS_REQUEST_FAILED
        if (initialized && requestIme) field.postDelayed(FixtureImeStarter(activity, field, marker), 250)
    }
}

private class FixtureImeStarter(
    private val activity: Activity,
    private val field: View,
    private val marker: TextView,
) : Runnable {
    override fun run() {
        if (!field.hasFocus() || !field.hasWindowFocus()) {
            marker.contentDescription = FOCUS_REQUEST_FAILED
            return
        }
        val imm = activity.getSystemService(InputMethodManager::class.java)
        if (imm == null) {
            marker.contentDescription = IME_UNAVAILABLE
            return
        }
        imm.restartInput(field)
        val accepted = imm.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        field.postDelayed(FixtureImeStatus(imm, field, marker, accepted), 1_000)
    }
}

private class FixtureImeStatus(
    private val imm: InputMethodManager,
    private val field: View,
    private val marker: TextView,
    private val accepted: Boolean,
) : Runnable {
    override fun run() {
        if (!READY.equals(marker.contentDescription)) return
        marker.contentDescription = when {
            !field.hasFocus() -> FOCUS_REQUEST_FAILED
            imm.isActive(field) -> IME_ACTIVE
            accepted -> IME_REQUESTED
            else -> IME_UNAVAILABLE
        }
    }
}

/** A custom target consumes touches while a separate custom input keeps key focus. */
internal fun setRetainedFocusCustomFixtureContent(activity: Activity) {
    val layout = FrameLayout(activity)
    val marker = TextView(activity)
    marker.text = "Retained custom focus fixture"
    marker.contentDescription = STARTING
    val markerParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
    markerParams.topMargin = 200
    layout.addView(marker, markerParams)
    val second = RetainedCustomInput(activity, marker)
    val first = RetainedCustomTarget(activity, second, marker)
    val firstParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
    firstParams.topMargin = 500
    layout.addView(first, firstParams)
    val secondParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180)
    secondParams.topMargin = 800
    layout.addView(second, secondParams)
    activity.setContentView(layout)
    val initializer = RetainedFocusInitializer(activity, second, marker, false)
    layout.viewTreeObserver.addOnWindowFocusChangeListener(initializer)
    second.post(initializer)
}

private class RetainedCustomTarget(context: Context, private val other: View, private val marker: TextView) : View(context) {
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setBackgroundColor(Color.LTGRAY)
    }
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            marker.contentDescription = if (other.hasFocus()) TOUCHED else FOCUS_LOST
        }
        return true
    }
}

private class RetainedCustomInput(context: Context, private val marker: TextView) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var text = BASELINE
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.WHITE)
        paint.color = Color.BLACK
        paint.textSize = 48f
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawText(text, 24f, 100f, paint)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_A) return true
        if (event != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_V) {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clip = try { clipboard.primaryClip } catch (_: SecurityException) { null }
            if (clip == null || clip.itemCount != 1 || clip.getItemAt(0).text == null) {
                marker.contentDescription = CLIP_UNREADABLE
            } else {
                text = clip.getItemAt(0).text.toString()
                if (!BASELINE.equals(text)) marker.contentDescription = OTHER_CHANGED
                else marker.contentDescription = PASTE_RECEIVED
                invalidate()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

@RunWith(AndroidJUnit4::class)
class SecondaryRetainedFocusInstrumentedTest {
    @Test fun coordinateInputMustNotReplaceAnotherHiddenField() = runBlocking { runRetainedFocusTest("retained-focus") }

    @Test fun coordinateInputMustNotReplaceAnotherHiddenCustomField() = runBlocking { runRetainedFocusTest("retained-focus-custom") }

    /** Diagnostic of the helper only; this does not exercise production input preconditions. */
    @Test fun directPasteReportsWhereRetainedFocusReceivesKeys() = runBlocking {
        runRetainedFocusTest("retained-focus-custom", directPaste = true)
    }

    /** Read-only contrast: B is already focused; A consumes touch without changing that focus. */
    @Test fun reportEpochForAlreadyFocusedFieldAndMissedOtherField() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        require(context.packageName == "com.alipay.pi.isolated")
        require(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val fixturePackage = instrumentation.context.packageName
        require(fixturePackage == "${context.packageName}.test")
        require(context.packageManager.checkSignatures(context.packageName, fixturePackage) == PackageManager.SIGNATURE_MATCH)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val args = InstrumentationRegistry.getArguments()
        val timeout = args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000
        val deadline = SystemClock.uptimeMillis() + timeout
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "Accessibility service must be connected" }
        val oldFlag = service.serviceInfo.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR != 0
        val oldIme = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val primary = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
        val adb = AdbManager(context)
        try {
            instrumentation.runOnMainSync {
                val info = requireNotNull(service.serviceInfo)
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                service.serviceInfo = info
            }
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires paired internal ADB", adb.connectionState.value is AdbConnectionState.Connected)
            val session = SecondaryDisplayManager(context, adb).start(SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS).getOrThrow()
            var taskId = -1
            var launched = false
            var failure: Throwable? = null
            try {
                assertEquals("Existing fixture must not be disturbed", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://retained-focus-ime"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals("Fixture launch failed", 0, session.startActivity(intent))
                val taskDeadline = SystemClock.uptimeMillis() + 10_000
                do {
                    taskId = session.fixtureTaskId()
                    if (taskId < 0) SystemClock.sleep(100)
                } while (taskId < 0 && SystemClock.uptimeMillis() < taskDeadline)
                assertTrue("Fixture task identity unavailable", taskId >= 0)
                assertEquals("Fixture IME must be active", IME_ACTIVE,
                    waitFor(service, session.displayId, IME_ACTIVE, IME_REQUESTED, IME_UNAVAILABLE, FOCUS_REQUEST_FAILED))
                val connectionDeadline = SystemClock.uptimeMillis() + 5_000
                while (service.inputMethod?.currentInputEditorInfo?.packageName != fixturePackage &&
                    SystemClock.uptimeMillis() < connectionDeadline) SystemClock.sleep(100)
                val input = requireNotNull(service.inputMethod)
                assertEquals(fixturePackage, input.currentInputEditorInfo?.packageName)
                assertTrue("Fixed fixture input connection unavailable", input.currentInputConnection != null)
                val root = requireNotNull(service.getActiveWindowRoot(session.displayId))
                val bounds = try {
                    assertEquals(fixturePackage, root.packageName?.toString())
                    android.graphics.Rect().also(root::getBoundsInScreen)
                } finally { root.recycle() }
                assertTrue("Fixture bounds unavailable", bounds.width() > 0 && bounds.height() > 1_000)
                SystemClock.sleep(500)
                val beforeFocusedTouch = service.inputSessionEpoch.get()
                val beforeEditor = input.currentInputEditorInfo
                dispatchFixtureTouch(session.displayId, bounds.centerX(), bounds.top + 890)
                assertEquals("Touch did not reach already-focused B", FOCUSED_FIELD_TOUCHED,
                    waitFor(service, session.displayId, FOCUSED_FIELD_TOUCHED, OTHER_CHANGED))
                SystemClock.sleep(500)
                val afterFocusedTouch = service.inputSessionEpoch.get()
                val focusedEditor = input.currentInputEditorInfo
                val beforeMiss = afterFocusedTouch
                dispatchFixtureTouch(session.displayId, bounds.centerX(), bounds.top + 590)
                assertEquals("Touching A must leave B focused", TOUCHED,
                    waitFor(service, session.displayId, TOUCHED, FOCUS_LOST, OTHER_CHANGED))
                SystemClock.sleep(500)
                val afterMiss = service.inputSessionEpoch.get()
                val missEditor = input.currentInputEditorInfo
                val text = requireNotNull(input.currentInputConnection).getSurroundingText(100, 100, 0)?.text?.toString()
                assertEquals("Read-only diagnostic must preserve B", BASELINE, text)
                assertEquals("Fixture task changed", taskId, session.fixtureTaskId())
                assertTrue("Input epoch must be monotonic", afterFocusedTouch >= beforeFocusedTouch && afterMiss >= beforeMiss)
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("focused_touch_epoch", if (afterFocusedTouch == beforeFocusedTouch) "UNCHANGED" else "CHANGED")
                    putString("missed_touch_epoch", if (afterMiss == beforeMiss) "UNCHANGED" else "CHANGED")
                    putBoolean("focused_touch_same_editor", beforeEditor === focusedEditor)
                    putBoolean("missed_touch_same_editor", focusedEditor === missEditor)
                })
            } catch (t: Throwable) {
                failure = t
                throw t
            } finally {
                var closed = !launched
                try {
                    repeat(4) {
                        val current = session.fixtureTaskId()
                        if (current == -1) closed = true
                        else if (!closed && taskId >= 0 && current == taskId) {
                            session.fixtureKey(taskId, KeyEvent.KEYCODE_BACK)
                            SystemClock.sleep(500)
                        }
                    }
                    closed = closed || session.fixtureTaskId() == -1
                } finally { session.release() }
                val cleanup = runCatching {
                    assertTrue("Fixture cleanup not confirmed", closed)
                    assertEquals("Primary foreground not restored", primary, activePackage(service, Display.DEFAULT_DISPLAY))
                    assertEquals("Default input method changed", oldIme,
                        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD))
                }.exceptionOrNull()
                if (cleanup != null) { if (failure != null) failure.addSuppressed(cleanup) else throw cleanup }
            }
        } finally {
            adb.disconnect()
            instrumentation.runOnMainSync {
                service.serviceInfo?.let { info ->
                    info.flags = if (oldFlag) info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                        else info.flags and AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR.inv()
                    service.serviceInfo = info
                }
            }
            assertTrue(automation != null)
        }
    }

    private fun dispatchFixtureTouch(displayId: Int, x: Int, y: Int) {
        val latch = CountDownLatch(1)
        var delivered = false
        GestureController().click(x, y, { accepted -> delivered = accepted; latch.countDown() }, displayId)
        assertTrue("Fixture touch timed out", latch.await(10, TimeUnit.SECONDS))
        assertTrue("Fixture touch failed", delivered)
    }

    private suspend fun runRetainedFocusTest(fixture: String, directPaste: Boolean = false) {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val deadline = SystemClock.uptimeMillis() +
            (args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000)
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "SoloPi accessibility service must be connected" }
        val context = instrumentation.targetContext.applicationContext
        val adb = AdbManager(context)
        try {
            adb.connect(args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST,
                args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT)
            assertTrue("Test requires a paired internal ADB connection", adb.connectionState.value is AdbConnectionState.Connected)
            val mainPackage = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY))
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            val control = DisplayControlContext { Result.success(session) }
            var taskId = -1
            var launched = false
            var primaryFailure: Throwable? = null
            try {
                assertEquals("A previous fixture task must not exist", -1, session.fixtureTaskId())
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solopi-test://$fixture"))
                    .setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                launched = true
                assertEquals(0, session.startActivity(intent))
                taskId = session.fixtureTaskId()
                assertTrue("Fixture task identity unavailable", taskId >= 0)
                val initial = waitFor(service, session.displayId, READY, FOCUS_REQUEST_FAILED)
                assertEquals("Fixture window was visible but could not focus the second field", READY, initial)
                val bounds = android.graphics.Rect()
                val root = requireNotNull(service.getActiveWindowRoot(session.displayId))
                try {
                    assertEquals("Fixture window must remain the target", instrumentation.context.packageName, root.packageName?.toString())
                    root.getBoundsInScreen(bounds)
                } finally { root.recycle() }
                if (directPaste) {
                    val latch = CountDownLatch(1)
                    var clicked = false
                    GestureController().click(bounds.centerX(), bounds.top + 590, { delivered ->
                        clicked = delivered
                        latch.countDown()
                    }, session.displayId)
                    assertTrue("Touch callback timed out", latch.await(10, TimeUnit.SECONDS))
                    assertTrue("Touch dispatch failed", clicked)
                    assertEquals("Target touch must leave the other field focused", TOUCHED,
                        waitFor(service, session.displayId, TOUCHED, FOCUS_LOST))
                    assertEquals("Fixture task changed before paste", taskId, session.fixtureTaskId())
                    val paste = session.pasteUnseen(instrumentation.context.packageName, TEST_TEXT)
                    val marker = if (paste.result == SecondaryPasteResult.SUBMITTED) {
                        waitFor(service, session.displayId, OTHER_CHANGED, CLIP_UNREADABLE, PASTE_RECEIVED)
                    } else null
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("fixture_stage", "DIRECT_${paste.result.name}")
                        putString("fixture_marker", when (marker) {
                            OTHER_CHANGED -> "OTHER_CHANGED"
                            CLIP_UNREADABLE -> "CLIP_UNREADABLE"
                            PASTE_RECEIVED -> "PASTE_RECEIVED"
                            else -> "NOT_OBSERVED"
                        })
                    })
                    assertEquals("Helper could not submit the diagnostic paste", SecondaryPasteResult.SUBMITTED, paste.result)
                    assertEquals("Diagnostic requires observing the fixed test value in the retained-focus field", OTHER_CHANGED, marker)
                    return
                }
                val call = ToolCall("retained-focus", "phone_input_text_at", JsonObject().apply {
                    addProperty("package_name", instrumentation.context.packageName)
                    addProperty("text", TEST_TEXT)
                    addProperty("x", bounds.centerX())
                    addProperty("y", bounds.top + 590)
                })
                val result = withContext(control) { PhoneAutomationSkill(context).execute(call) }
                val stage = classifyInputStage(result.content)
                waitFor(service, session.displayId, TOUCHED, OTHER_CHANGED, FOCUS_LOST, CLIP_UNREADABLE, PASTE_RECEIVED)
                SystemClock.sleep(1_000)
                val marker = listOf(OTHER_CHANGED, FOCUS_LOST, CLIP_UNREADABLE, PASTE_RECEIVED, TOUCHED)
                    .firstOrNull { hasMarker(service, session.displayId, it) }
                val markerCode = when (marker) {
                    TOUCHED -> "TARGET_TOUCHED"
                    OTHER_CHANGED -> "OTHER_CHANGED"
                    FOCUS_LOST -> "FOCUS_LOST"
                    CLIP_UNREADABLE -> "CLIP_UNREADABLE"
                    PASTE_RECEIVED -> "PASTE_RECEIVED"
                    else -> "UNKNOWN"
                }
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("fixture_stage", stage)
                    putString("fixture_marker", markerCode)
                    putString("fixture_target_check", classifyTargetCheck(result.content))
                })
                assertEquals("Click must reach target without replacing the other field; stage=$stage marker=$markerCode", TOUCHED, marker)
                assertFalse("Coordinate input replaced the previously focused field", hasMarker(service, session.displayId, OTHER_CHANGED))
                assertFalse("Fixture could not inspect the fixed clipboard test value", hasMarker(service, session.displayId, CLIP_UNREADABLE))
                assertFalse("The other field received a paste", hasMarker(service, session.displayId, PASTE_RECEIVED))
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                var closed = !launched
                try {
                    val currentId = session.fixtureTaskId()
                    if (currentId == -1) {
                        closed = true
                    } else if (taskId >= 0 && currentId == taskId) {
                        session.fixtureKey(taskId, android.view.KeyEvent.KEYCODE_BACK)
                        val closeDeadline = SystemClock.uptimeMillis() + 5_000
                        while (session.fixtureTaskId() == taskId && SystemClock.uptimeMillis() < closeDeadline) SystemClock.sleep(100)
                        closed = session.fixtureTaskId() == -1
                    }
                } finally {
                    try { control.close() } finally { session.release() }
                }
                if (primaryFailure == null) {
                    assertTrue("Fixture task cleanup could not be confirmed", closed)
                    assertEquals("Primary display foreground changed", mainPackage, activePackage(service, Display.DEFAULT_DISPLAY))
                }
            }
        } finally { adb.disconnect() }
    }

    private fun activePackage(service: AccessibilityCoreService, displayId: Int): String? {
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private fun classifyInputStage(content: String): String {
        val json = runCatching { JsonParser.parseString(content).asJsonObject }.getOrNull() ?: return "NON_JSON_RESULT"
        val method = runCatching { json.get("method")?.asString }.getOrNull()
        val message = runCatching { json.get("message")?.asString }.getOrNull()
        return when {
            method == "adb_display_ocr" -> "PASTE_SUBMITTED"
            method == "adb_display" -> "PASTE_ATTEMPT_UNCERTAIN"
            message == "Window changed after input; inspect before retrying" -> "PASTE_SUBMITTED_WINDOW_CHANGED"
            message == "Cannot inspect the screen before input; no text was entered" -> "BASELINE_OCR_REJECTED"
            message == "Target window changed; no text was entered" -> "POST_OCR_TARGET_REJECTED"
            message == "Target changed or click failed; no text was entered" -> "POST_CLICK_TARGET_REJECTED"
            message == "Target window or point cannot be safely verified" -> "INITIAL_TARGET_REJECTED"
            message == "Text input could not be verified; inspect before retrying" -> "FOCUS_OR_SET_UNCERTAIN"
            message == "Text set and verified on the secondary display" -> "ACCESSIBILITY_SET_VERIFIED"
            method == "unavailable" -> "OTHER_UNAVAILABLE"
            else -> "OTHER_RESULT"
        }
    }

    private fun classifyTargetCheck(content: String): String {
        val value = runCatching { JsonParser.parseString(content).asJsonObject.get("target_check")?.asString }.getOrNull()
        return value?.takeIf { it in TARGET_CHECKS } ?: "NOT_REPORTED"
    }

    private val TARGET_CHECKS = setOf(
        "MATCH", "SERVICE_UNAVAILABLE", "WINDOWS_UNAVAILABLE", "APPLICATION_WINDOW_AMBIGUOUS",
        "ROOT_UNAVAILABLE", "PACKAGE_MISMATCH", "WINDOW_ID_MISMATCH", "POINT_OUTSIDE",
        "OCR_WINDOW_UNAVAILABLE", "POINT_PROTECTED", "WINDOW_ID_CHANGED", "BOUNDS_CHANGED",
    )

    private fun hasMarker(service: AccessibilityCoreService, displayId: Int, value: String): Boolean {
        val root = service.getActiveWindowRoot(displayId) ?: return false
        fun contains(node: AccessibilityNodeInfo): Boolean {
            if (node.contentDescription?.toString() == value) return true
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                if (try { contains(child) } finally { child.recycle() }) return true
            }
            return false
        }
        return try { contains(root) } finally { root.recycle() }
    }

    private fun waitFor(service: AccessibilityCoreService, displayId: Int, vararg values: String): String {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var sawRoot = false
        var sawStarting = false
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(displayId)
            if (root != null) {
                sawRoot = true
                root.recycle()
            }
            if (hasMarker(service, displayId, STARTING)) sawStarting = true
            values.firstOrNull { hasMarker(service, displayId, it) }?.let { return it }
            SystemClock.sleep(100)
        }
        error("Expected fixture marker was not observed (root=$sawRoot, starting=$sawStarting, serviceConnected=${AccessibilityCoreService.instance != null})")
    }
}
