package com.alipay.pi.service.notification

/** Tracks revisions and the one notification being verified on an owned display. */
internal class SecondaryWechatNotificationTracker(private val maxEvents: Int = 256) {
    init { require(maxEvents > 0) }

    private data class Event(val key: String, val postedAt: Long, val textHash: String)
    private enum class ReadState { READING, REMOVED_BY_APP, VERIFIED_AFTER_REMOVAL }
    private data class OwnedRead(val signal: SecondaryWechatSignal, val startedAt: Long, var state: ReadState)
    private var generation = 0L
    private var revision = 0L
    private var connected = false
    private val current = mutableMapOf<String, SecondaryWechatSignal>()
    private val seen = mutableSetOf<Event>()
    private var ownedRead: OwnedRead? = null

    @Synchronized fun connect(): Long {
        check(generation < Long.MAX_VALUE) { "Notification connection counter exhausted" }
        generation++
        revision = 0
        connected = true
        current.clear()
        seen.clear()
        ownedRead = null
        return generation
    }

    @Synchronized fun disconnect(connection: Long) {
        if (!connected || connection != generation) return
        connected = false
        current.clear()
        seen.clear()
        ownedRead = null
    }

    /** Every callback invalidates its preceding token, including a repeated identical callback. */
    @Synchronized fun observe(connection: Long, key: String, postedAt: Long, textHash: String, titleHash: String? = null): Observation {
        if (!connected || connection != generation) return Observation.Rejected
        if (key.isNotEmpty()) invalidate(connection, key)
        if (key.isBlank() || key.length > MAX_KEY_LENGTH || postedAt <= 0 ||
            textHash.length != 64 || textHash.any { it !in '0'..'9' && it !in 'a'..'f' }) return Observation.Rejected
        val expires = postedAt - SecondaryWechatNotificationSelection.MAX_AGE_MS
        seen.removeAll { it.postedAt < expires }
        current.values.removeAll { it.postedAt < expires }
        ownedRead?.let { read ->
            if (titleHash != null && read.signal.titleHash == titleHash) {
                invalidate(connection, read.signal.key)
            }
        }
        val event = Event(key, postedAt, textHash)
        if (event in seen) return Observation.Duplicate
        if (seen.size >= maxEvents || revision == Long.MAX_VALUE) return Observation.Rejected
        seen.add(event)
        val signal = SecondaryWechatSignal(key, postedAt, textHash, generation, ++revision, titleHash)
        current[key] = signal
        return Observation.New(signal)
    }

    /** Called for replacements and updates that do not pass notification parsing. */
    @Synchronized fun invalidate(connection: Long, key: String) {
        if (!connected || connection != generation) return
        current.remove(key)
        if (ownedRead?.signal?.key == key) ownedRead = null
    }

    @Synchronized fun isCurrent(signal: SecondaryWechatSignal): Boolean =
        connected && signal.connection == generation && current[signal.key] === signal

    @Synchronized fun beginOwnedRead(signal: SecondaryWechatSignal, elapsedNow: Long): Boolean {
        if (!isCurrent(signal) || ownedRead != null) return false
        ownedRead = OwnedRead(signal, elapsedNow, ReadState.READING)
        return true
    }

    @Synchronized fun removed(
        connection: Long, key: String, postedAt: Long, canceledByApp: Boolean, elapsedNow: Long,
    ) {
        if (!connected || connection != generation) return
        val read = ownedRead
        // Code security: only the exact active revision opened by this worker can retain proof.
        if (canceledByApp && read != null && read.state == ReadState.READING &&
            read.signal.key == key && read.signal.postedAt == postedAt &&
            isCurrent(read.signal) && withinReadWindow(read, elapsedNow)) {
            read.state = ReadState.REMOVED_BY_APP
            return
        }
        invalidate(connection, key)
    }

    /** Called only after the runner independently verifies the bound private chat and exact incoming message. */
    @Synchronized fun acceptVerifiedRead(signal: SecondaryWechatSignal, elapsedNow: Long): Boolean {
        val read = ownedRead?.takeIf { it.signal === signal && isCurrent(signal) } ?: return false
        when (read.state) {
            ReadState.READING -> ownedRead = null
            ReadState.REMOVED_BY_APP -> {
                if (!withinReadWindow(read, elapsedNow)) {
                    invalidate(signal.connection, signal.key)
                    return false
                }
                read.state = ReadState.VERIFIED_AFTER_REMOVAL
            }
            ReadState.VERIFIED_AFTER_REMOVAL -> return false
        }
        return true
    }

    @Synchronized fun wasVerifiedAfterRemoval(signal: SecondaryWechatSignal): Boolean =
        isCurrent(signal) && ownedRead?.let { it.signal === signal && it.state == ReadState.VERIFIED_AFTER_REMOVAL } == true

    @Synchronized fun endOwnedRead(signal: SecondaryWechatSignal) {
        if (ownedRead?.signal === signal) ownedRead = null
    }

    private fun withinReadWindow(read: OwnedRead, elapsedNow: Long): Boolean =
        elapsedNow - read.startedAt in 0..OWNED_READ_WINDOW_MS

    internal sealed class Observation {
        class New(val signal: SecondaryWechatSignal) : Observation() {
            override fun toString() = "New(redacted)"
        }
        data object Duplicate : Observation()
        data object Rejected : Observation()
    }

    private companion object {
        const val MAX_KEY_LENGTH = 1024
        const val OWNED_READ_WINDOW_MS = 60_000L
    }
}
