package com.alipay.pi.testing

import android.graphics.Point
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/** Shell-only bounded batch gesture executor. */
internal object BatchGesturePlanMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000 || args.size != 1 ||
            !args[0].matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$"))) return
        run(args[0]) {}
    }

    internal fun run(target: String, onPlanReady: () -> Unit) {
        if (Process.myUid() != 2000 || target.length > 255 ||
            !target.matches(Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$"))) return
        val display = display() ?: return
        val activity = LiveForegroundActivity.digestFor(target) ?: return
        val injector = runCatching { Injector() }.getOrNull() ?: return
        val windowGuard = LivePeerWindowGuard.open(target, rejectEditableWindows = false) ?: return
        var sequence = 1L
        var stage = "check"
        var lastDispatchAt: Long? = null
        val session = LiveInputSession(display, SystemClock.uptimeMillis(), requireActivityGuard = true,
            maxHoldMs = LiveInputSession.REPLAY_MAX_HOLD_MS, maxIdleMs = 4_000L,
            windowPermits = windowGuard::permits, inject = { action, x, y, down, now ->
                lastDispatchAt = SystemClock.uptimeMillis()
                injector.inject(action, x, y, down, now)
            })
        var multiSession: LiveMultiInputSession? = null
        val gate = BatchGestureSubmissionGate {
            val time = SystemClock.uptimeMillis()
            val multiReleased = multiSession?.close(time) ?: true
            session.close(time) && multiReleased
        }
        try {
            println("READY 3 ${display.width} ${display.height} ${display.rotation}"); System.out.flush()
            val check = LiveInputHelperMain.readLineBounded(System.`in`) ?: return
            if (session.handle(check, display(), SystemClock.uptimeMillis(), activity) != LiveInputSession.Result.OK) return
            sequence++
            val receiver = LocalGesturePlanReceiver(display.width, display.height)
            val multiReceiver = LocalMultiTouchPlanReceiver(display.width, display.height)
            var samples: List<LocalGestureSchedule.Sample>? = null
            var multiSamples: List<RecordedMultiTouchCollector.Sample>? = null
            var taps: LocalMultiTapSchedule.Plan? = null
            var receivingGesture = false
            var receivingMulti = false
            while (samples == null && multiSamples == null && taps == null) {
                val line = LiveInputHelperMain.readLineBounded(System.`in`) ?: return
                if (!receivingGesture && line.startsWith("TAPS ")) {
                    taps = LocalMultiTapSchedule.parse(line, display.width, display.height)
                    if (taps == null) { println("ERROR plan"); return }
                    break
                }
                if (!receivingGesture && line.startsWith("MULTI ")) receivingMulti = true
                receivingGesture = true
                if (receivingMulti) {
                    when (val result = multiReceiver.accept(line)) {
                        LocalMultiTouchPlanReceiver.Result.More -> Unit
                        LocalMultiTouchPlanReceiver.Result.Rejected -> { println("ERROR plan"); return }
                        is LocalMultiTouchPlanReceiver.Result.Complete -> multiSamples = result.samples
                    }
                    continue
                }
                when (val result = receiver.accept(line)) {
                    LocalGesturePlanReceiver.Result.More -> Unit
                    LocalGesturePlanReceiver.Result.Rejected -> { println("ERROR plan"); return }
                    is LocalGesturePlanReceiver.Result.Complete -> samples = result.samples
                }
            }
            onPlanReady()
            Thread({
                try { LiveInputHelperMain.readLineBounded(System.`in`) }
                finally { gate.cancel() }
            }, "debug-gesture-stop").apply { isDaemon = true; start() }
            println("PLAN_OK"); System.out.flush()
            val await: (Long) -> Boolean = { deadline ->
                while (!gate.cancelled && SystemClock.uptimeMillis() < deadline) {
                    Thread.sleep(minOf(5L, deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L))
                }
                !gate.cancelled
            }
            val healthy = { !gate.cancelled && LiveForegroundActivity.digestFor(target) == activity && display() == display }
            val tapPlan = taps
            val multiPlan = multiSamples
            val done = if (multiPlan != null) {
                val multi = LiveMultiInputSession(display, SystemClock.uptimeMillis(), windowGuard::permits,
                    { action, index, pointers, down, now -> injector.injectMulti(action, index, pointers, down, now) })
                multiSession = multi
                var multiSequence = 1L
                if (!gate.submit { multi.checkActivity(activity, LiveForegroundActivity.digestFor(target)) }) false
                else RecordedMultiTouchExecutor.run(multiPlan, display.width, display.height, SystemClock::uptimeMillis,
                    await, healthy, { sample -> gate.submit {
                        stage = sample.action.name
                        val pointers = sample.pointers.map { LiveMultiPointerTracker.Pointer(it.id, it.id, it.id.toLong(), it.x, it.y) }
                        multi.handle(multiSequence++, sample.action, sample.actionIndex, pointers, SystemClock.uptimeMillis(),
                            display(), LiveForegroundActivity.digestFor(target))
                    } }, { gate.release() })
            } else if (tapPlan != null) LocalMultiTapSchedule.run(tapPlan, SystemClock::uptimeMillis, await, healthy,
                { gate.submit { session.handle("CHECK ${sequence++} $activity", display(), SystemClock.uptimeMillis(),
                    LiveForegroundActivity.digestFor(target)) == LiveInputSession.Result.OK } },
                { down -> val accepted = gate.submit {
                    stage = if (down) "DOWN" else "UP"
                    val current = LiveForegroundActivity.digestFor(target)
                    val time = SystemClock.uptimeMillis()
                    lastDispatchAt = null
                    session.handle("$stage ${sequence++} ${tapPlan.x} ${tapPlan.y}", display(), time,
                        current) == LiveInputSession.Result.OK
                }; if (accepted) lastDispatchAt else null }, { gate.release() }) else LocalGestureScheduleExecutor.run(requireNotNull(samples), SystemClock::uptimeMillis,
                await, healthy,
                { action, sample ->
                    gate.submit {
                        stage = action.name
                        val current = LiveForegroundActivity.digestFor(target)
                        session.handle("${action.name} ${sequence++} ${sample.point.x} ${sample.point.y}",
                            display(), SystemClock.uptimeMillis(), current) == LiveInputSession.Result.OK
                    }
                }, { gate.release() })
            gate.finish(done) { result ->
                println(if (result == "DONE") result else "$result $stage")
                System.out.flush()
            }
        } finally { gate.release(); windowGuard.close() }
    }

    private fun display(): LiveInputSession.Display? = runCatching {
        val type = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val manager = type.getMethod("getInstance").invoke(null)
        val display = type.getMethod("getRealDisplay", Int::class.javaPrimitiveType).invoke(manager, 0) as Display
        @Suppress("DEPRECATION") val size = Point().also(display::getRealSize)
        LiveInputSession.Display(size.x, size.y, display.rotation)
    }.getOrNull()

    private class Injector {
        private val type = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }
            .getOrElse { Class.forName("android.hardware.input.InputManager") }
        private val manager = type.getDeclaredMethod("getInstance").invoke(null)
        private val inject = type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        fun inject(action: LiveInputSession.Action, x: Int, y: Int, down: Long, now: Long): Boolean {
            val event = MotionEvent.obtain(down, now, when (action) {
                LiveInputSession.Action.DOWN -> MotionEvent.ACTION_DOWN
                LiveInputSession.Action.MOVE -> MotionEvent.ACTION_MOVE
                LiveInputSession.Action.UP -> MotionEvent.ACTION_UP
                LiveInputSession.Action.CANCEL -> MotionEvent.ACTION_CANCEL
            }, x.toFloat(), y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { inject.invoke(manager, event, if (action == LiveInputSession.Action.MOVE) 1 else 2) == true }
            finally { event.recycle() }
        }
        fun injectMulti(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>, down: Long, now: Long): Boolean {
            val event = LiveMultiMotionEvent.obtain(action, index, pointers, down, now)
            return try { inject.invoke(manager, event, 2) == true } finally { event.recycle() }
        }
    }
}
