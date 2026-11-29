package com.alipay.pi.testing

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Button
import com.alipay.pi.R
import com.alipay.pi.data.model.deviceUsedMemoryMb

internal class PerformanceOverlay(
    private val context: Context,
    private val deviceScope: Boolean = false,
    private val onReset: ((String) -> Unit)? = null
) {
    private val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: LinearLayout? = null
    private var content: TextView? = null
    private var networkReset: TextView? = null
    private var batteryReset: TextView? = null
    private var status: TextView? = null
    private var primary: Button? = null
    private var endPreview: Button? = null
    private var previewLabel: String? = null
    private var previewAction: Pair<Int, () -> Unit>? = null
    private var endPreviewAction: (() -> Unit)? = null
    private var stressController: PerformanceStressController? = null
    private var stressControls: PerformanceStressOverlayControls? = null
    private val liveStats = PerformanceLiveResetStats()
    private val metricSnapshots = mutableMapOf<String, PerformanceCollector.Snapshot>()
    private var snapshot: PerformanceCollector.Snapshot? = null
    private var useMetricSnapshots = false
    private var response: ResponseTimeEventDraft? = null
    private var lastItems: Set<String> = emptySet()

    fun attachStressControls(controller: PerformanceStressController) {
        stressController = controller
    }

    fun setPreviewControls(label: String, action: Pair<Int, () -> Unit>?, onEndPreview: (() -> Unit)?) {
        previewLabel = label
        previewAction = action
        endPreviewAction = onEndPreview
        renderControls()
    }

    fun clearSamples(items: Set<String>) {
        liveStats.reset("Battery")
        liveStats.reset("Network")
        snapshot = null
        metricSnapshots.clear()
        useMetricSnapshots = false
        response = null
        render(items)
    }

    fun show() {
        if (view != null) return
        check(Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)) {
            "Overlay permission is required"
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 12, 20, 12)
            background = GradientDrawable().apply { setColor(Color.argb(230, 30, 34, 37)); cornerRadius = 12f }
        }
        val close = TextView(context).apply {
            text = context.getString(R.string.perf_overlay_close)
            setTextColor(Color.WHITE)
            gravity = Gravity.END
            setOnClickListener { dismiss() }
        }
        val handle = TextView(context).apply {
            text = context.getString(R.string.perf_overlay_drag)
            setTextColor(Color.WHITE)
            setPadding(0, 8, 24, 8)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(handle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(close)
        }
        val metrics = TextView(context).apply { setTextColor(Color.WHITE); textSize = 13f }
        val stress = stressController?.let { PerformanceStressOverlayControls(context, it) }
        stressControls = stress
        val metricsScroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (resources.displayMetrics.heightPixels / 2).coerceAtLeast(1)
                val mode = View.MeasureSpec.getMode(heightMeasureSpec)
                val available = View.MeasureSpec.getSize(heightMeasureSpec)
                val height = if (mode == View.MeasureSpec.UNSPECIFIED) limit else minOf(limit, available)
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST))
            }
        }.apply {
            if (stress == null) addView(metrics) else addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(metrics)
                addView(stress.view)
            })
            isVerticalScrollBarEnabled = true
        }
        root.addView(header)
        if (previewLabel != null) {
            status = TextView(context).apply {
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 2
            }.also(root::addView)
            root.addView(LinearLayout(context).apply {
                primary = Button(context).apply { setAllCaps(false) }
                endPreview = Button(context).apply { setAllCaps(false); setText(R.string.perf_preview_end) }
                addView(primary, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(endPreview, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
        if (stress != null) {
            root.addView(Button(context).apply {
                setAllCaps(false)
                setText(R.string.perf_stress)
                setOnClickListener {
                    val showStress = stress.view.visibility != View.VISIBLE
                    stress.setVisible(showStress)
                    metrics.visibility = if (showStress) View.GONE else View.VISIBLE
                    metricsScroll.scrollTo(0, 0)
                    setText(if (showStress) R.string.perf_preview_metrics else R.string.perf_stress)
                }
            })
        }
        if (onReset != null) {
            fun resetButton(label: Int, metric: String) = TextView(context).apply {
                text = context.getString(label)
                setTextColor(Color.WHITE)
                setPadding(12, 12, 12, 12)
                visibility = View.GONE
                setOnClickListener { onReset.invoke(metric) }
            }
            networkReset = resetButton(R.string.perf_reset_network, "Network")
            batteryReset = resetButton(R.string.perf_reset_battery, "Battery")
            root.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(networkReset)
                addView(batteryReset)
            })
        }
        root.addView(metricsScroll)
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val params = WindowManager.LayoutParams(
            if (stress == null) WindowManager.LayoutParams.WRAP_CONTENT
            else context.resources.displayMetrics.let { (it.density * 320).toInt().coerceAtMost(it.widthPixels) },
            WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.RIGHT; y = 120 }
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = params.x; startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (view !== root) return@setOnTouchListener false
                    val display = context.resources.displayMetrics
                    params.x = (startX - (event.rawX - downX).toInt()).coerceIn(0, (display.widthPixels - root.width).coerceAtLeast(0))
                    params.y = (startY + (event.rawY - downY).toInt()).coerceIn(0, (display.heightPixels - root.height).coerceAtLeast(0))
                    manager.updateViewLayout(root, params)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
        manager.addView(root, params)
        view = root
        content = metrics
        renderControls()
        if (lastItems.isNotEmpty()) render(lastItems)
    }

    private fun renderControls() {
        status?.text = previewLabel
        status?.visibility = if (previewLabel == null) View.GONE else View.VISIBLE
        primary?.apply {
            val action = previewAction
            visibility = if (action == null) View.GONE else View.VISIBLE
            if (action != null) setText(action.first)
            setOnClickListener { action?.second?.invoke() }
        }
        endPreview?.apply {
            visibility = if (endPreviewAction == null) View.GONE else View.VISIBLE
            setOnClickListener { endPreviewAction?.invoke() }
        }
    }

    fun update(snapshot: PerformanceCollector.Snapshot, items: Set<String>) {
        this.snapshot = snapshot
        liveStats.update(snapshot, items)
        useMetricSnapshots = false
        render(items)
    }

    fun updateMetric(metric: String, snapshot: PerformanceCollector.Snapshot, items: Set<String>) {
        metricSnapshots[metric] = snapshot
        liveStats.update(snapshot, setOf(metric))
        useMetricSnapshots = true
        render(items)
    }

    fun updateResponse(event: ResponseTimeEventDraft?, items: Set<String>, perMetric: Boolean) {
        if (event != null) response = event
        useMetricSnapshots = perMetric
        render(items)
    }

    private fun render(items: Set<String>) {
        lastItems = items.toSet()
        networkReset?.visibility = if ("Network" in items) View.VISIBLE else View.GONE
        batteryReset?.visibility = if ("Battery" in items) View.VISIBLE else View.GONE
        fun sample(metric: String) = if (useMetricSnapshots) metricSnapshots[metric] else snapshot
        val lines = mutableListOf<String>()
        fun add(metric: String, text: String) {
            val time = sample(metric)?.timestampMs
            val suffix = if (useMetricSnapshots && time != null) " (${java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(time))})" else ""
            lines += text + suffix
        }
        val cpu = sample("CPU")
        val memory = sample("Memory")
        val fps = sample("FPS")
        val network = sample("Network")
        val battery = sample("Battery")
        val temperature = sample("Temperature")
        val status = sample("Status")
        snapshot?.processes?.singleOrNull { it.foreground }?.let {
            lines += context.getString(R.string.perf_preview_foreground_process, it.name, it.pid)
        }
        fun formatted(value: Float?, unit: String): String = value?.takeIf(Float::isFinite)?.let { "%.1f %s".format(it, unit) } ?: "--"
        if ("CPU" in items) {
            val foreground = cpu?.processes?.singleOrNull { it.foreground }
            val value = if (foreground == null) cpu?.appCpuPercent else foreground.cpuPercent
            if (!deviceScope) add("CPU", "${context.getString(R.string.perf_cpu_per_core)}: ${formatted(value, "%")}")
            if (foreground != null) add("CPU", "${context.getString(R.string.perf_cpu_device_share)}: ${formatted(foreground.cpuDeviceSharePercent, "%")}")
            add("CPU", "${context.getString(R.string.perf_overlay_device_cpu)}: ${formatted(cpu?.totalCpuPercent, "%")}")
        }
        if ("Memory" in items) {
            val foreground = memory?.processes?.singleOrNull { it.foreground }
            val pss = if (foreground == null) memory?.appPssMb else foreground.pssMb
            val dirty = if (foreground == null) memory?.appPrivateDirtyMb else foreground.privateDirtyMb
            if (!deviceScope) {
                add("Memory", "PSS: ${formatted(pss, "MB")}")
                add("Memory", "Private Dirty: ${formatted(dirty, "MB")}")
            }
            val used = deviceUsedMemoryMb(memory?.totalMemMb, memory?.availMemMb)
            add("Memory", "${context.getString(R.string.perf_device_used_memory)}: ${used?.let { "$it MB" } ?: "--"}")
        }
        if ("FPS" in items) {
            add("FPS", "${context.getString(R.string.perf_window_fps)}: ${fps?.fps ?: "--"}")
            add("FPS", context.getString(R.string.perf_preview_frame_details,
                fps?.windowJankyFrames?.toString() ?: "--",
                fps?.windowMaxFrameMs?.let { "%.1f".format(it) } ?: "--",
                fps?.windowJankPercent?.let { "%.1f".format(it) } ?: "--"))
            if (fps?.fps != null || fps?.windowJankyFrames != null || fps?.windowMaxFrameMs != null) lines += fps?.frameSampledAtMs?.let {
                context.getString(R.string.perf_frame_sampled, java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(it)))
            } ?: context.getString(R.string.perf_frame_time_unknown)
        }
        if ("Network" in items) {
            add("Network", "${context.getString(R.string.perf_device_network_speed)}: ${network?.rxSpeedKbS?.let { "%.1f".format(it) } ?: "--"} / ${network?.txSpeedKbS?.let { "%.1f".format(it) } ?: "--"} KB/s")
            if (!deviceScope) add("Network", context.getString(R.string.perf_preview_uid_rate,
                formatted(network?.appUidRxSpeedKbS, "KB/s"), formatted(network?.appUidTxSpeedKbS, "KB/s")))
            fun megabytes(value: Long?) = value?.let { "%.2f MB".format(it / 1048576.0) } ?: "--"
            add("Network", "${context.getString(R.string.perf_reset_device_total)}: ${megabytes(liveStats.deviceRxBytes)} / ${megabytes(liveStats.deviceTxBytes)}")
            if (!deviceScope) add("Network", "${context.getString(R.string.perf_reset_app_total)}: ${megabytes(liveStats.appRxBytes)} / ${megabytes(liveStats.appTxBytes)}")
            lines += context.getString(R.string.perf_reset_traffic_note)
            if (network?.appUidTrafficPartial == true) lines += context.getString(R.string.perf_app_traffic_partial)
            val wlan = network?.processes?.singleOrNull { it.foreground }
                ?: network?.processes?.singleOrNull { !it.name.contains(':') }
            if (wlan != null && (wlan.wlanNamespaceRxKb != null || wlan.wlanNamespaceTxKb != null)) {
                val totals = liveStats.wlanKb(wlan)
                fun amount(value: Float?) = value?.let { "%.1f".format(it) } ?: "--"
                add("Network", context.getString(R.string.perf_wlan_namespace_scope))
                add("Network", context.getString(R.string.perf_wlan_namespace_values,
                    amount(totals.first), amount(totals.second), amount(wlan.wlanNamespaceRxKbS), amount(wlan.wlanNamespaceTxKbS)))
            }
        }
        if ("Battery" in items) {
            add("Battery", "${context.getString(R.string.perf_overlay_battery_current)}: ${formatted(battery?.batteryCurrentMa, "mA")}")
            add("Battery", "${context.getString(R.string.perf_battery_power_system)}: ${formatted(battery?.batteryPowerMw, "mW")}")
            add("Battery", "${context.getString(R.string.perf_battery_voltage_history)}: ${battery?.batteryVoltageMv?.let { "$it mV" } ?: "--"}")
            add("Battery", "${context.getString(R.string.perf_reset_current_average)}: ${liveStats.averageCurrentMa?.let { "%.1f mA".format(-it) } ?: "--"}")
            add("Battery", "${context.getString(R.string.perf_reset_power_average)}: ${liveStats.averagePowerMw?.let { "%.1f mW".format(-it) } ?: "--"}")
        }
        if ("Temperature" in items) {
            add("Temperature", "${context.getString(R.string.perf_metric_cpu_temperature)}: ${formatted(temperature?.cpuTemperatureC, "°C")}")
            add("Temperature", "${context.getString(R.string.test_chart_battery_temperature)}: ${formatted(temperature?.batteryTemperatureC, "°C")}")
        }
        if ("Status" in items) {
            val foreground = status?.processes?.singleOrNull { it.foreground }
            val vmSize = if (foreground == null) status?.processVmSizeMb else foreground.vmSizeMb
            val vmRss = if (foreground == null) status?.processVmRssMb else foreground.vmRssMb
            val threads = if (foreground == null) status?.processThreadCount else foreground.threadCount
            add("Status", "VmSize: ${formatted(vmSize, "MB")}")
            add("Status", "VmRSS: ${formatted(vmRss, "MB")}")
            add("Status", "${context.getString(R.string.perf_threads)}: ${threads ?: "--"}")
        }
        if ("Response" in items) lines += response?.let {
            context.getString(R.string.perf_overlay_response_values, it.responseTimeMs, it.refreshTimeMs)
        } ?: context.getString(R.string.perf_overlay_response_unavailable)
        content?.text = lines.joinToString("\n")
    }

    fun reset(metric: String) {
        liveStats.reset(metric)
        render(lastItems)
    }

    private fun dismiss() {
        stressControls?.setVisible(false)
        stressControls = null
        view?.let { runCatching { manager.removeView(it) } }
        view = null
        content = null
        networkReset = null
        batteryReset = null
        status = null
        primary = null
        endPreview = null
    }

    fun hide() {
        dismiss()
        metricSnapshots.clear()
        snapshot = null
        response = null
        useMetricSnapshots = false
        lastItems = emptySet()
    }
}
