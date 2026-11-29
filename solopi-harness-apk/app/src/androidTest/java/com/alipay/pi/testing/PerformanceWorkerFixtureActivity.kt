package com.alipay.pi.testing

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock

/** Runs in a named test-app process for per-process performance sampling. */
class PerformanceWorkerFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val requested = intent.getLongExtra("busy_ms", 0L)
        val duration = if (requested < 0L) 0L else if (requested > 20_000L) 20_000L else requested
        if (duration > 0) {
            Thread {
                val end = SystemClock.elapsedRealtime() + duration
                while (SystemClock.elapsedRealtime() < end) {
                    // Deliberately occupy one test thread until the bounded deadline.
                }
            }.start()
        }
        if (intent.getBooleanExtra("child_cpu", false)) {
            Thread {
                // Give the performance session time to establish its baseline.
                SystemClock.sleep(8_000)
                val child = ProcessBuilder("sh", "-c", "while :; do :; done").start()
                try { SystemClock.sleep(2_000) } finally {
                    child.destroy()
                    child.waitFor()
                }
            }.start()
        }
    }
}
