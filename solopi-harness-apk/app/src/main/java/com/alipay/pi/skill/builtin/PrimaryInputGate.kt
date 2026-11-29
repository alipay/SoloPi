package com.alipay.pi.skill.builtin

/** One primary-display input operation at a time, including outstanding system callbacks. */
internal object PrimaryInputGate {
    internal class Owner(var references: Int = 1)
    private var owner: Owner? = null

    @Synchronized fun tryAcquire(): Lease? {
        if (owner != null) return null
        return Owner().also { owner = it }.let { Lease(it) }
    }

    internal class Lease internal constructor(private val held: Owner) : AutoCloseable {
        private var closed = false

        private fun retain(): Lease? = synchronized(PrimaryInputGate) {
            if (closed || owner !== held) null else { held.references++; Lease(held) }
        }

        fun <T> dispatch(start: ((T) -> Unit) -> Unit, callback: (T) -> Unit) {
            val pending = checkNotNull(retain()) { "Primary input lease is closed" }
            try {
                start { result -> try { callback(result) } finally { pending.close() } }
            } catch (error: Throwable) {
                pending.close(); throw error
            }
        }

        override fun close() = synchronized(PrimaryInputGate) {
            if (!closed) {
                closed = true
                if (--held.references == 0 && owner === held) owner = null
            }
        }

    }
}
