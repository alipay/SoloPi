package com.alipay.pi.service.display

internal data class DisplayTask(
    val id: Int,
    val parentId: Int,
    val userId: Int,
    val displayId: Int,
    val visible: Boolean,
    val packages: Set<String>,
)

internal object BackgroundTaskPolicy {
    sealed class Decision {
        data object NewTask : Decision()
        data object Blocked : Decision()
        data class Move(val task: DisplayTask) : Decision()
    }

    fun decide(tasks: List<DisplayTask>, pkg: String, userId: Int, displayId: Int, launcher: Boolean): Decision {
        val matching = tasks.filter { it.userId == userId && pkg in it.packages && it.displayId != displayId }
        if (matching.isEmpty()) return Decision.NewTask
        if (!launcher || matching.size != 1) return Decision.Blocked
        val task = matching.single()
        return if (task.displayId == 0 && !task.visible && task.parentId == -1) Decision.Move(task)
        else Decision.Blocked
    }

    fun canRestore(recorded: DisplayTask, current: DisplayTask, displayId: Int): Boolean =
        recorded.id == current.id && recorded.userId == current.userId && current.displayId == displayId &&
            recorded.packages.intersect(current.packages).isNotEmpty()

    fun sameTaskToken(recorded: Any?, current: Any?): Boolean = recorded != null && recorded == current

    fun newTaskForCleanup(before: List<DisplayTask>, after: List<DisplayTask>, pkg: String,
                          userId: Int, displayId: Int): DisplayTask? {
        val previousIds = before.mapTo(mutableSetOf()) { it.id }
        val visible = after.filter { it.displayId == displayId && it.visible }
        return visible.singleOrNull()?.takeIf {
            it.id >= 0 && it.id !in previousIds && it.parentId == -1 && it.userId == userId && pkg in it.packages
        }
    }
}
