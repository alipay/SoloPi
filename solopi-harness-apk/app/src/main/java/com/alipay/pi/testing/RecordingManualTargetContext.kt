package com.alipay.pi.testing

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** In-process guard supplied only by the recording UI, checked immediately before gesture dispatch. */
internal class RecordingManualTargetContext(val validate: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RecordingManualTargetContext>
}
