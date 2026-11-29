package com.alipay.pi.testing

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordedMultiTouchCodecTest {
    @Test fun roundTripAndRejectInvalidStoredEvents() {
        val tracker = LiveMultiPointerTracker(100, 100)
        val collector = RecordedMultiTouchCollector()
        val a = LiveMultiPointerTracker.Contact(0, 1, 10, 20)
        val b = LiveMultiPointerTracker.Contact(1, 2, 70, 80)
        fun feed(points: List<LiveMultiPointerTracker.Contact>, time: Long) =
            tracker.accept(points, time)!!.mapNotNull(collector::accept)
        feed(listOf(a), 100)
        feed(listOf(a, b), 110)
        feed(listOf(b), 120)
        val samples = (feed(emptyList(), 130).single() as RecordedMultiTouchCollector.Result.Complete).samples
        val encoded = RecordedMultiTouchCodec.encode(samples)
        val restored = JsonParser.parseString(encoded.toString())
        assertEquals(samples, RecordedMultiTouchCodec.decode(restored, 100, 100))

        val fractional = restored.deepCopy().asJsonObject
        fractional.getAsJsonArray("events")[0].asJsonObject.addProperty("time_ms", 0.5)
        assertNull(RecordedMultiTouchCodec.decode(fractional, 100, 100))
        val overflow = restored.deepCopy().asJsonObject
        overflow.getAsJsonArray("events")[0].asJsonObject.getAsJsonArray("pointers")[0].asJsonObject.addProperty("x", Long.MAX_VALUE)
        assertNull(RecordedMultiTouchCodec.decode(overflow, 100, 100))
        val unknown = restored.deepCopy().asJsonObject
        unknown.addProperty("version", 2)
        assertNull(RecordedMultiTouchCodec.decode(unknown, 100, 100))
        assertNull(RecordedMultiTouchCodec.decode(restored, 5, 5))
    }
}
