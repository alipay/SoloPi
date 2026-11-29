package com.alipay.pi.testing

/** wlan0 counters observed through a process's network namespace, not process-owned traffic. */
internal object NamespaceWlanTraffic {
    data class Counters(val startTicks: Long, val rx: Long, val tx: Long)
    data class Delta(val rxKb: Float, val txKb: Float, val rxKbS: Float?, val txKbS: Float?)

    fun parse(output: String, allowedPids: Set<Int>): Map<Int, Counters> {
        val groups = linkedMapOf<Int, MutableList<String>>()
        val duplicates = mutableSetOf<Int>()
        var pid: Int? = null
        for (line in output.lineSequence()) {
            if (line.startsWith("PID:")) {
                pid = line.removePrefix("PID:").trim().toIntOrNull()?.takeIf { it in allowedPids && it > 0 }
                pid?.let {
                    if (groups.containsKey(it) || it in duplicates) { groups.remove(it); duplicates.add(it); pid = null }
                    else groups[it] = mutableListOf()
                }
            } else pid?.let { groups[it]?.add(line) }
        }
        return groups.mapNotNull { (id, lines) ->
            val stats = lines.filter { it.startsWith("$id (") }.mapNotNull { line ->
                val close = line.lastIndexOf(") ")
                if (close < 0) null else line.substring(close + 2).split(Regex("\\s+"))
                    .getOrNull(19)?.toLongOrNull()?.takeIf { it >= 0 }
            }
            val net = lines.map(String::trim).filter { it.startsWith("wlan0:") }
            if (stats.size != 2 || stats[0] != stats[1] || net.size != 1) return@mapNotNull null
            val fields = net.single().substringAfter(':').trim().split(Regex("\\s+"))
            val rx = fields.getOrNull(0)?.toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            val tx = fields.getOrNull(8)?.toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
            id to Counters(stats[0], rx, tx)
        }.toMap()
    }

    class Tracker {
        private data class Previous(val counters: Counters, val firstRx: Long, val firstTx: Long, val timeMs: Long)
        private val previous = mutableMapOf<Int, Previous>()
        fun retain(pids: Set<Int>) { previous.keys.retainAll(pids) }
        fun update(pid: Int, current: Counters?, timeMs: Long): Delta? {
            if (current == null || pid <= 0 || timeMs < 0) { previous.remove(pid); return null }
            val old = previous[pid]
            if (old == null || old.counters.startTicks != current.startTicks || current.rx < old.counters.rx ||
                current.tx < old.counters.tx || timeMs <= old.timeMs) {
                previous[pid] = Previous(current, current.rx, current.tx, timeMs)
                return null
            }
            previous[pid] = old.copy(counters = current, timeMs = timeMs)
            val elapsed = timeMs - old.timeMs
            return Delta((current.rx - old.firstRx) / 1024f, (current.tx - old.firstTx) / 1024f,
                ((current.rx - old.counters.rx).toDouble() * 1000 / elapsed / 1024).toFloat(),
                ((current.tx - old.counters.tx).toDouble() * 1000 / elapsed / 1024).toFloat())
        }
    }
}
