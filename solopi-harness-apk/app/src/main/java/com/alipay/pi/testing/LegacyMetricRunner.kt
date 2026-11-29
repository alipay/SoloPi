package com.alipay.pi.testing

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal suspend fun runLegacyMetricSampling(
    metrics: Set<String>,
    schedule: LegacyMetricSchedule,
    nowMs: () -> Long,
    tickMs: Long = LegacyMetricSchedule.TICK_MS,
    sample: suspend (String) -> Unit
): Unit = coroutineScope {
    require(tickMs > 0)
    try {
        delay(tickMs)
        while (currentCoroutineContext().isActive) {
            for (metric in metrics) {
                val started = nowMs()
                if (schedule.tryStart(metric, started)) {
                    launch {
                        try {
                            sample(metric)
                        } finally {
                            schedule.finish(metric, (nowMs() - started).coerceAtLeast(0))
                        }
                    }
                }
            }
            delay(tickMs)
        }
    } finally {
        schedule.stop()
    }
}
