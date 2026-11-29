package com.alipay.pi.skill.builtin

import com.alipay.pi.service.accessibility.OcrEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnseenTextObservationTest {
    @Test fun inputMethodCandidatesCannotBecomeInputEvidence() {
        val ime = listOf(listOf(0, 1000, 1080, 2400))
        assertFalse(unseenLineOutsideIme(listOf(30, 1050, 100, 1090), ime))
        assertFalse(unseenLineOutsideIme(listOf(30, 990, 100, 1010), ime))
        assertTrue(unseenLineOutsideIme(listOf(30, 900, 100, 950), ime))
        assertTrue(unseenLineOutsideIme(listOf(30, 900, 100, 1000), ime))
        assertTrue(unseenLineOutsideIme(listOf(30, 1050, 100, 1090), emptyList()))
    }
    @Test fun waitsForNewFramesWithoutRepeatingInput() = runBlocking {
        var clock = 0L
        var calls = 0
        val generations = mutableListOf<Long>()
        val result = waitForUnseenText(timeoutMs = 1_000, now = { clock }, pause = { clock += 100 }) { last ->
            generations.add(last)
            when (++calls) {
                1 -> UnseenFrameAttempt.Read(4, UnseenTextObservation.NOT_OBSERVED)
                2 -> UnseenFrameAttempt.Pending
                else -> UnseenFrameAttempt.Read(5, UnseenTextObservation.OBSERVED_ON_SCREEN)
            }
        }
        assertEquals(UnseenTextObservation.OBSERVED_ON_SCREEN, result)
        assertEquals(listOf(-1L, 4L, 4L), generations)
    }

    @Test fun observationDeadlineAndWindowChangeRemainUncertain() = runBlocking {
        var clock = 0L
        var attempts = 0
        val timeout = waitForUnseenText(timeoutMs = 250, now = { clock }, pause = { clock += 100 }) {
            attempts++
            UnseenFrameAttempt.Pending
        }
        assertEquals(UnseenTextObservation.UNAVAILABLE, timeout)
        assertEquals(3, attempts)
        val stopped = waitForUnseenText(timeoutMs = 250, now = { 0 }, pause = { error("must not retry") }) {
            UnseenFrameAttempt.Stop
        }
        assertEquals(UnseenTextObservation.UNAVAILABLE, stopped)
    }

    @Test fun repeatedGenerationIsNotUsedAsNewEvidence() = runBlocking {
        var count = 0
        val result = waitForUnseenText(timeoutMs = 1_000, now = { 0 }, pause = {}) {
            count++
            UnseenFrameAttempt.Read(1, if (count == 1) UnseenTextObservation.NOT_OBSERVED else UnseenTextObservation.OBSERVED_ON_SCREEN)
        }
        assertEquals(UnseenTextObservation.UNAVAILABLE, result)
        assertEquals(2, count)
    }

    @Test fun comparesSplitLinesWithinOneEngineWithoutInterleavingOtherEngine() {
        val before = mapOf(OcrEngine.CHINESE to listOf("搜索"), OcrEngine.LATIN to listOf("search"))
        val after = mapOf(OcrEngine.CHINESE to listOf("搜索", "中文", "测试"), OcrEngine.LATIN to listOf("search", "X"))
        assertEquals(UnseenTextObservation.OBSERVED_ON_SCREEN, compareUnseenTextByEngine("中文测试", before, after))
    }

    @Test fun recognizersCannotBeCombinedToCreateAnApparentMatch() {
        val before = mapOf(OcrEngine.CHINESE to emptyList<String>(), OcrEngine.LATIN to emptyList())
        val after = mapOf(OcrEngine.CHINESE to listOf("中文"), OcrEngine.LATIN to listOf("测试"))
        assertEquals(UnseenTextObservation.NOT_OBSERVED, compareUnseenTextByEngine("中文测试", before, after))
    }

    @Test fun missingOrChangedRecognizerHasNoComparableObservation() {
        val before = mapOf(OcrEngine.CHINESE to listOf("中文测试"))
        val after = mapOf(OcrEngine.LATIN to listOf("中文测试"))
        assertEquals(UnseenTextObservation.UNAVAILABLE, compareUnseenTextByEngine("中文测试", before, after))
        assertEquals(UnseenTextObservation.UNAVAILABLE, compareUnseenTextByEngine("中文测试", null, after))
    }

    @Test fun existingTextInSameEngineDoesNotCountAsNew() {
        val lines = mapOf(OcrEngine.CHINESE to listOf("中文测试"), OcrEngine.LATIN to emptyList())
        assertEquals(UnseenTextObservation.NOT_OBSERVED, compareUnseenTextByEngine("中文测试", lines, lines))
    }

    @Test fun newlyVisibleTextIsObservedWithoutClaimingFieldVerification() {
        assertEquals(UnseenTextObservation.OBSERVED_ON_SCREEN,
            compareUnseenText("中文 测试", listOf("搜索"), listOf("搜索", "中文测试")))
    }

    @Test fun existingTextAloneDoesNotProveAnInput() {
        assertEquals(UnseenTextObservation.NOT_OBSERVED,
            compareUnseenText("hello", listOf("hello"), listOf("hello")))
    }

    @Test fun unreadableOrNonTextResultsAreUnavailable() {
        assertEquals(UnseenTextObservation.UNAVAILABLE, compareUnseenText("hello", null, listOf("hello")))
        assertEquals(UnseenTextObservation.UNAVAILABLE, compareUnseenText("!", emptyList(), listOf("!")))
    }
}
