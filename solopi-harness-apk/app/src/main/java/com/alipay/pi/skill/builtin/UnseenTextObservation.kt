package com.alipay.pi.skill.builtin

import com.alipay.pi.service.accessibility.OcrEngine

/** Screen appearance is evidence of visible text, not proof of a particular editable field. */
internal enum class UnseenTextObservation { OBSERVED_ON_SCREEN, NOT_OBSERVED, UNAVAILABLE }

/** Ignore any OCR line touched by an input-method window, including candidate suggestions. */
internal fun unseenLineOutsideIme(line: List<Int>, imeBounds: List<List<Int>>): Boolean {
    require(line.size == 4 && imeBounds.all { it.size == 4 })
    return imeBounds.none { ime ->
        line[0] < ime[2] && ime[0] < line[2] && line[1] < ime[3] && ime[1] < line[3]
    }
}

internal fun compareUnseenText(text: String, before: List<String>?, after: List<String>?): UnseenTextObservation {
    fun normalized(value: String) = value.lowercase().filter(Char::isLetterOrDigit)
    fun count(haystack: String, needle: String): Int {
        var total = 0
        var from = 0
        while (true) {
            val found = haystack.indexOf(needle, from)
            if (found < 0) return total
            total++
            from = found + needle.length
        }
    }
    val expected = normalized(text)
    if (before == null || after == null || expected.isEmpty()) return UnseenTextObservation.UNAVAILABLE
    val old = before.joinToString("") { normalized(it) }
    val new = after.joinToString("") { normalized(it) }
    return if (count(new, expected) > count(old, expected)) UnseenTextObservation.OBSERVED_ON_SCREEN
        else UnseenTextObservation.NOT_OBSERVED
}

/** Only compare observations made by the same recognizer. */
internal fun compareUnseenTextByEngine(
    text: String,
    before: Map<OcrEngine, List<String>>?,
    after: Map<OcrEngine, List<String>>?,
): UnseenTextObservation {
    if (before == null || after == null) return UnseenTextObservation.UNAVAILABLE
    val common = before.keys.intersect(after.keys)
    if (common.isEmpty()) return UnseenTextObservation.UNAVAILABLE
    val results = common.map { engine -> compareUnseenText(text, before[engine], after[engine]) }
    return when {
        UnseenTextObservation.OBSERVED_ON_SCREEN in results -> UnseenTextObservation.OBSERVED_ON_SCREEN
        UnseenTextObservation.UNAVAILABLE in results -> UnseenTextObservation.UNAVAILABLE
        else -> UnseenTextObservation.NOT_OBSERVED
    }
}

internal sealed class UnseenFrameAttempt {
    data object Pending : UnseenFrameAttempt()
    data object Stop : UnseenFrameAttempt()
    data class Read(val generation: Long, val observation: UnseenTextObservation) : UnseenFrameAttempt()
}

/** Retries screen observations only; the input action is deliberately outside this loop. */
internal suspend fun waitForUnseenText(
    timeoutMs: Long,
    now: () -> Long,
    pause: suspend () -> Unit,
    observe: suspend (lastGeneration: Long) -> UnseenFrameAttempt,
): UnseenTextObservation {
    require(timeoutMs > 0)
    val start = now()
    var generation = -1L
    while (now() - start in 0 until timeoutMs) {
        when (val result = observe(generation)) {
            UnseenFrameAttempt.Stop -> return UnseenTextObservation.UNAVAILABLE
            UnseenFrameAttempt.Pending -> Unit
            is UnseenFrameAttempt.Read -> {
                if (result.generation <= generation) return UnseenTextObservation.UNAVAILABLE
                generation = result.generation
                if (result.observation == UnseenTextObservation.OBSERVED_ON_SCREEN) return result.observation
            }
        }
        if (now() - start !in 0 until timeoutMs) break
        pause()
    }
    return UnseenTextObservation.UNAVAILABLE
}
