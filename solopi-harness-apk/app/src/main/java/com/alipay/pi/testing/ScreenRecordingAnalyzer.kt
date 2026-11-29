package com.alipay.pi.testing

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Log
import com.alipay.pi.data.model.ScreenRecordingAnalysis
import com.alipay.pi.data.model.ScreenRecordingAnalysisOutcome
import com.alipay.pi.data.model.ScreenRecordingSession
import com.alipay.pi.data.model.ScreenRecordingStatus
import com.alipay.pi.data.repository.ScreenRecordingRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class ScreenRecordingAnalyzer @Inject constructor(
    private val repository: ScreenRecordingRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val savedAnalysisLock = Mutex()

    internal fun analyzeFinishedMeasurement(recording: ScreenRecordingSession) {
        if (recording.status != ScreenRecordingStatus.COMPLETED || recording.actionOffsetMs == null ||
            (recording.config.manualResponseTarget == null && recording.config.coldStartTarget == null)) return
        scope.launch {
            try {
                analyzeAndPersist(recording.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Log.w("ScreenRecordingAnalyzer", "Automatic frame analysis failed")
            }
        }
    }

    suspend fun analyzeAndPersist(
        sessionId: String,
        sampleIntervalMs: Long = 50L,
        maxWindowMs: Long = 15_000L,
        stableFrameCount: Int = 3
    ): ScreenRecordingAnalysis = savedAnalysisLock.withLock {
        analyze(sessionId, sampleIntervalMs, maxWindowMs, stableFrameCount, null, null, true)
    }

    /** Analyze an explicit source-protocol marker without changing the saved marker or analysis. */
    internal suspend fun analyzeExplicit(sessionId: String, actionOffsetMs: Long, thresholdPercent: Double): ScreenRecordingAnalysis =
        analyze(sessionId, 50L, 60_000L, 3, actionOffsetMs, thresholdPercent, false)

    private suspend fun analyze(
        sessionId: String,
        sampleIntervalMs: Long,
        maxWindowMs: Long,
        stableFrameCount: Int,
        actionOverride: Long?,
        thresholdOverride: Double?,
        persist: Boolean
    ): ScreenRecordingAnalysis = withContext(Dispatchers.IO) {
        require(sampleIntervalMs in 40L..500L) { "sampleIntervalMs must be between 40 and 500" }
        require(maxWindowMs in 500L..60_000L) { "maxWindowMs must be between 500 and 60000" }
        require(stableFrameCount in 2..10) { "stableFrameCount must be between 2 and 10" }
        val session = repository.getSession(sessionId) ?: error("Screen recording not found")
        val actionOffset = actionOverride ?: session.actionOffsetMs ?: error("Screen recording has no action marker")
        require(actionOffset in 0L..3_600_000L) { "Action marker is outside the allowed range" }
        val threshold = thresholdOverride ?: session.config.differenceThresholdPercent
        require(threshold.isFinite() && threshold > 0.0 && threshold <= 100.0) { "Invalid difference threshold" }
        val file = repository.managedVideoFile(session) ?: error("Screen recording artifact is missing")
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0L }
                ?: session.durationMs?.takeIf { it > 0L }
                ?: error("Screen recording duration is unavailable")
            require(actionOffset < durationMs) { "Action marker is outside the recording duration" }
            val baselineOffset = (actionOffset - sampleIntervalMs).coerceAtLeast(0L)
            var previous = signatureAt(retriever, baselineOffset)
                ?: error("Unable to decode baseline frame")
            val baseline = previous
            val endOffset = minOf(durationMs, actionOffset + maxWindowMs)
            val samples = mutableListOf<FrameDifferenceSample>()
            var offset = actionOffset + sampleIntervalMs
            while (offset <= endOffset) {
                currentCoroutineContext().ensureActive()
                val current = signatureAt(retriever, offset)
                if (current != null) {
                    samples += FrameDifferenceSample(
                        offsetMs = offset,
                        baselineDifferencePercent = changedPixelPercent(baseline, current),
                        previousDifferencePercent = changedPixelPercent(previous, current)
                    )
                    previous = current
                }
                offset += sampleIntervalMs
            }
            check(samples.isNotEmpty()) { "Unable to decode frames after the action marker" }
            val detection = FrameDifferenceDetector.detect(
                samples,
                threshold,
                stableFrameCount
            )
            val analysis = ScreenRecordingAnalysis(
                outcome = if (detection.settledOffsetMs != null) {
                    ScreenRecordingAnalysisOutcome.COMPLETED
                } else {
                    ScreenRecordingAnalysisOutcome.INCONCLUSIVE
                },
                actionOffsetMs = actionOffset,
                firstChangeOffsetMs = detection.firstChangeOffsetMs,
                settledOffsetMs = detection.settledOffsetMs,
                firstResponseTimeMs = detection.firstChangeOffsetMs?.minus(actionOffset),
                settledResponseTimeMs = detection.settledOffsetMs?.minus(actionOffset),
                analyzedUntilMs = endOffset,
                sampleIntervalMs = sampleIntervalMs,
                sampledFrames = samples.size,
                differenceThresholdPercent = threshold,
                stableFrameCount = stableFrameCount,
                reason = detection.reason
            )
            if (persist) repository.saveAnalysis(sessionId, analysis)
            analysis
        } finally {
            retriever.release()
        }
    }

    private fun signatureAt(retriever: MediaMetadataRetriever, offsetMs: Long): ByteArray? {
        val frame = retriever.getFrameAtTime(offsetMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST)
            ?: return null
        val scaled = Bitmap.createScaledBitmap(frame, SIGNATURE_SIZE, SIGNATURE_SIZE, true)
        if (scaled !== frame) frame.recycle()
        return try {
            val pixels = IntArray(SIGNATURE_SIZE * SIGNATURE_SIZE)
            scaled.getPixels(pixels, 0, SIGNATURE_SIZE, 0, 0, SIGNATURE_SIZE, SIGNATURE_SIZE)
            ByteArray(pixels.size) { index ->
                val color = pixels[index]
                val red = color shr 16 and 0xFF
                val green = color shr 8 and 0xFF
                val blue = color and 0xFF
                ((red * 77 + green * 150 + blue * 29) shr 8).toByte()
            }
        } finally {
            scaled.recycle()
        }
    }

    private fun changedPixelPercent(first: ByteArray, second: ByteArray): Double {
        check(first.size == second.size)
        var changed = 0
        first.indices.forEach { index ->
            val delta = kotlin.math.abs((first[index].toInt() and 0xFF) - (second[index].toInt() and 0xFF))
            if (delta >= PIXEL_LUMA_THRESHOLD) changed += 1
        }
        return changed * 100.0 / first.size
    }

    companion object {
        private const val SIGNATURE_SIZE = 64
        private const val PIXEL_LUMA_THRESHOLD = 24
    }
}

