package com.alipay.pi.service.display

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import com.alipay.pi.service.adb.AdbManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

internal data class DisplayFrameSnapshot(val bitmap: Bitmap, val timestampNanos: Long, val generation: Long)

enum class SecondaryPasteResult { UNAVAILABLE, SUBMITTED, UNCERTAIN }
data class SecondaryPasteAttempt(
    val result: SecondaryPasteResult,
    val startedAtNanos: Long? = null,
    val draftVerified: Boolean = false,
)

internal fun parseSecondaryPasteAttempt(values: LongArray?): SecondaryPasteAttempt = when {
    values == null || values.size != 2 -> SecondaryPasteAttempt(SecondaryPasteResult.UNCERTAIN)
    values[0] == 0L && values[1] == 0L -> SecondaryPasteAttempt(SecondaryPasteResult.UNAVAILABLE)
    values[0] == 1L && values[1] > 0L -> SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, values[1])
    values[0] == 3L && values[1] > 0L -> SecondaryPasteAttempt(SecondaryPasteResult.SUBMITTED, values[1], draftVerified = true)
    else -> SecondaryPasteAttempt(SecondaryPasteResult.UNCERTAIN)
}

class SecondaryDisplaySession internal constructor(
    val displayId: Int,
    private val isAlive: () -> Boolean,
    private val key: suspend (Int) -> Boolean,
    private val start: suspend (Intent) -> Int,
    private val close: suspend () -> Unit,
    private val snapshot: suspend () -> DisplayFrameSnapshot? = { null },
    private val invalidate: () -> Unit = {},
    private val isCurrent: (Long) -> Boolean = { false },
    private val paste: suspend (String, String, Boolean) -> SecondaryPasteAttempt =
        { _, _, _ -> SecondaryPasteAttempt(SecondaryPasteResult.UNAVAILABLE) },
    private val fixtureTask: suspend () -> Int = { -2 },
    private val fixtureKey: suspend (Int, Int) -> Boolean = { _, _ -> false },
    private val focusFixture: suspend () -> Boolean = { false },
    private val confirmRelease: suspend () -> Boolean = { true },
    private val taskRestoreStatus: () -> String = { "unknown" },
    private val pinTakeover: suspend () -> Boolean = { false },
    private val transferTakeover: suspend (Boolean) -> Int = { 0 },
    private val forgetTakeover: suspend () -> Unit = {},
) {
    private val released = AtomicBoolean(false)
    private val releaseMutex = Mutex()
    private var closeStarted = false
    private var cleanupConfirmed = false
    val valid: Boolean get() = !released.get() && isAlive()
    fun taskRestorationStatus(): String = taskRestoreStatus()
    suspend fun pressKey(keyCode: Int): Boolean = valid && key(keyCode)
    suspend fun pasteUnseen(targetPackage: String, text: String, verifyDraft: Boolean = false): SecondaryPasteAttempt =
        if (valid) paste(targetPackage, text, verifyDraft) else SecondaryPasteAttempt(SecondaryPasteResult.UNAVAILABLE)
    /** 0: started, 1: package in use, 2: ambiguous target, 3: unavailable or failed. */
    suspend fun startActivity(intent: Intent): Int = if (valid) start(intent) else 3
    /** Fixed debug fixture task: -1 absent, -2 uncertain, otherwise task ID. */
    suspend fun fixtureTaskId(): Int = if (valid) fixtureTask() else -2
    suspend fun fixtureKey(taskId: Int, keyCode: Int): Boolean = valid && fixtureKey.invoke(taskId, keyCode)
    internal suspend fun focusFixtureTask(): Boolean = valid && focusFixture()
    internal suspend fun snapshot(): DisplayFrameSnapshot? = if (valid) snapshot.invoke() else null
    internal fun invalidateFrame() { if (valid) invalidate() }
    internal fun isFrameCurrent(generation: Long): Boolean = valid && isCurrent(generation)
    internal suspend fun pinTakeoverTask(): Boolean = valid && pinTakeover()
    internal suspend fun transferTakeoverTask(toUser: Boolean): Int = if (valid) transferTakeover(toUser) else 2
    internal suspend fun forgetTakeoverTask() = forgetTakeover()
    /** The display is unusable immediately; false retains ownership for a later cleanup retry. */
    suspend fun release(): Boolean = withContext(kotlinx.coroutines.NonCancellable) {
        releaseMutex.withLock {
            released.set(true)
            if (cleanupConfirmed) return@withLock true
            if (!closeStarted) {
                try { close(); closeStarted = true } catch (_: Exception) { return@withLock false }
            }
            cleanupConfirmed = try { confirmRelease() } catch (_: Exception) { false }
            cleanupConfirmed
        }
    }
}

@Singleton
class SecondaryDisplayManager internal constructor(
    private val context: Context,
    private val adb: AdbManager,
    private val afterCreate: (Int) -> Unit,
) {
    @Inject constructor(@ApplicationContext context: Context, adb: AdbManager) : this(context, adb, {})
    private val exclusive = Mutex()
    private data class PendingRelease(val owner: Any?, val session: SecondaryDisplaySession)
    @Volatile private var pendingRelease: PendingRelease? = null
    private val frameLock = Any()
    private val _previewFrame = MutableStateFlow<Bitmap?>(null)
    val previewFrame = _previewFrame.asStateFlow()
    private val _displayPreviewFrame = MutableStateFlow<Pair<Int, Bitmap>?>(null)
    internal val displayPreviewFrame = _displayPreviewFrame.asStateFlow()
    private var previewEnabled = false
    private var frameSession = 0L

    fun setPreviewEnabled(enabled: Boolean) {
        synchronized(frameLock) {
            previewEnabled = enabled
            if (!enabled) clearPreviewFrame()
        }
    }

    private fun beginFrames(): Long = synchronized(frameLock) {
        frameSession++
        clearPreviewFrame()
        frameSession
    }

    private fun endFrames(session: Long) = synchronized(frameLock) {
        if (frameSession == session) {
            frameSession++
            clearPreviewFrame()
        }
    }

    private fun clearPreviewFrame() {
        _displayPreviewFrame.value = null
        _previewFrame.value = null
    }

    suspend fun start(focusMode: SecondaryDisplayFocusMode = SecondaryDisplayFocusMode.ISOLATED): Result<SecondaryDisplaySession> =
        startInternal(focusMode, null)

    internal suspend fun startForOwner(owner: Any): Result<SecondaryDisplaySession> =
        startInternal(SecondaryDisplayFocusMode.ISOLATED, owner)

    internal suspend fun cleanupPendingForOwner(owner: Any): Boolean {
        val pending = pendingRelease ?: return true
        return if (pending.owner === owner) pending.session.release() else true
    }

    private suspend fun startInternal(focusMode: SecondaryDisplayFocusMode, owner: Any?): Result<SecondaryDisplaySession> {
        pendingRelease?.let {
            if (!it.session.release()) return Result.failure(IllegalStateException("Secondary display cleanup is unconfirmed"))
        }
        if (!exclusive.tryLock()) return Result.failure(IllegalStateException("Secondary display is already in use"))
        var helper: IDisplayHelper? = null
        var reader: ImageReader? = null
        var thread: HandlerThread? = null
        var stream: com.flyfishxu.kadb.stream.AdbStream? = null
        val displayName = "solopi-agent-${UUID.randomUUID()}"
        var creationAttempted = false
        var createdDisplayId: Int? = null
        val session = beginFrames()
        try {
            check(Build.VERSION.SDK_INT >= 34) { "Secondary display requires Android 14 or later" }
            val nonce = DisplayHandoff.issue()
            val apk = context.applicationInfo.sourceDir
            val pkg = context.packageName
            val cert = certificate() ?: error("Unable to verify application signature")
            val command = "read n; (echo \"\$n\" | CLASSPATH=${quote(apk)} setsid app_process /system/bin " +
                "--nice-name=${quote("$pkg:display-helper")} com.alipay.pi.service.display.DisplayHelperMain " +
                "${quote(pkg)} ${Process.myUid()} ${quote(cert)} >/dev/null 2>&1 &); read _"
            stream = adb.openLocalHelperStream(command)
            withContext(Dispatchers.IO) { stream.sink.writeUtf8("$nonce\n").flush() }
            repeat(100) {
                if (helper == null) {
                    helper = DisplayHandoff.current()
                    if (helper == null) delay(100)
                }
            }
            val connected = helper ?: error("Display helper did not connect")
            val displays = context.getSystemService(DisplayManager::class.java)
            @Suppress("DEPRECATION") val metrics = DisplayMetrics().also { displays.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it) }
            val imageReader = ImageReader.newInstance(metrics.widthPixels, metrics.heightPixels, PixelFormat.RGBA_8888, 2)
            reader = imageReader
            val imageThread = HandlerThread("secondary-display-frames").apply { start() }
            thread = imageThread
            val token = Binder()
            val id = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                creationAttempted = true
                val result = connected.createDisplay(imageReader.surface, metrics.widthPixels, metrics.heightPixels, metrics.densityDpi,
                    token, focusMode == SecondaryDisplayFocusMode.ALLOW_TOP_FOCUS, displayName)
                afterCreate(result)
                createdDisplayId = result
                result
            }
            check(awaitSecondaryDisplayRegistration(id) {
                connected.asBinder().isBinderAlive && displays.getDisplay(id)?.name == displayName
            }) { "Secondary display registration unavailable" }
            withContext(Dispatchers.IO) { stream.close() }
            stream = null
            val frameHandler = Handler(imageThread.looper)
            var lastFrameAt = 0L
            var scheduled = false
            var fullFrame: Bitmap? = null
            var lastImageTimestamp = 0L
            val frameBarrier = FrameInvalidationBarrier(System.nanoTime(), System::nanoTime) { update ->
                frameHandler.post { update() }
            }
            val frameGeneration = AtomicLong()
            val render = Runnable {
                scheduled = false
                val image = runCatching { imageReader.acquireLatestImage() }.getOrNull() ?: return@Runnable
                try {
                    val active = synchronized(frameLock) { frameSession == session }
                    if (active) {
                        lastFrameAt = SystemClock.uptimeMillis()
                        val rotation = displays.getDisplay(id)?.rotation ?: 0
                        val bitmap = runCatching {
                            val plane = image.planes[0]
                            val strideWidth = plane.rowStride / plane.pixelStride
                            var source = fullFrame
                            if (source == null || source.width != strideWidth) {
                                source?.recycle()
                                source = Bitmap.createBitmap(strideWidth, metrics.heightPixels, Bitmap.Config.ARGB_8888)
                                fullFrame = source
                            }
                            source.copyPixelsFromBuffer(plane.buffer.rewind())
                            lastImageTimestamp = image.timestamp
                            frameGeneration.incrementAndGet()
                            if (synchronized(frameLock) { previewEnabled }) renderPreview(source, metrics.widthPixels, metrics.heightPixels, rotation) else null
                        }.getOrNull()
                        if (bitmap != null) synchronized(frameLock) {
                            if (previewEnabled && frameSession == session) {
                                _displayPreviewFrame.value = id to bitmap
                                _previewFrame.value = bitmap
                            } else bitmap.recycle()
                        }
                    }
                } finally { image.close() }
            }
            val schedule = {
                if (!scheduled) {
                    scheduled = true
                    frameHandler.postDelayed(render, (lastFrameAt + 200L - SystemClock.uptimeMillis()).coerceAtLeast(0))
                }
            }
            imageReader.setOnImageAvailableListener({ schedule() }, frameHandler)
            frameHandler.post { schedule() }
            lateinit var displaySession: SecondaryDisplaySession
            val managerUnlocked = AtomicBoolean(false)
            val taskRestore = AtomicReference("unknown")
            displaySession = SecondaryDisplaySession(id,
                { connected.asBinder().isBinderAlive && displays.getDisplay(id) != null },
                { keyCode -> withContext(Dispatchers.IO) { runCatching { connected.pressKey(id, keyCode) }.getOrDefault(false) } },
                { intent -> withContext(Dispatchers.IO) { runCatching { connected.startActivity(id, intent) }.getOrDefault(3) } },
                {
                    pendingRelease = PendingRelease(owner, displaySession)
                    endFrames(session)
                    try {
                        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                            runCatching {
                                connected.releaseDisplay(id)
                                taskRestore.set(when (connected.taskRestoreStatus()) {
                                    0 -> "no_tracked_tasks"
                                    1 -> "restored"
                                    2 -> "unconfirmed"
                                    else -> "unknown"
                                })
                            }
                            runCatching { connected.shutdown() }
                        }
                    } finally {
                        imageReader.setOnImageAvailableListener(null, null)
                        frameHandler.removeCallbacks(render)
                        frameHandler.post {
                            fullFrame?.recycle()
                            fullFrame = null
                            imageReader.close()
                        }
                        imageThread.quitSafely()
                        DisplayHandoff.clear()
                    }
                },
                {
                    suspendCancellableCoroutine { continuation ->
                        val posted = frameHandler.post {
                            val active = synchronized(frameLock) { frameSession == session }
                            val frame = if (active && frameBarrier.accepts(lastImageTimestamp) && fullFrame != null) runCatching {
                                val rotation = displays.getDisplay(id)?.rotation ?: 0
                                val bitmap = renderOriginal(requireNotNull(fullFrame), metrics.widthPixels, metrics.heightPixels, rotation)
                                DisplayFrameSnapshot(bitmap, lastImageTimestamp, frameGeneration.get())
                            }.getOrNull() else null
                            if (continuation.isActive) continuation.resume(frame) { frame?.bitmap?.recycle() }
                            else frame?.bitmap?.recycle()
                        }
                        if (!posted && continuation.isActive) continuation.resume(null)
                    }
                },
                { frameBarrier.invalidate() },
                { generation -> synchronized(frameLock) { frameSession == session } && generation == frameGeneration.get() },
                { pkg, text, verifyDraft -> withContext(Dispatchers.IO) {
                    try {
                        parseSecondaryPasteAttempt(connected.pasteText(id, pkg, text, verifyDraft))
                    } catch (_: Exception) { SecondaryPasteAttempt(SecondaryPasteResult.UNCERTAIN) }
                } },
                { withContext(Dispatchers.IO) { runCatching { connected.fixtureTaskId(id) }.getOrDefault(-2) } },
                { taskId, keyCode -> withContext(Dispatchers.IO) { runCatching { connected.fixtureKey(id, taskId, keyCode) }.getOrDefault(false) } },
                { withContext(Dispatchers.IO) { runCatching { connected.focusFixtureTask(id) }.getOrDefault(false) } },
                confirmRelease = {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        // Code security: retain exclusive ownership until the system removes this display.
                        if (runCatching { displays.getDisplay(id) != null }.getOrDefault(true)) {
                            runCatching { connected.releaseDisplay(id) }
                            runCatching { connected.shutdown() }
                        }
                        var gone = false
                        repeat(20) {
                            if (!gone) {
                                gone = runCatching { displays.getDisplay(id) == null }.getOrDefault(false)
                                if (!gone) delay(50)
                            }
                        }
                        if (gone && managerUnlocked.compareAndSet(false, true)) {
                            if (pendingRelease?.session === displaySession) pendingRelease = null
                            exclusive.unlock()
                        }
                        gone
                    }
                }, taskRestoreStatus = { taskRestore.get() },
                pinTakeover = { withContext(Dispatchers.IO) { runCatching { connected.pinTakeoverTask(id) }.getOrDefault(false) } },
                transferTakeover = { toUser -> withContext(Dispatchers.IO) {
                    runCatching { connected.transferTakeoverTask(id, toUser) }.getOrDefault(2)
                } },
                forgetTakeover = { withContext(Dispatchers.IO) { runCatching { connected.forgetTakeoverTask(id) }; Unit } },
            )
            return Result.success(displaySession)
        } catch (t: Throwable) {
            endFrames(session)
            val cleanupConfirmed = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                if (!creationAttempted) {
                    runCatching { helper?.shutdown() }
                    runCatching { stream?.close() }
                    runCatching { reader?.close() }
                    thread?.quitSafely()
                    DisplayHandoff.clear()
                    exclusive.unlock()
                    true
                } else {
                    val connected = requireNotNull(helper)
                    lateinit var cleanup: SecondaryDisplaySession
                    val unlocked = AtomicBoolean(false)
                    cleanup = SecondaryDisplaySession(-1, { false }, { false }, { 3 }, {
                        pendingRelease = PendingRelease(owner, cleanup)
                        runCatching { stream?.close() }
                        runCatching { reader?.close() }
                        thread?.quitSafely()
                        DisplayHandoff.clear()
                    }, confirmRelease = {
                        // Code security: do not release the lock until creation has stopped and this display is absent.
                        val gone = confirmFailedDisplayCleanup(
                            release = { connected.releaseOwnedDisplay(); true },
                            shutdown = { connected.shutdown() },
                            helperDead = { !connected.asBinder().isBinderAlive },
                            absent = {
                                val displays = context.getSystemService(DisplayManager::class.java)
                                val ids = displays.displays
                                ids.none { it.name == displayName || it.displayId == createdDisplayId }
                            }
                        )
                        if (gone && unlocked.compareAndSet(false, true)) {
                            if (pendingRelease?.session === cleanup) pendingRelease = null
                            exclusive.unlock()
                        }
                        gone
                    })
                    cleanup.release()
                }
            }
            if (t is kotlinx.coroutines.CancellationException) throw t
            return Result.failure(if (cleanupConfirmed) t else IllegalStateException("Secondary display cleanup is unconfirmed", t))
        }
    }

    private fun renderPreview(full: Bitmap, width: Int, height: Int, rotation: Int): Bitmap {
        val geometry = PreviewFrameGeometry(width, height, rotation)
        val (previewWidth, previewHeight) = geometry.size(320)
        val result = Bitmap.createBitmap(previewWidth, previewHeight, Bitmap.Config.ARGB_8888)
        Canvas(result).apply {
            scale(previewWidth.toFloat() / geometry.rotatedWidth, previewHeight.toFloat() / geometry.rotatedHeight)
            when (rotation) {
                1 -> { translate(0f, width.toFloat()); rotate(-90f) }
                2 -> { translate(width.toFloat(), height.toFloat()); rotate(180f) }
                3 -> { translate(height.toFloat(), 0f); rotate(90f) }
            }
            val content = Rect(0, 0, width, height)
            drawBitmap(full, content, content, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return result
    }

    private fun renderOriginal(full: Bitmap, width: Int, height: Int, rotation: Int): Bitmap {
        val geometry = PreviewFrameGeometry(width, height, rotation)
        val result = Bitmap.createBitmap(geometry.rotatedWidth, geometry.rotatedHeight, Bitmap.Config.ARGB_8888)
        Canvas(result).apply {
            when (rotation) {
                1 -> { translate(0f, width.toFloat()); rotate(-90f) }
                2 -> { translate(width.toFloat(), height.toFloat()); rotate(180f) }
                3 -> { translate(height.toFloat(), 0f); rotate(90f) }
            }
            val content = Rect(0, 0, width, height)
            drawBitmap(full, content, content, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun certificate(): String? = runCatching {
        val certs = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners ?: return null
        certs.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) } }
            .sorted().joinToString(",")
    }.getOrNull()

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}

/** The helper and the app can observe the same display registration at different times. */
internal suspend fun awaitSecondaryDisplayRegistration(displayId: Int, isRegistered: () -> Boolean): Boolean {
    if (displayId <= Display.DEFAULT_DISPLAY) return false
    return withTimeoutOrNull(1_500L) {
        while (!isRegistered()) delay(50)
        true
    } ?: false
}

/** A failed create may have completed remotely; unknown ownership or enumeration keeps the lock. */
internal suspend fun confirmFailedDisplayCleanup(
    release: () -> Boolean,
    shutdown: () -> Unit,
    helperDead: () -> Boolean,
    absent: () -> Boolean,
): Boolean {
    val released = runCatching(release).getOrDefault(false)
    runCatching(shutdown)
    if (!released && !runCatching(helperDead).getOrDefault(false)) return false
    repeat(20) {
        if (runCatching(absent).getOrDefault(false)) return true
        delay(50)
    }
    return false
}
