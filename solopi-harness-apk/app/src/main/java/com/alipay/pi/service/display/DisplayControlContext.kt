package com.alipay.pi.service.display

import android.content.Intent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A lazily created secondary display owned by one agent task. */
class DisplayControlContext internal constructor(
    private val createSession: suspend () -> Result<SecondaryDisplaySession>
) : AbstractCoroutineContextElement(Key) {
    constructor(
        manager: SecondaryDisplayManager,
        focusMode: SecondaryDisplayFocusMode = SecondaryDisplayFocusMode.ISOLATED,
    ) : this({ manager.start(focusMode) })

    companion object Key : CoroutineContext.Key<DisplayControlContext>

    private val mutex = Mutex()
    internal val cropObservations = SecondaryCropObservationStore()
    private var session: SecondaryDisplaySession? = null
    private var closed = false

    suspend fun displayId(): Int = mutex.withLock {
        check(!closed) { "Secondary display session is closed" }
        val active = session ?: createSession().getOrThrow().also { session = it }
        check(active.valid) { "Secondary display session is no longer valid" }
        active.displayId
    }

    suspend fun pressKey(keyCode: Int): Boolean = mutex.withLock {
        check(!closed) { "Secondary display session is closed" }
        val active = session ?: error("Secondary display session has not started")
        check(active.valid) { "Secondary display session is no longer valid" }
        active.invalidateFrame()
        active.pressKey(keyCode)
    }

    suspend fun pasteUnseen(targetPackage: String, text: String, verifyDraft: Boolean = false): SecondaryPasteAttempt = mutex.withLock {
        check(!closed) { "Secondary display session is closed" }
        val active = session ?: error("Secondary display session has not started")
        check(active.valid) { "Secondary display session is no longer valid" }
        active.pasteUnseen(targetPackage, text, verifyDraft)
    }

    suspend fun startActivity(intent: Intent): Int = mutex.withLock {
        check(!closed) { "Secondary display session is closed" }
        val active = session ?: error("Secondary display session has not started")
        check(active.valid) { "Secondary display session is no longer valid" }
        active.startActivity(intent)
    }

    internal suspend fun snapshot(): DisplayFrameSnapshot? = mutex.withLock {
        if (closed) null else session?.snapshot()
    }

    internal suspend fun activeDisplayId(): Int? = mutex.withLock {
        session?.takeIf { !closed && it.valid }?.displayId
    }

    internal suspend fun invalidateFrame() = mutex.withLock {
        if (!closed) session?.invalidateFrame()
    }

    internal suspend fun isFrameCurrent(generation: Long): Boolean = mutex.withLock {
        !closed && session?.isFrameCurrent(generation) == true
    }

    internal suspend fun pinTakeoverTask(): Boolean = mutex.withLock {
        !closed && session?.pinTakeoverTask() == true
    }

    internal suspend fun transferTakeoverTask(toUser: Boolean): Int = mutex.withLock {
        if (closed) return@withLock 2
        val active = session ?: return@withLock 2
        cropObservations.invalidate()
        cropObservations.markHistoricalCrop()
        active.transferTakeoverTask(toUser).also { active.invalidateFrame() }
    }

    internal suspend fun forgetTakeoverTask() = mutex.withLock { session?.forgetTakeoverTask(); Unit }

    suspend fun close(): Boolean = mutex.withLock {
        if (!closed) {
            closed = true
            cropObservations.clear()
        }
        val released = session?.release() ?: true
        if (released) session = null
        released
    }
}
