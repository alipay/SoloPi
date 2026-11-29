package com.alipay.pi.testing

/** Converts complete, already validated touch frames into ordered Android pointer transitions. */
internal class LiveMultiPointerTracker(private val width: Int, private val height: Int) {
    data class Contact(val slot: Int, val trackingId: Long, val x: Int, val y: Int)
    data class Pointer(val id: Int, val slot: Int, val trackingId: Long, val x: Int, val y: Int)
    enum class Action { DOWN, POINTER_DOWN, MOVE, POINTER_UP, UP, CANCEL }
    data class Event(val action: Action, val actionIndex: Int, val pointers: List<Pointer>, val downTimeMs: Long, val timeMs: Long)

    private var active = emptyList<Pointer>()
    private var lastTime: Long? = null
    private var downTime: Long? = null
    private var failed = false

    init { require(width in 2..16_384 && height in 2..16_384) }

    /** Null means malformed input; the caller must stop and cancel every peer. */
    @Synchronized fun accept(contacts: List<Contact>, timeMs: Long, released: List<Contact> = emptyList()): List<Event>? {
        if (failed || timeMs < 0 || lastTime?.let { timeMs < it } == true || contacts.size > 2 ||
            released.size > 2 || (contacts + released).any { it.slot !in 0..31 || it.trackingId < 0 || it.x !in 0 until width || it.y !in 0 until height } ||
            contacts.map { it.slot }.toSet().size != contacts.size ||
            contacts.map { it.trackingId }.toSet().size != contacts.size ||
            released.map { it.slot }.toSet().size != released.size ||
            released.any { removed -> active.none { it.slot == removed.slot && it.trackingId == removed.trackingId } ||
                contacts.any { it.slot == removed.slot && it.trackingId == removed.trackingId } }) {
            failed = true
            return null
        }
        lastTime = timeMs
        val events = mutableListOf<Event>()
        val updated = active.map { old ->
            (contacts + released).firstOrNull { it.slot == old.slot && it.trackingId == old.trackingId }
                ?.let { old.copy(x = it.x, y = it.y) } ?: old
        }
        if (updated != active && active.isNotEmpty()) {
            active = updated
            events += Event(Action.MOVE, 0, active, requireNotNull(downTime), timeMs)
        }
        val removed = active.filter { old -> contacts.none { it.slot == old.slot && it.trackingId == old.trackingId } }
        for (pointer in removed) {
            val index = active.indexOf(pointer)
            events += Event(if (active.size == 1) Action.UP else Action.POINTER_UP, index, active, requireNotNull(downTime), timeMs)
            active = active.filterNot { it.id == pointer.id }
            if (active.isEmpty()) downTime = null
        }
        val added = contacts.filter { contact -> active.none { it.slot == contact.slot && it.trackingId == contact.trackingId } }
            .sortedBy { it.slot }
        for (contact in added) {
            val id = (0..1).first { candidate -> active.none { it.id == candidate } }
            val next = (active + Pointer(id, contact.slot, contact.trackingId, contact.x, contact.y)).sortedBy { it.id }
            if (active.isEmpty()) downTime = timeMs
            active = next
            events += Event(if (next.size == 1) Action.DOWN else Action.POINTER_DOWN, next.indexOfFirst { it.id == id }, next, requireNotNull(downTime), timeMs)
        }
        return events
    }

    @Synchronized fun cancel(timeMs: Long): Event? {
        failed = true
        if (active.isEmpty()) return null
        return Event(Action.CANCEL, 0, active, requireNotNull(downTime), maxOf(0L, lastTime ?: 0L, timeMs)).also {
            active = emptyList(); downTime = null
        }
    }
}
