package com.alipay.pi.testing

import androidx.annotation.StringRes
import com.alipay.pi.R
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PerformancePreviewPhase(@StringRes val label: Int) {
    STARTING(R.string.perf_preview_starting),
    OBSERVING(R.string.perf_preview_observing),
    STARTING_RECORDING(R.string.perf_preview_record_starting),
    RECORDING(R.string.perf_preview_recording),
    STOPPING_RECORDING(R.string.perf_preview_record_stopping),
    ENDING(R.string.perf_preview_ending)
}

data class PerformancePreviewState(
    val id: String,
    val targetPackage: String,
    val phase: PerformancePreviewPhase?,
    val sessionId: String? = null,
    @StringRes val error: Int? = null
) {
    val active: Boolean get() = phase != null
    val busy: Boolean get() = active && phase != PerformancePreviewPhase.OBSERVING &&
        phase != PerformancePreviewPhase.RECORDING
}

@Singleton
class PerformancePreviewStatus @Inject constructor() {
    private val mutableState = MutableStateFlow<PerformancePreviewState?>(null)
    val state = mutableState.asStateFlow()

    internal fun update(value: PerformancePreviewState?) {
        mutableState.value = value
    }
}
