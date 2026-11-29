package com.alipay.pi.service.accessibility

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.service.adb.AdbConnectionState
import com.alipay.pi.service.adb.AdbManager
import com.alipay.pi.service.display.SecondaryDisplayManager
import com.alipay.pi.service.display.DisplayControlContext
import com.alipay.pi.skill.ToolCall
import com.alipay.pi.skill.builtin.PhoneAutomationSkill
import com.alipay.pi.skill.builtin.UnseenTextObservation
import com.alipay.pi.skill.builtin.compareUnseenText
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val MARKER_READY = "unseen-input-ready"
private const val MARKER_TOUCHED = "unseen-input-touched"
private const val MARKER_TOUCHED_CLIP = "unseen-input-touched-clip-readable"
private const val MARKER_PASTED = "unseen-input-pasted-match"
private const val MARKER_PASTE_MISMATCH = "unseen-input-pasted-mismatch"
private const val MARKER_CLIP_RESTORED = "unseen-input-clipboard-restored"
private const val MARKER_CLIP_CHANGED = "unseen-input-clipboard-changed"
private const val MARKER_CLIP_UNAVAILABLE = "unseen-input-clipboard-unavailable"
private const val EXPECTED_TEXT = "中文测试"

/** The input is rendered and accepts keys, but intentionally exposes no editable accessibility node. */
class SecondaryUnseenInputFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (Intent.ACTION_VIEW.equals(intent.action) && "solopi-test://static-frame".equals(intent.dataString)) {
            setContentView(StaticFrameView(this))
            return
        }
        if (Intent.ACTION_VIEW.equals(intent.action) && "solopi-test://retained-focus".equals(intent.dataString)) {
            setRetainedFocusFixtureContent(this)
            return
        }
        if (Intent.ACTION_VIEW.equals(intent.action) && "solopi-test://retained-focus-ime".equals(intent.dataString)) {
            setRetainedFocusImeFixtureContent(this)
            return
        }
        if (Intent.ACTION_VIEW.equals(intent.action) && "solopi-test://ime-target".equals(intent.dataString)) {
            setImeTargetFixtureContent(this)
            return
        }
        if (Intent.ACTION_VIEW.equals(intent.action) && "solopi-test://retained-focus-custom".equals(intent.dataString)) {
            setRetainedFocusCustomFixtureContent(this)
            return
        }
        if (Intent.ACTION_VIEW.equals(intent.action) && "solopi-test://crop-target".equals(intent.dataString)) {
            setCropTargetFixtureContent(this)
            return
        }
        val fixtureData = intent.data
        if (Intent.ACTION_VIEW.equals(intent.action) && fixtureData != null &&
            "solopi-test".equals(fixtureData.scheme) && "send-fixture".equals(fixtureData.host)) {
            val mode = fixtureData.lastPathSegment
            if (mode != null) setSendTransactionFixtureContent(this, mode) else finish()
            return
        }
        if (Intent.ACTION_VIEW.equals(intent.action) && fixtureData != null &&
            "solopi-test".equals(fixtureData.scheme) && "visual-ocr-fixture".equals(fixtureData.host)) {
            val mode = fixtureData.lastPathSegment
            if (mode != null) setVisualOcrFixtureContent(this, mode) else finish()
            return
        }
        val layout = FrameLayout(this)
        val marker = TextView(this)
        marker.text = "Input fixture"
        marker.contentDescription = MARKER_READY
        val markerParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
        markerParams.topMargin = 200
        layout.addView(marker, markerParams)

        val input = UnseenInputView(this, marker)
        val inputParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200)
        inputParams.topMargin = 500
        layout.addView(input, inputParams)
        setContentView(layout)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishAndRemoveTask()
    }
}

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
private class UnseenInputView(context: Context?, private val marker: TextView?) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var drawnText = ""
    private var originalClipboardText: String? = null
    private var reportDrawn = false
    private var pendingFrames = 0

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        paint.color = Color.BLACK
        paint.textSize = 64f
        setBackgroundColor(Color.WHITE)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawText(drawnText, 24f, 120f, paint)
        if (drawnText.equals(EXPECTED_TEXT)) {
            paint.color = Color.rgb(20, 200, 20)
            canvas.drawRect(0f, 0f, 24f, 24f, paint)
            paint.color = Color.BLACK
        }
        if (reportDrawn) {
            reportDrawn = false
            marker?.contentDescription = MARKER_PASTED
        }
        if (pendingFrames > 0) {
            pendingFrames--
            postInvalidateDelayed(400)
        }
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (event?.actionMasked == MotionEvent.ACTION_DOWN) {
            requestFocus()
            originalClipboardText = readSinglePlainText()
            marker?.contentDescription = if (originalClipboardText == null) MARKER_TOUCHED else MARKER_TOUCHED_CLIP
            pendingFrames = 3
            invalidate()
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ENTER) {
            val original = originalClipboardText
            marker?.contentDescription = when {
                original == null -> MARKER_CLIP_UNAVAILABLE
                original.equals(readSinglePlainText()) -> MARKER_CLIP_RESTORED
                else -> MARKER_CLIP_CHANGED
            }
            invalidate()
            return true
        }
        if (event?.isCtrlPressed == true && keyCode == KeyEvent.KEYCODE_A) return true
        if (event?.isCtrlPressed == true && keyCode == KeyEvent.KEYCODE_V) {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            val clip = clipboard.primaryClip
            drawnText = if (clip != null && clip.itemCount == 1) clip.getItemAt(0).coerceToText(context).toString() else ""
            if (drawnText.equals(EXPECTED_TEXT)) reportDrawn = true
            else marker?.contentDescription = MARKER_PASTE_MISMATCH
            pendingFrames = 3
            invalidate()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun readSinglePlainText(): String? = try {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip
        if (clip == null || clip.itemCount != 1 || clip.getItemAt(0).uri != null || clip.getItemAt(0).intent != null) null
        else clip.getItemAt(0).text?.toString()
    } catch (_: SecurityException) { null }
}

@RunWith(AndroidJUnit4::class)
class SecondaryUnseenInputInstrumentedTest {
    @Test fun secondaryPasteReachesAnInputHiddenFromAccessibility() = runBlocking {
        check(Looper.myLooper() != Looper.getMainLooper())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val waitMillis = args.getString("secondaryAccessibilityWaitMs")?.toLongOrNull()?.coerceIn(1_000, 600_000) ?: 20_000
        val deadline = SystemClock.uptimeMillis() + waitMillis
        while (AccessibilityCoreService.instance == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(100)
        val service = requireNotNull(AccessibilityCoreService.instance) { "SoloPi accessibility service must be connected" }
        val context = instrumentation.targetContext.applicationContext
        val adb = AdbManager(context)
        val host = args.getString("secondaryAdbHost") ?: AdbManager.DEFAULT_HOST
        val port = args.getString("secondaryAdbPort")?.toInt() ?: AdbManager.DEFAULT_PORT
        try {
            adb.connect(host, port)
            assertTrue("Test requires a paired internal ADB connection", adb.connectionState.value is AdbConnectionState.Connected)
            val mainPackage = requireNotNull(activePackage(service, Display.DEFAULT_DISPLAY)) {
                "Primary display foreground must be observable"
            }
            val session = SecondaryDisplayManager(context, adb).start().getOrThrow()
            val control = DisplayControlContext { Result.success(session) }
            try {
                assertEquals("Context must own the test display", session.displayId, control.displayId())
                val intent = Intent(Intent.ACTION_MAIN).setClass(instrumentation.context, SecondaryUnseenInputFixtureActivity::class.java)
                assertEquals("Fixture must start on the secondary display", 0, session.startActivity(intent))
                waitForMarker(service, session.displayId, MARKER_READY)
                val bounds = android.graphics.Rect()
                val root = requireNotNull(service.getActiveWindowRoot(session.displayId))
                try {
                    root.getBoundsInScreen(bounds)
                    assertFalse("Fixture must expose no editable accessibility node", hasEditable(root))
                } finally { root.recycle() }
                val completed = CountDownLatch(1)
                var succeeded = false
                GestureController().click(bounds.centerX(), 590, { result ->
                    succeeded = result
                    completed.countDown()
                }, session.displayId)
                assertTrue("Gesture callback timed out", completed.await(10, TimeUnit.SECONDS))
                assertTrue("Gesture failed", succeeded)
                val touchMarker = waitForOneOfMarkers(service, session.displayId, setOf(MARKER_TOUCHED, MARKER_TOUCHED_CLIP))
                val settleMillis = args.getString("secondaryFixtureSettleMs")?.toLongOrNull()?.coerceIn(0, 5_000) ?: 0
                if (settleMillis > 0) SystemClock.sleep(settleMillis)
                assertEquals(SecondaryTextInputResult.NO_EDITABLE_FOCUS, setSecondaryFocusedText(session.displayId, EXPECTED_TEXT))
                fun windowGeometry(): String {
                    val window = service.getActiveWindowRoot(session.displayId) ?: return "unavailable"
                    return try {
                        val rect = android.graphics.Rect()
                        window.getBoundsInScreen(rect)
                        "id=${window.windowId}, bounds=$rect"
                    } finally { window.recycle() }
                }
                val beforeInputWindow = windowGeometry()
                val call = ToolCall("fixture-input", "phone_input_text_at", JsonObject().apply {
                    addProperty("package_name", instrumentation.context.packageName)
                    addProperty("text", EXPECTED_TEXT)
                    addProperty("x", bounds.centerX())
                    addProperty("y", 590)
                })
                val result = withContext(control) { PhoneAutomationSkill(context).execute(call) }
                val afterInputWindow = windowGeometry()
                val resultJson = runCatching { JsonParser.parseString(result.content).asJsonObject }.getOrNull()
                val observation = resultJson?.get("observation")?.asString ?: "not_reported"
                val fieldVerified = resultJson?.get("field_verified")?.asBoolean
                val reportedSuccess = resultJson?.get("success")?.asBoolean
                val allowedMessages = setOf(
                    "Target window or point cannot be safely verified",
                    "Target changed or click failed; no text was entered",
                    "Text input could not be verified; inspect before retrying",
                    "Cannot inspect the screen before input; no text was entered",
                    "Target window changed; no text was entered",
                    "Paste unavailable; inspect before retrying",
                    "Paste or clipboard restoration is uncertain; inspect before retrying",
                    "Window changed after input; inspect before retrying",
                    "Window changed during verification; inspect before retrying",
                    "Text set and verified on the secondary display",
                )
                val message = resultJson?.get("message")?.asString?.takeIf { it in allowedMessages } ?: "other"
                val allowedTargetChecks = setOf(
                    "MATCH", "SERVICE_UNAVAILABLE", "WINDOWS_UNAVAILABLE", "APPLICATION_WINDOW_AMBIGUOUS",
                    "ROOT_UNAVAILABLE", "PACKAGE_MISMATCH", "WINDOW_ID_MISMATCH", "POINT_OUTSIDE",
                    "OCR_WINDOW_UNAVAILABLE", "POINT_PROTECTED", "WINDOW_ID_CHANGED", "BOUNDS_CHANGED",
                )
                val targetCheck = resultJson?.get("target_check")?.asString
                    ?.takeIf { it in allowedTargetChecks } ?: "not_reported"
                val inputStage = resultJson?.get("input_stage")?.asString
                    ?.takeIf { it.matches(Regex("[A-Z_]{1,60}")) } ?: "not_reported"
                val inputReason = resultJson?.get("input_reason")?.asString
                    ?.takeIf { it.matches(Regex("[A-Z_]{1,60}")) } ?: "not_reported"
                val pasted = runCatching { waitForMarker(service, session.displayId, MARKER_PASTED); true }.getOrDefault(false)
                assertTrue("Production coordinate input did not deliver the fixed test text (success=$reportedSuccess, observation=$observation, fieldVerified=$fieldVerified, toolError=${result.isError}, message=$message, targetCheck=$targetCheck, inputStage=$inputStage, inputReason=$inputReason, before=$beforeInputWindow, after=$afterInputWindow)", pasted)
                session.invalidateFrame()
                assertTrue("Clipboard verification key failed", session.pressKey(KeyEvent.KEYCODE_ENTER))
                val clipboardMarker = waitForOneOfMarkers(service, session.displayId,
                    setOf(MARKER_CLIP_RESTORED, MARKER_CLIP_CHANGED, MARKER_CLIP_UNAVAILABLE))
                if (touchMarker == MARKER_TOUCHED_CLIP) {
                    assertEquals("Original clipboard text was not restored", MARKER_CLIP_RESTORED, clipboardMarker)
                } else {
                    assertEquals("Unreadable original clipboard must not be reported as verified", MARKER_CLIP_UNAVAILABLE, clipboardMarker)
                }
                val frameDeadline = SystemClock.uptimeMillis() + 10_000
                val ocr = LocalScreenOcr()
                var recognized = false
                var framesObserved = 0
                var lastStatus = "NO_FRAME"
                var lastLineCount = 0
                var darkPixels = 0
                var linesInInputArea = 0
                var paintedMarker = false
                var cropStatus = "NO_FRAME"
                var cropLineCount = 0
                var cropSignature = "NONE"
                var fullFrameMatch = false
                val generations = mutableSetOf<Long>()
                while ((!recognized || !fullFrameMatch) && SystemClock.uptimeMillis() < frameDeadline) {
                    assertEquals("Fixture must remain foreground while examining its frame", instrumentation.context.packageName,
                        activePackage(service, session.displayId))
                    val frame = session.snapshot()
                    if (frame != null) {
                        framesObserved++
                        generations.add(frame.generation)
                        darkPixels = 0
                        val cropLeft = bounds.left.coerceIn(0, frame.bitmap.width)
                        val cropTop = (bounds.top + 450).coerceIn(0, frame.bitmap.height)
                        val cropRight = minOf(cropLeft + 500, bounds.right, frame.bitmap.width)
                        val cropBottom = minOf(bounds.top + 850, bounds.bottom, frame.bitmap.height)
                        for (y in cropTop until cropBottom step 4) {
                            for (x in cropLeft until cropRight step 4) {
                                val color = frame.bitmap.getPixel(x, y)
                                if (Color.red(color) < 80 && Color.green(color) < 80 && Color.blue(color) < 80) darkPixels++
                                if (Color.red(color) in 10..30 && Color.green(color) in 190..210 && Color.blue(color) in 10..30) paintedMarker = true
                            }
                        }
                        val result = try {
                            if (cropRight > cropLeft && cropBottom > cropTop) {
                                val crop = android.graphics.Bitmap.createBitmap(frame.bitmap, cropLeft, cropTop,
                                    cropRight - cropLeft, cropBottom - cropTop)
                                val cropResult = try { ocr.recognize(crop) } finally { crop.recycle() }
                                cropStatus = cropResult.status.name
                                cropLineCount = cropResult.lines.size
                                // Only emit ordinal matches for the known synthetic test string, never recognized text.
                                cropSignature = cropResult.lines.joinToString("|") { line ->
                                    line.text.take(40).map { char ->
                                        val index = EXPECTED_TEXT.indexOf(char)
                                        if (index >= 0) ('1'.code + index).toChar() else if (char.isWhitespace()) '_' else '#'
                                    }.joinToString("")
                                }.take(160).ifEmpty { "NONE" }
                                recognized = compareUnseenText(EXPECTED_TEXT, emptyList(), cropResult.lines.map { it.text }) ==
                                    UnseenTextObservation.OBSERVED_ON_SCREEN
                            }
                            ocr.recognize(frame.bitmap)
                        } finally { frame.bitmap.recycle() }
                        lastStatus = result.status.name
                        lastLineCount = result.lines.size
                        assertEquals("Fixture changed while examining its frame", instrumentation.context.packageName,
                            activePackage(service, session.displayId))
                        linesInInputArea = result.lines.count { it.bounds.top < cropBottom && it.bounds.bottom > cropTop && it.bounds.left < cropRight }
                        fullFrameMatch = compareUnseenText(EXPECTED_TEXT, emptyList(), result.lines.map { it.text }) ==
                            UnseenTextObservation.OBSERVED_ON_SCREEN
                    }
                    if (!recognized || !fullFrameMatch) SystemClock.sleep(100)
                }
                assertTrue("Fixture text was not readable by local OCR (observation=$observation, frames=$framesObserved, generations=${generations.size}, status=$lastStatus, lines=$lastLineCount, fullFrameMatch=$fullFrameMatch, inputAreaLines=$linesInInputArea, darkPixels=$darkPixels, paintedMarker=$paintedMarker, cropStatus=$cropStatus, cropLines=$cropLineCount, cropSignature=$cropSignature)", recognized && fullFrameMatch)
                assertTrue("Unseen field must not be reported as verified", result.isError && fieldVerified == false)
                assertEquals("Production tool must observe the fixed test text on screen", "observed_on_screen", observation)
            } finally {
                val closed = try {
                    if (activePackage(service, session.displayId) == instrumentation.context.packageName) {
                        session.pressKey(KeyEvent.KEYCODE_BACK)
                        val closeDeadline = SystemClock.uptimeMillis() + 5_000
                        while (activePackage(service, session.displayId) == instrumentation.context.packageName &&
                            SystemClock.uptimeMillis() < closeDeadline) SystemClock.sleep(100)
                    }
                    activePackage(service, session.displayId) != instrumentation.context.packageName
                } finally {
                    try { control.close() } finally { session.release() }
                }
                assertTrue("Fixture must be closed before display release", closed)
                assertFalse("Released session must be invalid", session.valid)
                assertEquals("Primary display foreground changed", mainPackage, activePackage(service, Display.DEFAULT_DISPLAY))
            }
        } finally { adb.disconnect() }
    }

    private fun activePackage(service: AccessibilityCoreService, displayId: Int): String? {
        val root = service.getActiveWindowRoot(displayId) ?: return null
        return try { root.packageName?.toString() } finally { root.recycle() }
    }

    private fun waitForMarker(service: AccessibilityCoreService, displayId: Int, value: String) {
        waitForOneOfMarkers(service, displayId, setOf(value))
    }

    private fun waitForOneOfMarkers(service: AccessibilityCoreService, displayId: Int, values: Set<String>): String {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = service.getActiveWindowRoot(displayId)
            val found = try { if (root == null) null else values.firstOrNull { containsDescription(root, it) } } finally { root?.recycle() }
            if (found != null) return found
            SystemClock.sleep(100)
        }
        error("Expected fixture marker was not observed")
    }

    private fun containsDescription(node: AccessibilityNodeInfo, value: String): Boolean {
        if (node.contentDescription?.toString() == value) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = try { containsDescription(child, value) } finally { child.recycle() }
            if (found) return true
        }
        return false
    }

    private fun hasEditable(node: AccessibilityNodeInfo): Boolean {
        if (node.isEditable) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = try { hasEditable(child) } finally { child.recycle() }
            if (found) return true
        }
        return false
    }
}
