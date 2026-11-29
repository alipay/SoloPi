package com.alipay.pi.testing

/** Validates a complete stored gesture before any input is injected. */
internal object RecordedMultiTouchSchedule {
    private const val MAX_SAMPLES = 4096
    private const val MAX_DURATION_MS = 30_000L

    fun valid(samples: List<RecordedMultiTouchCollector.Sample>, width: Int, height: Int): Boolean {
        if (width !in 2..16_384 || height !in 2..16_384 || samples.size !in 4..MAX_SAMPLES) return false
        var active = emptyList<Int>()
        var lastTime = 0L
        var sawTwo = false
        var ended = false
        for ((index, sample) in samples.withIndex()) {
            val ids = sample.pointers.map { it.id }
            // Code security: saved steps are untrusted; reject malformed transitions before injection.
            if (ended || sample.offsetMs !in lastTime..MAX_DURATION_MS || (index == 0 && sample.offsetMs != 0L) ||
                ids.size !in 1..2 || ids != ids.distinct().sorted() || ids.any { it !in 0..1 } ||
                sample.actionIndex !in ids.indices || sample.pointers.any { it.x !in 0 until width || it.y !in 0 until height }) return false
            when (sample.action) {
                LiveMultiPointerTracker.Action.DOWN -> {
                    if (index != 0 || active.isNotEmpty() || ids.size != 1 || sample.actionIndex != 0) return false
                    active = ids
                }
                LiveMultiPointerTracker.Action.POINTER_DOWN -> {
                    if (active.size != 1 || ids.size != 2 || ids.filterIndexed { i, _ -> i != sample.actionIndex } != active) return false
                    active = ids
                    sawTwo = true
                }
                LiveMultiPointerTracker.Action.MOVE -> {
                    if (active.isEmpty() || ids != active || sample.actionIndex != 0) return false
                }
                LiveMultiPointerTracker.Action.POINTER_UP -> {
                    if (active.size != 2 || ids != active) return false
                    active = ids.filterIndexed { i, _ -> i != sample.actionIndex }
                }
                LiveMultiPointerTracker.Action.UP -> {
                    if (active.size != 1 || ids != active || sample.actionIndex != 0 || index != samples.lastIndex) return false
                    active = emptyList()
                    ended = true
                }
                LiveMultiPointerTracker.Action.CANCEL -> return false
            }
            lastTime = sample.offsetMs
        }
        return ended && active.isEmpty() && sawTwo
    }
}
