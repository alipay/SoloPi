package com.alipay.pi.testing

import android.annotation.SuppressLint
import android.graphics.Point
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** ADB-shell-only helper. It has no listener and accepts only a bounded touch protocol on stdin. */
internal object LiveInputHelperMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000 || args.size !in 1..2 || (args.size == 2 && args[1] !in setOf("gesture", "timedgesture", "multi")) || args[0].length > 255 ||
            !Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(args[0])) return
        val target = args[0]
        val injector = runCatching { InputInjector() }.getOrNull() ?: return
        val display = displayForTarget(target) ?: return
        val windowGuard = if (args.size == 1 || args[1] == "multi") LivePeerWindowGuard.open(target) ?: return else null
        if (args.size == 2 && args[1] == "multi") {
            runMulti(target, display, injector, requireNotNull(windowGuard))
            return
        }
        val maxHoldMs = if (args.size == 2) LiveInputSession.REPLAY_MAX_HOLD_MS else LiveInputSession.DEFAULT_MAX_HOLD_MS
        val session = runCatching { LiveInputSession(display, SystemClock.uptimeMillis(), requireActivityGuard = true,
            maxHoldMs = maxHoldMs, maxIdleMs = if (args.size == 2) 4_000L else null,
            windowPermits = { points -> windowGuard?.permits(points) ?: true },
            inject = injector::inject) }.getOrNull() ?: run { windowGuard?.close(); return }
        val watchdog = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "touch-watchdog").apply { isDaemon = true } }
        watchdog.scheduleAtFixedRate({
            val activity = LiveForegroundActivity.digestFor(target)
            if (session.expire(SystemClock.uptimeMillis(), if (activity != null) currentDisplay() else null, activity)) {
                System.out.println("ERROR")
                System.out.flush()
                exitProcess(2)
            }
        }, 1, 1, TimeUnit.SECONDS)
        try {
            println("READY 1 ${display.width} ${display.height} ${display.rotation}")
            System.out.flush()
            while (true) {
                val line = readLineBounded(System.`in`) ?: break
                val activity = LiveForegroundActivity.digestFor(target)
                val eventTime = SystemClock.uptimeMillis()
                val result = session.handle(line, if (activity != null) currentDisplay() else null, eventTime, activity)
                val sequence = line.split(' ').getOrNull(1)?.takeIf { it.length <= 6 && it.all(Char::isDigit) } ?: "0"
                when (result) {
                    LiveInputSession.Result.OK -> {
                        val motion = line.startsWith("DOWN ") || line.startsWith("MOVE ") || line.startsWith("UP ")
                        if (args.size == 2 && args[1] == "timedgesture" && motion) println("OK $sequence $eventTime")
                        else println("OK $sequence")
                    }
                    LiveInputSession.Result.STOPPED -> { println("STOPPED $sequence"); System.out.flush(); return }
                    LiveInputSession.Result.FAILED -> { println("ERROR $sequence"); System.out.flush(); return }
                }
                System.out.flush()
            }
        } finally {
            watchdog.shutdownNow()
            session.close(SystemClock.uptimeMillis())
            windowGuard?.close()
        }
    }

    private fun runMulti(target: String, display: LiveInputSession.Display, injector: InputInjector, windowGuard: LivePeerWindowGuard) {
        val timing = LiveMultiTiming()
        val session = LiveMultiInputSession(display, SystemClock.uptimeMillis(),
            { points -> timing.measure(LiveMultiTiming.Stage.PEER_WINDOW) { windowGuard.permits(points) } },
            { action, index, pointers, downAt, now -> timing.measure(LiveMultiTiming.Stage.PEER_INJECT) {
                injector.injectMulti(action, index, pointers, downAt, now)
            } })
        val watchdog = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "multi-touch-watchdog").apply { isDaemon = true } }
        watchdog.scheduleAtFixedRate({
            val activity = LiveForegroundActivity.digestFor(target)
            if (session.expire(SystemClock.uptimeMillis(), if (activity != null) currentDisplay() else null, activity)) {
                println("ERROR"); System.out.flush(); exitProcess(2)
            }
        }, 1, 1, TimeUnit.SECONDS)
        var wireSequence = 1L
        var eventSequence = 1L
        try {
            println("READY 2 2 ${display.width} ${display.height} ${display.rotation}")
            System.out.flush()
            while (true) {
                val line = readLineBounded(System.`in`) ?: break
                val command = LiveMultiProtocol.parse(line)
                if (command == null || command.sequence != wireSequence) { println("ERROR 0"); System.out.flush(); return }
                wireSequence++
                val now = SystemClock.uptimeMillis()
                val activity = timing.measure(LiveMultiTiming.Stage.PEER_ACTIVITY) { LiveForegroundActivity.digestFor(target) }
                val current = if (activity != null) currentDisplay() else null
                val accepted = when (command) {
                    is LiveMultiProtocol.Command.Check -> session.checkActivity(command.digest, activity)
                    is LiveMultiProtocol.Command.Ping -> !session.expire(now, current, activity)
                    is LiveMultiProtocol.Command.Stop -> {
                        val stopped = session.close(now)
                        println("${if (stopped) "STOPPED" else "ERROR"} ${command.sequence}")
                        System.out.flush()
                        return
                    }
                    is LiveMultiProtocol.Command.Motion -> session.handle(eventSequence++, command.action, command.actionIndex,
                        command.pointers, now, current, activity)
                }
                println("${if (accepted) "OK" else "ERROR"} ${command.sequence}")
                System.out.flush()
                if (!accepted) return
            }
        } finally {
            watchdog.shutdownNow()
            session.close(SystemClock.uptimeMillis())
            windowGuard.close()
            timing.report()
        }
    }

    private fun displayForTarget(target: String): LiveInputSession.Display? =
        if (LiveForegroundActivity.digestFor(target) != null) currentDisplay() else null

    internal fun readLineBounded(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val value = input.read()
            if (value == -1) return null
            if (value == '\n'.code) return line.toString()
            if (value !in 32..126 || line.length >= LiveInputSession.MAX_LINE) return null
            line.append(value.toChar())
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun currentDisplay(): LiveInputSession.Display? = runCatching {
        val clazz = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val manager = clazz.getMethod("getInstance").invoke(null) ?: return null
        val display = clazz.getMethod("getRealDisplay", Int::class.javaPrimitiveType).invoke(manager, 0) as? Display ?: return null
        @Suppress("DEPRECATION") val size = Point().also(display::getRealSize)
        LiveInputSession.Display(size.x, size.y, display.rotation)
    }.getOrNull()

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private class InputInjector {
        private val manager: Any
        private val method: java.lang.reflect.Method

        init {
            val type = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }
                .getOrElse { Class.forName("android.hardware.input.InputManager") }
            manager = type.getDeclaredMethod("getInstance").invoke(null) ?: error("Input manager unavailable")
            method = type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        }

        fun inject(action: LiveInputSession.Action, x: Int, y: Int, downAt: Long, now: Long): Boolean {
            val type = when (action) {
                LiveInputSession.Action.DOWN -> MotionEvent.ACTION_DOWN
                LiveInputSession.Action.MOVE -> MotionEvent.ACTION_MOVE
                LiveInputSession.Action.UP -> MotionEvent.ACTION_UP
                LiveInputSession.Action.CANCEL -> MotionEvent.ACTION_CANCEL
            }
            val event = MotionEvent.obtain(downAt, now, type, x.toFloat(), y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { method.invoke(manager, event, 2) == true } finally { event.recycle() }
        }

        fun injectMulti(action: LiveMultiPointerTracker.Action, index: Int, pointers: List<LiveMultiPointerTracker.Pointer>, downAt: Long, now: Long): Boolean {
            val event = LiveMultiMotionEvent.obtain(action, index, pointers, downAt, now)
            return try { method.invoke(manager, event, 2) == true } finally { event.recycle() }
        }
    }
}
