package com.alipay.pi.testing

import com.alipay.pi.data.model.RecordedDisplay
import com.alipay.pi.data.model.TestStep
import com.google.gson.Gson

/** Converts a verified capture to a portable replay step; the caller owns window checks. */
internal object RawMultiTouchStepFactory {
    fun create(capture: RawMultiTouchCapture.Result.Complete, width: Int, height: Int, rotation: Int): TestStep? {
        if (rotation !in 0..3 || !RecordedMultiTouchSchedule.valid(capture.samples, width, height)) return null
        return TestStep(toolName = "phone_recorded_multi_touch",
            arguments = mapOf("plan" to Gson().fromJson(RecordedMultiTouchCodec.encode(capture.samples), Any::class.java)),
            expected = "Multi-touch gesture", recordedDisplay = RecordedDisplay(width, height, rotation))
    }
}
