package com.alipay.pi.debug

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.RectF
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.google.gson.JsonObject

internal object FixtureProbePolicy {
    fun packageCategory(candidate: String?, expectedPackage: String): String = when (candidate) {
        null -> "null"
        "$expectedPackage.test" -> "fixture"
        expectedPackage -> "target"
        else -> "other"
    }

    fun isTrustedFixture(packageName: String?, expectedPackage: String, signatureMatches: Boolean,
                         instrumentationTargetsApp: Boolean): Boolean =
        packageName == "$expectedPackage.test" && signatureMatches && instrumentationTargetsApp

    fun trustResult(packageName: String?, expectedPackage: String, signatureMatches: Boolean,
                    instrumentationTargetsApp: Boolean): String = when {
        packageName != "$expectedPackage.test" -> "package_mismatch"
        !signatureMatches -> "signature_mismatch"
        !instrumentationTargetsApp -> "instrumentation_mismatch"
        else -> "trusted"
    }

    fun inputKind(inputType: Int): String {
        val typeClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when {
            inputType == InputType.TYPE_NULL -> "null"
            typeClass == InputType.TYPE_CLASS_TEXT && variation in setOf(
                InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD) -> "password"
            typeClass == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD -> "password"
            else -> "other"
        }
    }

    fun isAllowedWechatEditor(hostPackage: String, debuggable: Boolean, editorPackage: String?, inputType: Int): Boolean =
        hostPackage == "com.alipay.pi.isolated" && debuggable && editorPackage == "com.tencent.mm" &&
            inputKind(inputType) == "other"

    fun covers(left: Float, top: Float, right: Float, bottom: Float, x: Float, y: Float): Boolean =
        listOf(left, top, right, bottom, x, y).all { it.isFinite() } &&
            left < right && top < bottom && x >= left && x < right && y >= top && y < bottom
}

/** Debug-only, read-only probe. It never reads or writes editor contents. */
class FixtureProbeInputMethod : InputMethodService() {
    private var trusted = false
    private var wechatArmed = false

    override fun onCreate() {
        super.onCreate()
        activeService = this
        FixtureProbeState.serviceCreated()
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        wechatArmed = false
        val trust = fixtureTrust(attribute?.packageName)
        trusted = trust == "trusted"
        val wechat = allowsWechat(attribute)
        FixtureProbeState.inputStarted(if (wechat) "wechat_available" else trust,
            if (wechat) "wechat" else FixtureProbePolicy.packageCategory(attribute?.packageName, packageName))
        if ((!trusted && !wechat) || attribute == null) return
        val imeDisplayId = if (Build.VERSION.SDK_INT >= 30) display?.displayId else null
        FixtureProbeState.started(FixtureProbePolicy.inputKind(attribute.inputType), imeDisplayId)
        if (trusted) requestBounds()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (trusted && fixtureTrust(info?.packageName) == "trusted") requestBounds()
    }

    override fun onFinishInput() {
        trusted = false
        wechatArmed = false
        FixtureProbeState.inputFinished()
        super.onFinishInput()
    }

    override fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo?) {
        super.onUpdateCursorAnchorInfo(info)
        val fixture = trusted && fixtureTrust(currentInputEditorInfo?.packageName) == "trusted"
        if ((!fixture && !(wechatArmed && allowsWechat(currentInputEditorInfo))) || Build.VERSION.SDK_INT < 33) return
        val callbackAt = SystemClock.elapsedRealtimeNanos()
        val local = info?.editorBoundsInfo?.editorBounds
        if (local == null) {
            FixtureProbeState.boundsUnavailable(callbackAt)
            return
        }
        val screen = RectF(local)
        info.matrix.mapRect(screen)
        if (!listOf(screen.left, screen.top, screen.right, screen.bottom).all { it.isFinite() } || screen.isEmpty) {
            FixtureProbeState.boundsUnavailable(callbackAt)
            return
        }
        FixtureProbeState.bounds(screen.left, screen.top, screen.right, screen.bottom, callbackAt)
    }

    internal fun requestFixtureBounds(aX: Int, aY: Int, bX: Int, bY: Int): Boolean {
        if (packageName != "com.alipay.pi.isolated" || !trusted ||
            fixtureTrust(currentInputEditorInfo?.packageName) != "trusted" ||
            listOf(aX, aY, bX, bY).any { it !in 0..4095 }) return false
        FixtureProbeState.beginRequest(aX, aY, bX, bY, SystemClock.elapsedRealtimeNanos())
        requestBounds()
        return true
    }

    internal fun requestWechatBounds(): Boolean {
        if (!allowsWechat(currentInputEditorInfo)) return false
        wechatArmed = true
        FixtureProbeState.beginWechatRequest(SystemClock.elapsedRealtimeNanos())
        requestBounds()
        return true
    }

    companion object { internal var activeService: FixtureProbeInputMethod? = null }

    private fun allowsWechat(editor: EditorInfo?): Boolean = editor != null &&
        FixtureProbePolicy.isAllowedWechatEditor(packageName,
            applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0, editor.packageName, editor.inputType)

    private fun requestBounds() {
        if (Build.VERSION.SDK_INT < 33) {
            FixtureProbeState.requested("unsupported_api")
            return
        }
        val connection = currentInputConnection
        val requested = runCatching {
            connection?.requestCursorUpdates(InputConnection.CURSOR_UPDATE_IMMEDIATE or
                InputConnection.CURSOR_UPDATE_MONITOR or InputConnection.CURSOR_UPDATE_FILTER_EDITOR_BOUNDS) == true
        }.getOrDefault(false)
        FixtureProbeState.requested(if (requested) "accepted" else "unavailable")
    }

    private fun fixtureTrust(candidate: String?): String = runCatching {
        val testPackage = "$packageName.test"
        val sameSignature = packageManager.checkSignatures(packageName, testPackage) == PackageManager.SIGNATURE_MATCH
        @Suppress("DEPRECATION")
        val info = packageManager.getInstrumentationInfo(ComponentName(testPackage, "androidx.test.runner.AndroidJUnitRunner"), 0)
        FixtureProbePolicy.trustResult(candidate, packageName, sameSignature, info.targetPackage == packageName)
    }.getOrDefault("inspection_unavailable")
}

internal object FixtureProbeState {
    private var state = "inactive"
    private var kind = "unknown"
    private var request = "not_requested"
    private var imeDisplay: Int? = null
    private var coversA: Boolean? = null
    private var coversB: Boolean? = null
    private var lifecycle = "service_not_started"
    private var trust = "not_checked"
    private var packageCategory = "not_checked"
    private var epoch = 0L
    private var callbackSeq = 0L
    private var callbackAt = 0L
    private var requestEpoch = 0L
    private var requestSeq = 0L
    private var requestAt = 0L
    private var points: IntArray? = null
    private var bounds: FloatArray? = null

    @Synchronized fun reset() {
        state = "inactive"; kind = "unknown"; request = "not_requested"; imeDisplay = null
        coversA = null; coversB = null
        points = null; bounds = null; callbackAt = 0; requestEpoch = 0; requestSeq = 0; requestAt = 0
    }
    @Synchronized fun serviceCreated() { reset(); lifecycle = "service_created"; trust = "not_checked"; packageCategory = "not_checked" }
    @Synchronized fun inputStarted(result: String, category: String) {
        epoch++; reset(); lifecycle = "input_started"; trust = result; packageCategory = category
    }
    @Synchronized fun inputFinished() { epoch++; reset(); lifecycle = "input_finished" }
    @Synchronized fun started(inputKind: String, displayId: Int?) {
        state = "fixture_input"; kind = inputKind; imeDisplay = displayId
    }
    @Synchronized fun requested(value: String) { request = value }
    @Synchronized fun beginRequest(aX: Int, aY: Int, bX: Int, bY: Int, now: Long) {
        points = intArrayOf(aX, aY, bX, bY); requestEpoch = epoch; requestSeq = callbackSeq; requestAt = now
        state = "fixture_input"; bounds = null; coversA = null; coversB = null
    }
    @Synchronized fun beginWechatRequest(now: Long) {
        points = null; requestEpoch = epoch; requestSeq = callbackSeq; requestAt = now
        state = "wechat_input"; bounds = null; coversA = null; coversB = null
    }
    @Synchronized fun boundsUnavailable(now: Long) {
        callbackSeq++; callbackAt = now; state = "bounds_unavailable"; bounds = null; coversA = null; coversB = null
    }
    @Synchronized fun bounds(left: Float, top: Float, right: Float, bottom: Float, now: Long) {
        callbackSeq++; callbackAt = now; state = "bounds_reported"; bounds = floatArrayOf(left, top, right, bottom)
        val p = points
        coversA = p?.let { FixtureProbePolicy.covers(left, top, right, bottom, it[0].toFloat(), it[1].toFloat()) }
        coversB = p?.let { FixtureProbePolicy.covers(left, top, right, bottom, it[2].toFloat(), it[3].toFloat()) }
    }
    @Synchronized fun snapshot(): String = JsonObject().apply {
        addProperty("state", state); addProperty("input_kind", kind); addProperty("request", request)
        addProperty("lifecycle", lifecycle); addProperty("trust", trust); addProperty("package_category", packageCategory)
        addProperty("editor_epoch", epoch); addProperty("callback_seq", callbackSeq); addProperty("callback_elapsed_nanos", callbackAt)
        addProperty("request_epoch", requestEpoch); addProperty("request_seq", requestSeq); addProperty("request_elapsed_nanos", requestAt)
        bounds?.let { addProperty("bounds_left", it[0]); addProperty("bounds_top", it[1]); addProperty("bounds_right", it[2]); addProperty("bounds_bottom", it[3]) }
        imeDisplay?.let { addProperty("ime_display_id", it) }
        coversA?.let { addProperty("covers_fixture_a", it) }
        coversB?.let { addProperty("covers_fixture_b", it) }
        addProperty("editor_display", "unknown")
        addProperty("freshness", "unverified")
    }.toString()
}

class FixtureProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.alipay.pi.DEBUG_FIXTURE_IME_STATUS") {
            resultCode = 1
            return
        }
        val observerPid = intent.getIntExtra("observer_pid", -1)
        val requestTriggered = when (intent.getStringExtra("command")) {
            "request" -> FixtureProbeInputMethod.activeService?.requestFixtureBounds(
                intent.getIntExtra("a_x", -1), intent.getIntExtra("a_y", -1),
                intent.getIntExtra("b_x", -1), intent.getIntExtra("b_y", -1)) == true
            "request_wechat" -> FixtureProbeInputMethod.activeService?.requestWechatBounds() == true
            else -> false
        }
        val snapshot = com.google.gson.JsonParser.parseString(FixtureProbeState.snapshot()).asJsonObject
        snapshot.addProperty("request_triggered", requestTriggered)
        snapshot.addProperty("probe_pid", android.os.Process.myPid())
        snapshot.addProperty("same_process_as_observer", observerPid > 0 && observerPid == android.os.Process.myPid())
        resultCode = 0
        resultData = snapshot.toString()
    }
}
