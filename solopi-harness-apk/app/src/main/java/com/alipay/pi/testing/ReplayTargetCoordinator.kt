package com.alipay.pi.testing

import android.content.Context
import android.os.Process
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import com.alipay.pi.service.accessibility.AccessibilityCoreService
import com.alipay.pi.service.accessibility.PhoneActionSupport
import com.alipay.pi.service.adb.AdbManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Ensure an existing target task is foreground without restarting it. */
class ReplayTargetCoordinator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val adb: AdbManager
) {
    suspend fun prepareExisting(target: String): Boolean {
        if (!PhoneActionSupport.isValidPackageName(target) || target.length > 255) return false
        // Accessibility may still report the previous active window during an activity transition.
        // When local ADB is available, confirm the actual top task before relying on that snapshot.
        if (adb.isLocalConnected) {
            return runHelper(target, verifyOnly = true) || runHelper(target, verifyOnly = false)
        }
        return confirmLaunched(target)
    }

    suspend fun confirmLaunched(target: String): Boolean {
        if (!PhoneActionSupport.isValidPackageName(target) || target.length > 255) return false
        if (adb.isLocalConnected && runHelper(target, verifyOnly = true)) return true
        if (!AccessibilityCoreService.isRunning()) return false
        val observations = ReplayTaskPolicy.StableObservation<Int>()
        repeat(30) {
            val current = activeWindow(target)
            if (observations.observe(current)) return true
            delay(100)
        }
        return false
    }

    private fun activeWindow(target: String): Int? {
        val service = AccessibilityCoreService.instance
        val root = service?.getActiveWindowRoot()
        if (root != null) {
            val (packageName, windowId) = try { root.packageName?.toString() to root.windowId } finally { root.recycle() }
            val windows = runCatching { service.windows }.getOrNull().orEmpty()
            val verified = try {
                windows.any { it.id == windowId && it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            } finally { windows.forEach { it.recycle() } }
            if (packageName == target && verified) return windowId
        }
        return null
    }

    private suspend fun runHelper(target: String, verifyOnly: Boolean): Boolean {
        if (!adb.isLocalConnected) return false
        val path = context.applicationInfo.sourceDir
        // Code security: shell interpolation is limited to a verified APK path and package name.
        if (!Regex("^/data/app/[A-Za-z0-9_+~=.\\-/]+/base\\.apk$").matches(path) || ".." in path ||
            !Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(target)) return false
        val userId = Process.myUid() / 100_000
        val mode = if (verifyOnly) " verify" else ""
        val command = "CLASSPATH='$path' app_process /system/bin com.alipay.pi.testing.ReplayTaskFocusMain '$target' $userId$mode"
        return try {
            val result = withTimeoutOrNull(8_000L) {
                // openLocalHelperStream rejects remote endpoints before any task move.
                val stream = adb.openLocalHelperStream(command)
                val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "replay-task-focus").apply { isDaemon = true } }
                try { withContext(Dispatchers.IO) { executor.submit<String> { stream.source.readUtf8LineStrict(80) }.get(6, TimeUnit.SECONDS) } }
                finally { stream.close(); executor.shutdownNow() }
            }
            if (result != "OK") Log.w("ReplayTarget", "Target task helper did not confirm focus: ${when (result) {
                null -> "timeout"
                "UNAVAILABLE" -> "unavailable"
                else -> "unexpected_output"
            }}")
            result == "OK"
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("ReplayTarget", "Target task helper failed: ${error.javaClass.simpleName}")
            false
        }
    }
}
