package com.alipay.pi.testing

import android.os.Build
import com.alipay.pi.service.adb.AdbManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/** Reads bounded system input configuration over explicitly local ADB; never logs the dump. */
internal object RawTouchCoordinateProbe {
    suspend fun discover(adb: AdbManager, device: RawTouchDeviceDiscovery.Device, width: Int, height: Int, rotation: Int): RawTouchCoordinateMapper? = try {
        withTimeout(5_000L) {
            val stream = adb.openLocalHelperStream("dumpsys input")
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { runCatching { stream.close() } }
                Thread({
                    val result = try {
                        val buffer = StringBuilder()
                        while (buffer.length <= 512 * 1024) {
                            val line = stream.source.readUtf8LineStrict(2048)
                            if (line.startsWith("Input Dispatcher State:")) break
                            buffer.append(line).append('\n')
                        }
                        if (buffer.length > 512 * 1024) null else RawTouchCoordinateMapper.parse(buffer.toString(), device, Build.VERSION.SDK_INT, width, height, rotation)
                    } catch (_: Exception) { null }
                    finally { runCatching { stream.close() } }
                    if (continuation.isActive) continuation.resume(result)
                }, "raw-touch-coordinate-probe").apply { isDaemon = true; start() }
            }
        }
    } catch (_: TimeoutCancellationException) { null } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
}
