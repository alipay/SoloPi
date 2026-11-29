package com.alipay.pi.service.accessibility

import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent

/** Test-only app_process probe for measuring shell-owned continuous input injection. */
object LiveInputProbeMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000) return
        if (args.singleOrNull() == "tasks") {
            val manager = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            manager.javaClass.methods.filter { it.name == "getTasks" }.forEach { method ->
                println(method.toString())
                val params = method.parameterTypes.mapIndexed { index, type ->
                    if (index == 0) 1 else if (type == Boolean::class.javaPrimitiveType) false else 0
                }.toTypedArray()
                runCatching { method.invoke(manager, *params) }.onSuccess { println("tasks=$it") }.onFailure { println("error=${it.javaClass.name}: ${it.message} cause=${it.cause}") }
            }
            return
        }
        val managerClass = Class.forName("android.hardware.input.InputManager")
        val manager = managerClass.getDeclaredMethod("getInstance").invoke(null)
        val inject = managerClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        var downAt = 0L
        var x = 0f
        var y = 0f
        fun send(action: Int): Boolean {
            val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            return try { inject.invoke(manager, event, 2) == true } finally { event.recycle() }
        }
        println("READY")
        try {
            for (line in System.`in`.bufferedReader().lineSequence()) {
                val parts = line.split(' ')
                if (parts.size != 3) break
                x = parts[1].toFloatOrNull() ?: break
                y = parts[2].toFloatOrNull() ?: break
                val action = when (parts[0]) {
                    "DOWN" -> { if (downAt != 0L) break; downAt = SystemClock.uptimeMillis(); MotionEvent.ACTION_DOWN }
                    "MOVE" -> { if (downAt == 0L) break; MotionEvent.ACTION_MOVE }
                    "UP" -> { if (downAt == 0L) break; MotionEvent.ACTION_UP }
                    else -> break
                }
                if (!send(action)) break
                if (action == MotionEvent.ACTION_UP) downAt = 0L
                println("OK")
            }
        } finally {
            if (downAt != 0L) runCatching { send(MotionEvent.ACTION_CANCEL) }
        }
    }
}
