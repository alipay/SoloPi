package com.alipay.pi.testing

import android.app.Activity
import android.os.Bundle
import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket

/** Test-only network traffic generator, restricted to the emulator host. */
class NetworkTrafficFixtureActivity : Activity() {
    @Volatile private var loadValue = 1L
    private var allocatedMemory: ByteArray? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra("performanceLoad", false)) {
            allocatedMemory = ByteArray(8 * 1024 * 1024) { 1 }
            Thread {
                val end = android.os.SystemClock.elapsedRealtime() + 20_000L
                var value = 1L
                while (android.os.SystemClock.elapsedRealtime() < end) {
                    repeat(100_000) { value = value * 31 + it }
                    loadValue = value
                }
                Log.i("NetworkTrafficFixture", "LOAD_FINISHED")
            }.start()
        }
        val port = intent.getIntExtra("port", -1)
        if (port !in 1..65535) return
        Thread {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress("10.0.2.2", port), 3000)
                socket.soTimeout = 5000
                val buffer = ByteArray(16 * 1024)
                var bytes = 0L
                while (true) {
                    val count = socket.getInputStream().read(buffer)
                    if (count < 0) break
                    bytes += count
                    if (bytes > 16 * 1024 * 1024L) break
                }
                Log.i("NetworkTrafficFixture", "RECEIVED $bytes")
            } catch (_: Exception) { Log.i("NetworkTrafficFixture", "FAILED") }
            finally { try { socket.close() } catch (_: Exception) { } }
        }.start()
    }
}
