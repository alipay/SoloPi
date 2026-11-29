package com.alipay.pi.service.accessibility

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.WindowManager
import java.io.File
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.EditText
import android.text.InputType
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.View
import android.view.Window

class ScrollFixtureActivity : Activity() {
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (intent.getBooleanExtra("log_synthetic_gesture_timing", false) || intent.getBooleanExtra("log_node_gesture_timing", false) || File(filesDir, "solopi-timed-recording-fixture").isFile || File(filesDir, "solopi-raw-page-log").isFile) {
            for (index in 0 until event.historySize) {
                android.util.Log.i("SoloPiSyntheticGestureTiming", "action=history x=${event.getHistoricalX(index).toInt()} y=${event.getHistoricalY(index).toInt()} elapsed=${event.getHistoricalEventTime(index) - event.downTime}")
            }
            android.util.Log.i("SoloPiSyntheticGestureTiming", "action=${event.actionMasked} x=${event.x.toInt()} y=${event.y.toInt()} elapsed=${event.eventTime - event.downTime}")
            if (event.pointerCount > 1) {
                android.util.Log.i("SoloPiSyntheticPinch", "action=${event.actionMasked} elapsed=${event.eventTime - event.downTime} x0=${event.getX(0).toInt()} y0=${event.getY(0).toInt()} x1=${event.getX(1).toInt()} y1=${event.getY(1).toInt()}")
            }
        }
        if (intent.getBooleanExtra("log_multi_touch", false) || File(filesDir, "solopi-live-log-fixture").isFile) {
            val ids = StringBuilder()
            var index = 0
            while (index < event.pointerCount) {
                if (index > 0) ids.append(',')
                ids.append(event.getPointerId(index))
                index++
            }
            val ageMs = java.lang.Math.max(0L, android.os.SystemClock.uptimeMillis() - event.eventTime)
            android.util.Log.i("LiveMultiCoordinatorFixture", "action=${event.actionMasked} index=${event.actionIndex} ids=$ids down=${event.downTime} history=${event.historySize} age_ms=$ageMs")
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra("node_draw_fixture", false)) {
            val status = TextView(this)
            status.text = "node-draw:0"
            val values = floatArrayOf(0f, 0f)
            val count = intArrayOf(0)
            val target = TextView(this)
            target.text = "draw target"
            target.contentDescription = "node-draw-target"
            if (intent.getBooleanExtra("node_draw_hide_on_click", false)) target.setOnClickListener { target.visibility = View.INVISIBLE }
            target.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) values[0] = event.y
                if (event.actionMasked == MotionEvent.ACTION_UP && kotlin.math.abs(event.y - values[0]) > 50f) {
                    count[0]++
                    status.text = "node-draw:${count[0]}"
                }
                true
            }
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            content.addView(status)
            content.addView(target, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            setContentView(content)
            return
        }
        if (intent.getBooleanExtra("toast_assert_fixture", false)) {
            val button = TextView(this)
            button.text = "Show fixture toast"
            button.contentDescription = "toast-trigger"
            button.setPadding(80, 120, 80, 120)
            button.setOnClickListener { android.widget.Toast.makeText(this,
                if (intent.getBooleanExtra("toast_numeric_fixture", false)) "42" else "fixture toast message",
                android.widget.Toast.LENGTH_SHORT).show() }
            setContentView(button)
            return
        }
        if (intent.getBooleanExtra("pinch_fixture", false)) {
            val status = TextView(this)
            status.text = "pinch-in:0 out:0"
            val distances = floatArrayOf(0f, 0f)
            val counts = intArrayOf(0, 0)
            val target = TextView(this)
            target.text = "pinch target"
            target.setOnTouchListener { _, event ->
                    if (event.pointerCount >= 2) {
                        val dx = event.getX(0) - event.getX(1)
                        val dy = event.getY(0) - event.getY(1)
                        val distance = kotlin.math.sqrt(dx * dx + dy * dy)
                        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) distances[0] = distance
                        if (event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_POINTER_UP) distances[1] = distance
                        if (event.actionMasked == MotionEvent.ACTION_POINTER_UP && distances[0] > 0f) {
                            if (distances[1] < distances[0] - 20f) counts[0]++
                            if (distances[1] > distances[0] + 20f) counts[1]++
                            status.text = "pinch-in:${counts[0]} out:${counts[1]}"
                        }
                    }
                    true
            }
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            content.addView(status)
            content.addView(target, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            setContentView(content)
            return
        }
        if (File(filesDir, "solopi-manual-editable-fixture").isFile) {
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            val target = TextView(this)
            target.text = "Manual timing target"
            target.isFocusableInTouchMode = true
            target.isClickable = true
            content.addView(target, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            val input = EditText(this)
            input.hint = "Unfocused search"
            content.addView(input)
            setContentView(content)
            target.requestFocus()
            return
        }
        if (intent.getBooleanExtra("node_click_rejection_fixture", false)) {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val status = TextView(this).apply { text = "node-taps:0" }
            val taps = intArrayOf(0)
            val target = TextView(this).apply {
                text = "node-gesture-target"
                setPadding(40, 80, 40, 80)
                setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_UP) { taps[0]++; status.text = "node-taps:${taps[0]}" }
                    true
                }
                isClickable = false
            }
            content.addView(target); content.addView(status); setContentView(content)
            return
        }
        if (File(filesDir, "solopi-multitouch-record-fixture").isFile) {
            setContentView(TextView(this).apply { text = "Multi-touch recording fixture"; textSize = 24f })
            return
        }
        if (intent.getBooleanExtra("recorded_fallback_ambiguous", false)) {
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            val first = TextView(this)
            first.text = "First target"; first.textSize = 24f; first.contentDescription = "shared recorded target"
            first.setPadding(30, 30, 30, 30); first.setOnClickListener { first.text = "clicked First target" }
            val second = TextView(this)
            second.text = "Second target"; second.textSize = 24f
            second.contentDescription = if (intent.getBooleanExtra("recorded_fallback_similar", false)) "shared recorded target extra" else "shared recorded target"
            second.setPadding(30, 30, 30, 30); second.setOnClickListener { second.text = "clicked Second target" }
            content.addView(first); content.addView(second)
            setContentView(content)
            return
        }
        if (intent.hasExtra("locator_depth_fixture")) {
            val root = FrameLayout(this)
            root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            var parent = root
            for (index in 0 until intent.getIntExtra("locator_depth_fixture", 0)) {
                val child = FrameLayout(this)
                child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                parent.addView(child); parent = child
            }
            val target = TextView(this)
            target.text = "depth fixture target"
            parent.addView(target)
            setContentView(root)
            return
        }
        if (intent.getBooleanExtra("legacy_xpath_order_fixture", false)) {
            val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val firstGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
            repeat(3) { index -> firstGroup.addView(TextView(this).apply { text = "xpath filler $index" }) }
            firstGroup.addView(android.widget.Button(this).apply {
                text = "xpath first"
                setOnClickListener { text = "xpath first clicked" }
            })
            val secondGroup = LinearLayout(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES }
            secondGroup.addView(android.widget.Button(this).apply {
                text = "xpath second"
                setOnClickListener { text = "xpath second clicked" }
            })
            layout.addView(firstGroup); layout.addView(secondGroup); setContentView(layout)
            return
        }
        if (File("/data/local/tmp/solopi-geometry-replay-fixture").isFile) {
            val layout = FrameLayout(this)
            val status = TextView(this).apply { text = "geometry-ready"; textSize = 24f }
            val target = TextView(this).apply {
                text = "geometry-target"; textSize = 24f; gravity = android.view.Gravity.CENTER
                setOnLongClickListener { status.text = "geometry-long-clicked"; true }
            }
            layout.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layout.addView(target, FrameLayout.LayoutParams(300, 300, android.view.Gravity.CENTER))
            setContentView(layout)
            return
        }
        if (intent.getBooleanExtra("legacy_empty_desc_null_fixture", false)) {
            val layout = LinearLayout(this); layout.orientation = LinearLayout.VERTICAL
            val first = object : TextView(this) {
                override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info); info.className = "android.widget.TextView"; info.contentDescription = ""
                }
            }
            first.text = "empty-desc-null-target"; first.textSize = 24f; first.setPadding(40, 50, 40, 50)
            first.setOnClickListener { first.text = "empty-desc-null-clicked" }
            val second = TextView(this); second.text = "empty-desc-null-target"; second.textSize = 24f; second.setPadding(40, 50, 40, 50)
            second.setOnClickListener { second.text = "null-desc-clicked" }
            layout.addView(first); layout.addView(second); setContentView(layout)
            return
        }
        if (intent.getBooleanExtra("legacy_node_type_fixture", false)) {
            val target = TextView(this).apply {
                text = "legacy-node-type-target"; textSize = 24f; setPadding(40, 50, 40, 50)
                setOnClickListener {
                    if (intent.getBooleanExtra("delayed_response_fixture", false)) postDelayed({ text = "legacy-node-type-clicked" }, 400)
                    else text = "legacy-node-type-clicked"
                }
            }
            setContentView(target)
            return
        }
        if (intent.getBooleanExtra("legacy_empty_desc_fixture", false)) {
            val layout = LinearLayout(this); layout.orientation = LinearLayout.VERTICAL
            val first = TextView(this); first.text = "empty-desc-target"; first.contentDescription = ""; first.textSize = 24f; first.setPadding(40, 50, 40, 50)
            first.setOnClickListener { first.text = "empty-desc-clicked" }
            val second = TextView(this); second.text = "empty-desc-target"; second.contentDescription = "named"; second.textSize = 24f; second.setPadding(40, 50, 40, 50)
            second.setOnClickListener { second.text = "named-desc-clicked" }
            layout.addView(first); layout.addView(second); setContentView(layout)
            return
        }
        if (intent.getBooleanExtra("legacy_empty_id_fixture", false)) {
            val layout = LinearLayout(this); layout.orientation = LinearLayout.VERTICAL
            val first = object : TextView(this) {
                override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info); info.className = "android.widget.TextView"; info.viewIdResourceName = ""
                }
            }
            first.text = "empty-id-target"; first.textSize = 24f; first.setPadding(40, 50, 40, 50)
            first.setOnClickListener { first.text = "empty-id-clicked" }
            val second = TextView(this); second.text = "empty-id-target"; second.textSize = 24f; second.setPadding(40, 50, 40, 50)
            second.setOnClickListener { second.text = "null-id-clicked" }
            layout.addView(first); layout.addView(second); setContentView(layout)
            return
        }
        if (intent.getBooleanExtra("legacy_permission_system", false)) {
            val status = TextView(this); status.text = "system permission fixture"; setContentView(status)
            requestPermissions(arrayOf("android.permission.CAMERA"), 38)
            return
        }
        if (intent.hasExtra("legacy_keyboard_fixture") || File("/data/local/tmp/solopi-rapid-click-fixture").isFile) {
            val layout = LinearLayout(this)
            layout.orientation = LinearLayout.VERTICAL
            if (intent.getBooleanExtra("rapid_click_timing", false)) layout.setPadding(0, (120 * resources.displayMetrics.density).toInt(), 0, 0)
            val output = TextView(this)
            output.text = "Result: "; output.textSize = 24f
            layout.addView(output)
            val alpha = LinearLayout(this)
            val numeric = LinearLayout(this)
            val a = TextView(this); a.text = "A"; a.textSize = 24f; a.setPadding(50, 50, 50, 50)
            val b = TextView(this); b.text = "b"; b.textSize = 24f; b.setPadding(50, 50, 50, 50)
            if (intent.getBooleanExtra("rapid_click_timing", false)) b.contentDescription = "timed-multiclick-target"
            if (intent.getBooleanExtra("record_geometry_fixture", false)) b.setOnLongClickListener { true }
            val punctuation = TextView(this); punctuation.text = "!"; punctuation.textSize = 24f; punctuation.setPadding(30, 50, 30, 50)
            val chinese = TextView(this); chinese.text = "中"; chinese.textSize = 24f; chinese.setPadding(30, 50, 30, 50)
            val space = TextView(this); space.text = " "; space.textSize = 24f; space.setPadding(30, 50, 30, 50)
            val toNumeric = TextView(this); toNumeric.text = "123"; toNumeric.textSize = 24f; toNumeric.setPadding(50, 50, 50, 50)
            val one = TextView(this); one.text = "1"; one.textSize = 24f; one.setPadding(50, 50, 50, 50)
            val toAlpha = TextView(this); toAlpha.text = "ABC"; toAlpha.textSize = 24f; toAlpha.setPadding(50, 50, 50, 50)
            a.setOnClickListener { output.text = output.text.toString() + "a" }
            b.setOnClickListener {
                output.text = if (intent.getBooleanExtra("rapid_click_timing", false))
                    output.text.toString() + " ${android.os.SystemClock.elapsedRealtime()}"
                else output.text.toString() + "b"
            }
            punctuation.setOnClickListener { output.text = output.text.toString() + "!" }
            chinese.setOnClickListener { output.text = output.text.toString() + "中" }
            space.setOnClickListener { output.text = output.text.toString() + " " }
            one.setOnClickListener { output.text = output.text.toString() + "1" }
            toNumeric.setOnClickListener { alpha.visibility = View.GONE; numeric.visibility = View.VISIBLE }
            toAlpha.setOnClickListener { numeric.visibility = View.GONE; alpha.visibility = View.VISIBLE }
            alpha.addView(a); alpha.addView(b); alpha.addView(punctuation); alpha.addView(chinese); alpha.addView(space); alpha.addView(toNumeric)
            if (intent.getBooleanExtra("rapid_click_duplicate", false)) {
                val duplicate = TextView(this); duplicate.text = "b"; duplicate.textSize = 24f
                duplicate.setPadding(50, 50, 50, 50); duplicate.setOnClickListener { output.text = "wrong" }
                alpha.addView(duplicate)
            }
            if (intent.getBooleanExtra("legacy_keyboard_fixture", false)) {
                val duplicate = TextView(this); duplicate.text = "a"; duplicate.textSize = 24f; duplicate.setPadding(50, 50, 50, 50)
                duplicate.setOnClickListener { output.text = "wrong" }
                alpha.addView(duplicate)
            }
            numeric.addView(one); numeric.addView(toAlpha); numeric.visibility = View.GONE
            layout.addView(alpha); layout.addView(numeric); setContentView(layout)
            return
        }
        if (intent.hasExtra("legacy_unicode_input_fixture")) {
            val output = TextView(this).apply { text = "editor-action:none" }
            if (intent.getBooleanExtra("click_without_focus_fixture", false)) {
                output.contentDescription = "click-without-focus"
                output.isFocusableInTouchMode = true
                output.setOnClickListener { output.requestFocus() }
            }
            val input = if (intent.getBooleanExtra("legacy_reject_editor_action", false)) object : EditText(this) {
                override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? {
                    val original = super.onCreateInputConnection(outAttrs) ?: return null
                    return object : android.view.inputmethod.InputConnectionWrapper(original, false) {
                        override fun performEditorAction(actionCode: Int): Boolean {
                            output.text = "editor-action:rejected"
                            return false
                        }
                    }
                }
            } else EditText(this)
            input.contentDescription = if (intent.getBooleanExtra("legacy_reject_editor_action", false))
                "legacy-unicode-field-reject" else "legacy-unicode-field"
            input.setText("before")
            val action = intent.getIntExtra("legacy_editor_action", -1)
            if (action >= 0) {
                input.imeOptions = action
                input.setOnEditorActionListener { _, actionId, _ -> output.text = "editor-action:$actionId"; true }
                input.setOnKeyListener { _, keyCode, event ->
                    if (keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN) {
                        output.text = "editor-key:enter"; true
                    } else false
                }
            }
            if (intent.getBooleanExtra("legacy_unicode_input_fixture", false))
                input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            val content = LinearLayout(this)
            content.orientation = LinearLayout.VERTICAL
            content.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 180))
            if (action >= 0) content.addView(output)
            if (intent.getBooleanExtra("keep_input_unfocused", false)) {
                content.isFocusableInTouchMode = true
                content.requestFocus()
            }
            setContentView(content)
            return
        }
        if (intent.hasExtra("legacy_alert_fixture")) {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val mode = intent.getStringExtra("legacy_alert_fixture")
            val label = if ("one".equals(mode) || "ambiguous".equals(mode)) "下一步" else "下一步说明"
            val first = TextView(this)
            first.text = label; first.textSize = 24f
            first.setPadding(30, 50, 30, 50)
            first.setOnClickListener { first.text = "clicked" }
            content.addView(first)
            if ("ambiguous".equals(mode)) {
                val second = TextView(this)
                second.text = "确定"; second.textSize = 24f
                second.setPadding(30, 50, 30, 50)
                second.setOnClickListener { second.text = "clicked" }
                content.addView(second)
            }
            setContentView(content)
            return
        }
        if (intent.hasExtra("legacy_permission_fixture")) {
            val mode = intent.getStringExtra("legacy_permission_fixture")
            val content = LinearLayout(this); content.orientation = LinearLayout.VERTICAL
            val status = TextView(this)
            status.text = if ("sequence".equals(mode)) "permission sequence" else if ("ambiguous".equals(mode)) "permission ambiguous" else "permission none"
            content.addView(status)
            if ("sequence".equals(mode)) {
                val button = TextView(this); button.text = "好的"; button.textSize = 24f; button.setPadding(50, 50, 50, 50)
                button.setOnClickListener {
                    if ("好的".equals(button.text)) button.text = "允许" else { button.text = "done"; status.text = "handled twice" }
                }
                content.addView(button)
            } else if ("ambiguous".equals(mode)) {
                val first = TextView(this); first.text = "好的"; first.setOnClickListener { status.text = "wrong" }; content.addView(first)
                val second = TextView(this); second.text = "允许"; second.setOnClickListener { status.text = "wrong" }; content.addView(second)
            } else {
                val nonmatch = TextView(this); nonmatch.text = "好的说明"; nonmatch.setOnClickListener { status.text = "wrong" }; content.addView(nonmatch)
            }
            setContentView(content)
            return
        }
        if (intent.getBooleanExtra("log_synthetic_gesture_timing", false) || File(filesDir, "solopi-timed-recording-fixture").isFile) {
            val touchTarget = View(this)
            touchTarget.isClickable = true
            setContentView(touchTarget)
            return
        }
        if (File(filesDir, "solopi-recording-visual-fixture").isFile) {
            setContentView(TextView(this).apply {
                text = "Recording visual target"
                contentDescription = "recording-visual-target"
                textSize = 24f
                setTextColor(Color.BLACK)
                setBackgroundColor(Color.WHITE)
                setOnClickListener {
                    postDelayed({ setBackgroundColor(Color.BLACK); setTextColor(Color.WHITE); text = "Recording visual changed" }, 500L)
                }
            })
            return
        }
        if (File(filesDir, "solopi-assistant-fixture").isFile) {
            val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            repeat(2) { index ->
                val label = TextView(this).apply { text = if (index == 0) "assistant first" else "assistant second"; textSize = 24f }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label)
                    setOnClickListener { label.text = if (index == 0) "clicked first" else "clicked second" }
                }
                content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300))
            }
            setContentView(content)
            return
        }
        if (File(filesDir, "solopi-empty-assistant-fixture").isFile) {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                if (!File(filesDir, "solopi-covered-assistant-fixture").isFile)
                    setPadding(0, (120 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            repeat(2) { index ->
                val label = TextView(this).apply {
                    text = if (index == 0) "" else "other"
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label)
                    setOnClickListener { label.text = "empty assistant clicked $index" }
                }
                content.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300))
            }
            if (File(filesDir, "solopi-overlap-assistant-fixture").isFile) {
                val frame = android.widget.FrameLayout(this)
                frame.addView(content)
                val overlay = TextView(this).apply { text = "overlay"; setBackgroundColor(Color.WHITE) }
                val overlayParams = android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
                overlayParams.topMargin = (120 * resources.displayMetrics.density).toInt()
                frame.addView(overlay, overlayParams)
                setContentView(frame)
            } else setContentView(content)
            return
        }
        if (File(filesDir, "solopi-virtual-secure-fixture").isFile) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (File(filesDir, "solopi-virtual-noise-fixture").isFile) {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(object : View(this) {
                private val image = Bitmap.createBitmap(360, 800, Bitmap.Config.ARGB_8888).apply {
                    val random = java.util.Random(4567)
                    val pixels = IntArray(width * height) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }
                    setPixels(pixels, 0, width, 0, 0, width, height)
                }
                override fun onDraw(canvas: Canvas) { canvas.drawBitmap(image, null, Rect(0, 0, width, height), null) }
                override fun onDetachedFromWindow() { image.recycle(); super.onDetachedFromWindow() }
            })
            return
        }
        if (File(filesDir, "solopi-virtual-visual-fixture").isFile) {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(object : View(this) {
                private var label = "VISUAL TARGET"
                private var downY = 0f
                private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 32 * resources.displayMetrics.scaledDensity }
                override fun onDraw(canvas: Canvas) {
                    canvas.drawColor(Color.WHITE)
                    canvas.drawText(label, 24 * resources.displayMetrics.density,
                        120 * resources.displayMetrics.density, labelPaint)
                }
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) downY = event.y
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        label = if (kotlin.math.abs(event.y - downY) <= 20 * resources.displayMetrics.density) "VISUAL CLICKED"
                            else if (event.y < downY) "VISUAL UP" else "VISUAL DOWN"
                        invalidate()
                    }
                    return true
                }
            })
            return
        }
        val redirect = getSharedPreferences("replay_redirect_fixture", MODE_PRIVATE)
        if (redirect.getBoolean("redirect_next_launch", false)) {
            check(redirect.edit().remove("redirect_next_launch").commit())
            startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
            finish()
            return
        }
        val horizontal = intent.getBooleanExtra("horizontal", false)
        if (intent.getBooleanExtra("list_scroll_fixture", false) || File(filesDir, "solopi-list-scroll-fixture").isFile) {
            val items = java.util.ArrayList<String>()
            var index = 0
            while (index < 100) { items.add("Virtual item $index"); index++ }
            val inputFixture = File(filesDir, "solopi-virtual-list-input").isFile
            val clickCounts = IntArray(100)
            setContentView(android.widget.ListView(this).apply {
                contentDescription = "virtual-list"
                itemsCanFocus = inputFixture
                val listAdapter = object : android.widget.ArrayAdapter<String>(this@ScrollFixtureActivity, android.R.layout.simple_list_item_1, items) {
                    override fun getViewTypeCount(): Int = if (inputFixture) 2 else 1
                    override fun getItemViewType(position: Int): Int = if (inputFixture && position == 20) 1 else 0
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                        if (inputFixture && position == 20 && convertView is EditText) return convertView
                        if (inputFixture && position == 20) return EditText(this@ScrollFixtureActivity).apply {
                            contentDescription = "virtual list input 20"
                            if (intent.getBooleanExtra("focus_diagnostic", false)) {
                                setOnFocusChangeListener { view, focused ->
                                    android.util.Log.i("SoloPiFocusFixture", "focus=$focused attached=${view.isAttachedToWindow} window=${view.hasWindowFocus()}")
                                }
                                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                                    override fun onViewAttachedToWindow(view: View) { android.util.Log.i("SoloPiFocusFixture", "attached focus=${view.hasFocus()}") }
                                    override fun onViewDetachedFromWindow(view: View) { android.util.Log.i("SoloPiFocusFixture", "detached focus=${view.hasFocus()}") }
                                })
                            }
                            setText(items[position])
                            addTextChangedListener(object : android.text.TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                                    items[position] = s?.toString().orEmpty()
                                }
                                override fun afterTextChanged(s: android.text.Editable?) = Unit
                            })
                        }
                        return super.getView(position, if (convertView is EditText) null else convertView, parent)
                    }
                }
                adapter = listAdapter
                setOnItemClickListener { _, _, position, _ ->
                    clickCounts[position]++
                    items[position] = "Virtual clicked $position: ${clickCounts[position]}"
                    listAdapter.notifyDataSetChanged()
                }
                setOnItemLongClickListener { _, _, position, _ ->
                    items[position] = "Virtual long $position"
                    listAdapter.notifyDataSetChanged()
                    true
                }
            })
            return
        }
        if (intent.getBooleanExtra("nested_scroll", false) || File(filesDir, "solopi-nested-scroll-fixture").isFile) {
            val density = resources.displayMetrics.density
            val innerContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            repeat(40) { index ->
                innerContent.addView(TextView(this).apply { text = "Nested item $index"; textSize = 18f },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (60 * density).toInt()))
            }
            val inner = object : ScrollView(this) {
                override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(info)
                    if (intent.getBooleanExtra("nested_unavailable_forward", false)) {
                        info.removeAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                        info.addAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                    }
                }
            }.apply { contentDescription = "nested-inner"; addView(innerContent) }
            val outerContent = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (250 * density).toInt()))
                addView(TextView(this@ScrollFixtureActivity).apply { text = "Outer area" },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1000 * density).toInt()))
            }
            setContentView(ScrollView(this).apply { contentDescription = "nested-outer"; addView(outerContent) })
            return
        }
        val inputFixture = File(filesDir, "solopi-virtual-input-fixture").isFile
        val duplicateInput = File(filesDir, "solopi-duplicate-input-fixture").isFile
        val classLocatorFixture = File(filesDir, "solopi-class-locator-fixture").isFile
        val content = LinearLayout(this).apply { orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        if (!horizontal && File(filesDir, "solopi-safe-inset-fixture").isFile) {
            content.setPadding(0, (120 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        repeat(60) { index ->
            val item = if (!horizontal && index == 15 && intent.getBooleanExtra("legacy_search_input_fixture", false)) EditText(this).apply {
                contentDescription = "legacy-scroll-input"
                isCursorVisible = false
            } else if (inputFixture && !horizontal && index in 2..3 && (!classLocatorFixture || index == 2)) EditText(this).apply {
                contentDescription = if (duplicateInput) "duplicate-input" else if (index == 2) "virtual-input-fixture" else "virtual-password-fixture"
                if (classLocatorFixture) setText("class-shared")
                isCursorVisible = false
                if (index == 2 && File(filesDir, "solopi-change-on-focus-fixture").isFile) {
                    setText("before focus")
                    setOnFocusChangeListener { _, hasFocus -> if (hasFocus) setText("changed on focus") }
                }
                if (index == 2) setOnKeyListener { _, keyCode, event ->
                    if (keyCode == android.view.KeyEvent.KEYCODE_ENTER) {
                        if (event.action == android.view.KeyEvent.ACTION_UP) contentDescription = "search-fired"
                        true
                    } else false
                }
                if (index == 3 && !duplicateInput) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else TextView(this).apply {
                text = "Scroll item $index"; textSize = 18f
                if (index == 15 && intent.getBooleanExtra("legacy_search_scroll_fixture", false)) {
                    setOnClickListener { text = "legacy-scroll-target-clicked" }
                }
                if (index == 5 && File(filesDir, "solopi-duplicate-image-fixture").isFile) text = "Scroll item 1"
                if (classLocatorFixture && index == 3) text = "class-shared"
                if (File(filesDir, "solopi-duplicate-locator-fixture").isFile && (index == 7 || index == 8)) {
                    text = if (File(filesDir, "solopi-whitespace-locator-fixture").isFile)
                        if (index == 7) " Save " else "Save" else if (File(filesDir, "solopi-case-sensitive-fixture").isFile)
                        if (index == 7) "Save" else "save" else "duplicate target"
                    if (File(filesDir, "solopi-empty-desc-fixture").isFile)
                        contentDescription = if (index == 7) "" else "other description"
                    id = if (index == 7) android.R.id.text1 else android.R.id.text2
                    if (index == 7 && File(filesDir, "solopi-disabled-locator-fixture").isFile) isEnabled = false
                    val clicks = intArrayOf(0)
                    setOnClickListener { clicks[0]++; text = "duplicate clicked $index: ${clicks[0]}" }
                    setOnLongClickListener { text = "duplicate long $index"; true }
                }
                if (index == 0) setOnLongClickListener { text = "Long pressed item 0"; true }
                if (index == 1) {
                    val clickCount = intArrayOf(0, -1)
                    contentDescription = "multi-click-fixture"
                    if (File(filesDir, "solopi-delayed-node-fixture").isFile) {
                        postDelayed({ text = "Delayed fixture ready" }, 10_000L)
                    }
                    setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_UP) clickCount[1] = event.x.toInt()
                        false
                    }
                    setOnClickListener { clickCount[0]++; text = "Clicked item 1: ${clickCount[0]} x=${clickCount[1]}" }
                }
                if (index == 5 && !horizontal && !intent.getBooleanExtra("scroll_only", false)) setOnClickListener {
                    startActivity(Intent(this@ScrollFixtureActivity, LiveNavigationNextActivity::class.java))
                }
                if (index == 6 && !horizontal && !intent.getBooleanExtra("scroll_only", false)) setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        startActivity(Intent(this@ScrollFixtureActivity, LiveNavigationNextActivity::class.java))
                    }
                    true
                }
            }
            content.addView(item,
                if (horizontal) LinearLayout.LayoutParams((150 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
                else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (60 * resources.displayMetrics.density).toInt()))
        }
        if (horizontal) {
            val scroll = HorizontalScrollView(this)
            scroll.contentDescription = "scroll-fixture"
            scroll.addView(content)
            setContentView(scroll)
        } else {
            val scroll = ScrollView(this)
            scroll.id = android.R.id.list
            scroll.contentDescription = "scroll-fixture"
            scroll.addView(content)
            setContentView(scroll)
        }
        return
    }
}

/** Arms a single redirect from the launchable test target, for replay preparation tests only. */
class ReplayRedirectSetupActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        check(getSharedPreferences("replay_redirect_fixture", MODE_PRIVATE).edit()
            .putBoolean("redirect_next_launch", true).commit())
        finish()
    }
}
