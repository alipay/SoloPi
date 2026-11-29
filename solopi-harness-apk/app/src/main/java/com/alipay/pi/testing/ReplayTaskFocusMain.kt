package com.alipay.pi.testing

import android.annotation.SuppressLint
import android.content.ComponentName
import android.os.Process
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Display

/** ADB shell helper: focus one existing, verified task without launching or clearing it. */
internal object ReplayTaskFocusMain {
    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() != 2000 || args.size !in 2..3 || (args.size == 3 && args[2] != "verify") || args[0].length > 255 ||
            !Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(args[0])) return
        val userId = args[1].toIntOrNull()?.takeIf { it in 0..9999 } ?: return
        if (runCatching { focus(args[0], userId, args.size == 3) }
                .onFailure { android.util.Log.w("ReplayTaskFocus", "helper exception=${it.javaClass.simpleName} cause=${it.cause?.javaClass?.simpleName}") }
                .getOrDefault(false)) println("OK") else println("UNAVAILABLE")
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun focus(target: String, userId: Int, verifyOnly: Boolean): Boolean {
        val currentUser = Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null) as? Int
            ?: return false
        if (currentUser != userId) return false
        val legacy = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        val managerClass = if (legacy) "android.app.ActivityManager" else "android.app.ActivityTaskManager"
        val manager = Class.forName(managerClass).getMethod("getService").invoke(null) ?: return false
        val getTasks = manager.javaClass.methods.firstOrNull { method ->
            method.name == "getTasks" && method.parameterTypes.size in 1..4 &&
                method.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType &&
                method.parameterTypes.drop(1).all { it == Boolean::class.javaPrimitiveType || it == Int::class.javaPrimitiveType }
        } ?: return false
        fun tasks(): List<ReplayTaskPolicy.Task> {
            val parameters = getTasks.parameterTypes.mapIndexed { i, type ->
                (if (i == 0) 100 else if (type == Boolean::class.javaPrimitiveType) false else if (legacy) 0 else Display.INVALID_DISPLAY) as Any
            }.toTypedArray()
            val rows = getTasks.invoke(manager, *parameters) as? List<*> ?: error("Task list unavailable")
            if (legacy) {
                val stacks = manager.javaClass.getMethod("getAllStackInfos").invoke(manager) as? List<*>
                    ?: error("Task stacks unavailable")
                val legacyStacks = stacks.filterNotNull().map { stack ->
                    val type = stack.javaClass
                    ReplayTaskPolicy.LegacyStack(type.getField("displayId").getInt(stack),
                        (type.getField("taskIds").get(stack) as IntArray).toList(),
                        (type.getField("taskUserIds").get(stack) as IntArray).toList())
                }
                val legacyTasks = rows.filterNotNull().map { row ->
                    val type = row.javaClass
                    val top = type.getField("topActivity").get(row) as? ComponentName
                    ReplayTaskPolicy.LegacyTask(type.getField("id").getInt(row),
                        type.getField("numRunning").getInt(row) > 0, top?.flattenToString().orEmpty())
                }
                return ReplayTaskPolicy.correlateLegacy(legacyTasks, legacyStacks) ?: error("Task identities unavailable")
            }
            return rows.filterNotNull().map { row ->
                val type = row.javaClass
                val top = type.getField("topActivity").get(row) as? ComponentName
                ReplayTaskPolicy.Task(type.getField("taskId").getInt(row), type.getField("userId").getInt(row),
                    type.getField("displayId").getInt(row), type.getField("isRunning").getBoolean(row), top?.flattenToString().orEmpty())
            }
        }
        if (verifyOnly) {
            val observations = ReplayTaskPolicy.StableObservation<ReplayTaskPolicy.Task>()
            repeat(30) {
                // Code security: confirmation is read-only and requires the current user and primary display.
                val observedTasks = tasks()
                val current = ReplayTaskPolicy.foreground(observedTasks, target, userId)
                if (observations.observe(current)) return true
                SystemClock.sleep(100)
            }
            return false
        }
        // Code security: do not move a task unless its identity, user, display and uniqueness are established.
        val observedTasks = tasks()
        val selected = ReplayTaskPolicy.select(observedTasks, target, userId) ?: return false
        val beforeTasks = tasks()
        val before = ReplayTaskPolicy.select(beforeTasks, target, userId)
        if (before == null) return false
        if (before != selected) { android.util.Log.w("ReplayTaskFocus", "selection changed"); return false }
        if (legacy) {
            manager.javaClass.getMethod("moveTaskToFront", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Bundle::class.java).invoke(manager, selected.id, 0, null)
        } else {
            manager.javaClass.getMethod("setFocusedTask", Int::class.javaPrimitiveType).invoke(manager, selected.id)
        }
        val observations = ReplayTaskPolicy.StableObservation<ReplayTaskPolicy.Task>()
        repeat(30) {
            val current = tasks()
            if (!ReplayTaskPolicy.safeDuringFocus(current, selected, target)) return false
            val foreground = ReplayTaskPolicy.foreground(current, target, userId)
            val confirmed = if (ReplayTaskPolicy.select(current, target, userId) == selected && foreground == selected) selected else null
            if (observations.observe(confirmed)) return true
            SystemClock.sleep(100)
        }
        return false
    }
}
