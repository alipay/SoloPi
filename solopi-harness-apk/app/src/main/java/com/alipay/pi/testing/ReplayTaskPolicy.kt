package com.alipay.pi.testing

/** Select only one running target task for the calling user on the primary display. */
internal object ReplayTaskPolicy {
    data class Task(val id: Int, val userId: Int, val displayId: Int, val running: Boolean, val topComponent: String)
    data class LegacyTask(val id: Int, val running: Boolean, val topComponent: String)
    data class LegacyStack(val displayId: Int, val taskIds: List<Int>, val taskUserIds: List<Int>)

    class StableObservation<T : Any> {
        private var previous: T? = null
        private var count = 0

        fun observe(value: T?): Boolean {
            count = if (value != null && value == previous) count + 1 else if (value != null) 1 else 0
            previous = value
            return count >= 5
        }
    }

    fun correlateLegacy(tasks: List<LegacyTask>, stacks: List<LegacyStack>): List<Task>? {
        if (tasks.size >= 100 || stacks.size >= 100) return null
        val identities = mutableMapOf<Int, Pair<Int, Int>>()
        for (stack in stacks) {
            if (stack.taskIds.size != stack.taskUserIds.size || stack.taskIds.size >= 100) return null
            for (index in stack.taskIds.indices) {
                val id = stack.taskIds[index]
                if (identities.put(id, stack.taskUserIds[index] to stack.displayId) != null || identities.size >= 100) return null
            }
        }
        if (tasks.map { it.id }.distinct().size != tasks.size) return null
        return tasks.map { task ->
            val identity = identities[task.id]
            Task(task.id, identity?.first ?: -1, identity?.second ?: -1, task.running, task.topComponent)
        }
    }

    fun select(tasks: List<Task>, target: String, userId: Int): Task? {
        if (tasks.size >= 100 || userId < 0) return null
        return tasks.filter {
            it.id >= 0 && it.running && it.userId == userId && it.displayId == 0 &&
                it.topComponent.substringBefore('/') == target && '/' in it.topComponent
        }.singleOrNull()
    }

    fun foreground(tasks: List<Task>, target: String, userId: Int): Task? {
        if (tasks.size >= 100 || userId < 0) return null
        return tasks.firstOrNull()?.takeIf {
            it.id >= 0 && it.running && it.userId == userId && it.displayId == 0 &&
                it.topComponent.substringBefore('/') == target && '/' in it.topComponent
        }
    }

    /** Allow a task to be temporarily absent during a focus transition, but reject conflicting identity. */
    fun safeDuringFocus(tasks: List<Task>, selected: Task, target: String): Boolean {
        if (tasks.size >= 100 || tasks.map { it.id }.distinct().size != tasks.size) return false
        if (tasks.any { it.topComponent.substringBefore('/') == target && it.id != selected.id }) return false
        val original = tasks.firstOrNull { it.id == selected.id } ?: return true
        return original.userId == selected.userId && original.displayId == selected.displayId &&
            original.topComponent == selected.topComponent
    }
}
