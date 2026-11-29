package com.alipay.pi.testing

import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okio.Buffer
import okio.BufferedSource
import kotlin.coroutines.resume

/** Local-only, bounded device discovery. It does not read or persist touch events. */
internal object RawTouchDeviceProbe {
    private const val MAX_BYTES = 256 * 1024L
    private const val TIMEOUT_MS = 5_000L

    suspend fun discover(adb: AdbManager): RawTouchDeviceDiscovery.Result = try {
        withTimeout(TIMEOUT_MS) {
            val stream = adb.openLocalHelperStream("getevent -lp")
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { runCatching { stream.close() } }
                Thread({
                    val result = try {
                        parse(stream.source)
                    } catch (_: Exception) {
                        RawTouchDeviceDiscovery.Result.Unavailable
                    } finally {
                        runCatching { stream.close() }
                    }
                    if (continuation.isActive) continuation.resume(result)
                }, "raw-touch-probe").apply { isDaemon = true; start() }
            }
        }
    } catch (_: TimeoutCancellationException) {
        RawTouchDeviceDiscovery.Result.Unavailable
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        RawTouchDeviceDiscovery.Result.Unavailable
    }

    internal fun parse(source: BufferedSource): RawTouchDeviceDiscovery.Result {
        val buffer = Buffer()
        while (buffer.size <= MAX_BYTES) {
            val count = source.read(buffer, minOf(8192, MAX_BYTES + 1 - buffer.size))
            if (count == -1L) return RawTouchDeviceDiscovery.parse(buffer.readUtf8())
            if (count == 0L) return RawTouchDeviceDiscovery.Result.Unavailable
        }
        return RawTouchDeviceDiscovery.Result.Unavailable
    }
}
