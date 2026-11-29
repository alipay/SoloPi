package com.alipay.pi.testing

/** Builds completed gestures from protocol-B input; the owner must apply window/session checks. */
internal class RawMultiTouchCapture(
    device: RawTouchDeviceDiscovery.Device,
    naturalWidth: Int,
    naturalHeight: Int,
    rotation: Int,
    width: Int,
    height: Int,
    mapper: RawTouchCoordinateMapper? = null
) {
    sealed interface Result {
        data class Complete(val samples: List<RecordedMultiTouchCollector.Sample>, val startedAtUptimeMs: Long,
                            val windowCheckPoints: List<RawTouchParser.Point>) : Result
        data object Rejected : Result
        data object Failure : Result
    }

    private val parser = LiveMultiTouchFrameParser(device, naturalWidth, naturalHeight, rotation, mapper)
    private val tracker = LiveMultiPointerTracker(width, height)
    private val collector = RecordedMultiTouchCollector()
    private var startedAt: Long? = null
    private var failed = false

    fun accept(line: String): List<Result> {
        if (failed) return emptyList()
        return when (val parsed = parser.accept(line)) {
            null -> emptyList()
            LiveMultiTouchFrameParser.Result.Failure, LiveMultiTouchFrameParser.Result.IncompletePreparation -> fail()
            is LiveMultiTouchFrameParser.Result.Complete -> {
                val frame = parsed.frame
                val events = tracker.accept(frame.contacts, frame.timeMs, frame.released) ?: return fail()
                val results = mutableListOf<Result>()
                for (event in events) {
                    if (event.action == LiveMultiPointerTracker.Action.DOWN) startedAt = frame.earliestDownMs ?: event.timeMs
                    when (val result = collector.accept(event)) {
                        is RecordedMultiTouchCollector.Result.Complete -> {
                            val points = result.samples.flatMap { sample -> sample.pointers.map { RawTouchParser.Point(it.x, it.y) } }
                            // Code security: check the bounding rectangle of every retained contact against sensitive windows.
                            val bounds = listOf(RawTouchParser.Point(points.minOf { it.x }, points.minOf { it.y }),
                                RawTouchParser.Point(points.maxOf { it.x }, points.maxOf { it.y }))
                            results += Result.Complete(result.samples, requireNotNull(startedAt), bounds)
                            startedAt = null
                        }
                        RecordedMultiTouchCollector.Result.Rejected -> { results += Result.Rejected; startedAt = null }
                        RecordedMultiTouchCollector.Result.SingleTouch -> startedAt = null
                        null -> Unit
                    }
                }
                results
            }
        }
    }

    private fun fail(): List<Result> { failed = true; return listOf(Result.Failure) }
}
