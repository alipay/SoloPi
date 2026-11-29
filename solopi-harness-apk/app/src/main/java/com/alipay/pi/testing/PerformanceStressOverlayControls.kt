package com.alipay.pi.testing

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.alipay.pi.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class PerformanceStressOverlayControls(
    private val context: Context,
    private val controller: PerformanceStressController
) {
    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private val summary = text()
    private val load = Slider(R.string.perf_cpu_load, 0, 100, "%")
    private val workers = Slider(R.string.perf_cpu_workers, 1, controller.limits.maxCpuWorkers, "")
    private val memory = Slider(R.string.perf_memory_usage, 0, controller.limits.maxMemoryMb, " MiB")
    private val duration = Slider(R.string.perf_auto_stop, 1, controller.limits.maxDurationSeconds, " s")
    private val apply = Button(context)
    private val stop = Button(context).apply { setText(R.string.perf_stop_release) }
    private var refreshJob: Job? = null
    private var leaseGeneration: Long? = null
    private var renderedConfig: PerformanceStressConfig? = null
    private var submitted: PerformanceStressConfig? = null
    private var submittedAtMs = 0L

    init {
        duration.value = 300
        view.addView(summary)
        listOf(load, workers, memory, duration).forEach { view.addView(it.view) }
        view.addView(apply)
        view.addView(stop)
        apply.setOnClickListener { applyLoad() }
        stop.setOnClickListener {
            leaseGeneration?.let { generation ->
                runCatching { PerformanceStressService.stop(context, generation) }
                    .onFailure { showError() }
                refresh()
            }
        }
    }

    fun setVisible(visible: Boolean) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
        refreshJob?.cancel()
        refreshJob = if (visible) CoroutineScope(Dispatchers.Main.immediate).launch {
            while (isActive) {
                refresh()
                delay(350)
            }
        } else null
    }

    private fun refresh() {
        val state = controller.state.value
        val lease = PerformanceStressService.gate.current()
        leaseGeneration = lease?.takeIf { it.adjustable && state.active }?.generation
        val config = state.config?.takeIf { state.active }
        if (config != renderedConfig && config != null) {
            load.value = config.cpuPercent
            workers.value = config.cpuWorkers.coerceAtLeast(1)
            memory.value = state.allocatedMemoryMb
            duration.value = config.durationSeconds
        }
        renderedConfig = config
        val now = System.currentTimeMillis()
        if (submitted != null && (submitted == config || now - submittedAtMs >= 5_000 || lease == null)) submitted = null
        val canEdit = lease == null || leaseGeneration?.let { PerformanceStressService.gate.canStart(it) } == true
        val enabled = canEdit && submitted == null
        apply.isEnabled = enabled
        load.bar.isEnabled = enabled
        workers.bar.isEnabled = enabled && load.value > 0
        memory.bar.isEnabled = enabled
        duration.view.visibility = if (state.active) View.GONE else View.VISIBLE
        duration.bar.isEnabled = enabled
        stop.visibility = if (leaseGeneration != null) View.VISIBLE else View.GONE
        stop.isEnabled = leaseGeneration?.let { PerformanceStressService.gate.canStart(it) } == true
        apply.setText(if (state.active) R.string.perf_stress_apply else R.string.perf_start_stress)
        summary.text = when {
            config != null -> {
                val remaining = ((state.endsAtMs ?: now) - now).coerceAtLeast(0)
                listOf(
                    context.getString(R.string.perf_cpu_config, config.cpuWorkers, config.cpuPercent),
                    context.getString(R.string.perf_memory_config, state.allocatedMemoryMb),
                    context.getString(R.string.perf_stress_remaining, (remaining + 999) / 1_000)
                ).joinToString(" · ")
            }
            lease != null -> context.getString(R.string.perf_stress_waiting)
            state.error != null -> context.getString(R.string.perf_stress_start_failed)
            else -> ""
        }
        summary.visibility = if (summary.text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun applyLoad() {
        val config = PerformanceStressConfig(load.value, if (load.value == 0) 0 else workers.value,
            memory.value, duration.value)
        if (controller.validate(config) != null) {
            Toast.makeText(context, R.string.perf_stress_enable_one, Toast.LENGTH_SHORT).show()
            return
        }
        if (config == renderedConfig) return
        try {
            val generation = leaseGeneration
            if (generation == null) PerformanceStressService.start(context, config, adjustable = true)
            else PerformanceStressService.adjust(context, generation, config)
            submitted = config
            submittedAtMs = System.currentTimeMillis()
        } catch (_: Exception) {
            showError()
        }
        refresh()
    }

    private fun showError() {
        Toast.makeText(context, R.string.perf_stress_control_failed, Toast.LENGTH_SHORT).show()
    }

    private fun text() = TextView(context).apply { setTextColor(Color.WHITE); textSize = 13f }

    private inner class Slider(label: Int, private val minimum: Int, maximum: Int, private val unit: String) {
        val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val title = text()
        val bar = SeekBar(context).apply {
            max = maximum - minimum
            contentDescription = context.getString(label)
        }
        var value: Int
            get() = bar.progress + minimum
            set(value) { bar.progress = value - minimum }

        init {
            fun update() { title.text = "${context.getString(label)} $value$unit" }
            view.addView(title)
            view.addView(bar)
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = update()
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            })
            update()
        }
    }
}
