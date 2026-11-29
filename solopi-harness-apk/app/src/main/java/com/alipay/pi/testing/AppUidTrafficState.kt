package com.alipay.pi.testing

/** Tracks session deltas and marks unavailable/reset intervals as incomplete. */
internal class AppUidTrafficState {
    data class Sample(val rx: Long, val tx: Long, val sampledAtMs: Long, val partial: Boolean,
        val source: String = SOURCE_USAGE, val rxRateKbS: Float? = null, val txRateKbS: Float? = null)
    private var uid: Int? = null
    private var previous: AppUidNetworkStats.Counters? = null
    private var totalRx = 0L
    private var totalTx = 0L
    private var partial = false
    private var lastAttemptElapsed: Long? = null
    private var lastSample: Sample? = null
    private var previousSource: String? = null

    fun shouldRead(currentUid: Int, elapsedMs: Long, intervalMs: Long = MIN_QUERY_INTERVAL_MS): Boolean = uid != currentUid || lastAttemptElapsed == null ||
        elapsedMs < lastAttemptElapsed!! || elapsedMs - lastAttemptElapsed!! >= intervalMs

    fun cached(currentUid: Int): Sample? = lastSample.takeIf { uid == currentUid }

    fun update(currentUid: Int, counters: AppUidNetworkStats.Counters?, elapsedMs: Long, wallMs: Long, source: String = SOURCE_USAGE): Sample? {
        if (uid != currentUid) {
            uid = currentUid; previous = null; totalRx = 0; totalTx = 0; partial = false; lastSample = null; lastAttemptElapsed = null; previousSource = null
        }
        val previousTime = lastAttemptElapsed
        if (lastAttemptElapsed?.let { elapsedMs < it } == true) { previous = null; partial = true }
        lastAttemptElapsed = elapsedMs
        if (counters == null || counters.rx < 0 || counters.tx < 0 || wallMs <= 0) {
            previous = null; partial = true; lastSample = null
            return null
        }
        if (previousSource != null && previousSource != source) { previous = null; partial = true }
        previousSource = source
        val old = previous
        var rxRate: Float? = null
        var txRate: Float? = null
        if (old != null) {
            if (counters.rx < old.rx || counters.tx < old.tx) {
                partial = true
                if (source == SOURCE_REALTIME || source == SOURCE_SHELL_STATS) {
                    previous = counters
                    return Sample(totalRx, totalTx, wallMs, partial, source).also { lastSample = it }
                }
            }
            // System summaries can be revised downwards. Retain the high-water mark
            // per direction so a subsequent recovery does not count bytes twice.
            val highWater = AppUidNetworkStats.Counters(maxOf(old.rx, counters.rx), maxOf(old.tx, counters.tx))
            try {
                val nextRx = Math.addExact(totalRx, highWater.rx - old.rx)
                val nextTx = Math.addExact(totalTx, highWater.tx - old.tx)
                totalRx = nextRx; totalTx = nextTx
                if ((source == SOURCE_REALTIME || source == SOURCE_SHELL_STATS) && previousTime != null && elapsedMs > previousTime) {
                    val seconds = (elapsedMs - previousTime) / 1000.0
                    rxRate = ((highWater.rx - old.rx) / seconds / 1024.0).toFloat()
                    txRate = ((highWater.tx - old.tx) / seconds / 1024.0).toFloat()
                }
            } catch (_: ArithmeticException) {
                previous = null; partial = true; lastSample = null
                return null
            }
            previous = highWater
        } else {
            previous = counters
        }
        return Sample(totalRx, totalTx, wallMs, partial, source, rxRate, txRate).also { lastSample = it }
    }

    companion object {
        const val MIN_QUERY_INTERVAL_MS = 5_000L
        const val REALTIME_QUERY_INTERVAL_MS = 1_000L
        const val SOURCE_USAGE = "usage_stats"
        const val SOURCE_REALTIME = "adb_uid"
        const val SOURCE_SHELL_STATS = "adb_uid_stats"
    }
}
