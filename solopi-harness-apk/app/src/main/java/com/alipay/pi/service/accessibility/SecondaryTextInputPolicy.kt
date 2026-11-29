package com.alipay.pi.service.accessibility

internal data class FocusedInputState(
    val focused: Boolean,
    val editable: Boolean,
    val enabled: Boolean,
    val visible: Boolean,
    val password: Boolean,
    val sameWindow: Boolean,
    val samePackage: Boolean,
)

internal object SecondaryTextInputPolicy {
    fun eligible(state: FocusedInputState): Boolean = state.focused && state.editable && state.enabled &&
        state.visible && !state.password && state.sameWindow && state.samePackage

    fun unsafe(state: FocusedInputState): Boolean = !state.sameWindow || !state.samePackage || state.password ||
        (state.editable && !eligible(state))

    fun verified(requested: String, actual: CharSequence?, showingHint: Boolean): Boolean =
        if (requested.isEmpty()) actual?.isEmpty() == true || showingHint
        else !showingHint && actual?.toString() == requested

    fun canTryUnseenAfterUnfocusedLookup(
        hasPoint: Boolean,
        focus: FocusedInputState,
        target: InputCandidate<*>,
    ): Boolean = hasPoint && !focus.focused && !focus.editable && !focus.password &&
        focus.sameWindow && focus.samePackage && target is InputCandidate.Missing
}

internal sealed class InputCandidate<out T> {
    data class Found<T>(val node: T) : InputCandidate<T>()
    data object Missing : InputCandidate<Nothing>()
    data object Unsafe : InputCandidate<Nothing>()
}

/** Consumes every visited node except the sole returned candidate. */
internal fun <T : Any> uniqueInputCandidate(
    root: T,
    children: (T, Int) -> List<T>?,
    eligible: (T) -> Boolean,
    release: (T) -> Unit,
    maxNodes: Int = 500,
    unsafe: (T) -> Boolean = { false },
): InputCandidate<T> {
    require(maxNodes > 0)
    val queue = ArrayDeque<T>()
    queue.add(root)
    var candidate: T? = null
    var visited = 0
    var complete = true
    try {
        while (queue.isNotEmpty()) {
            if (++visited > maxNodes) { complete = false; break }
            val node = queue.removeFirst()
            var retained = false
            try {
                if (unsafe(node)) { complete = false; break }
                if (eligible(node)) {
                    if (visited == 1) {
                        retained = true
                        return InputCandidate.Found(node)
                    }
                    if (candidate != null) { complete = false; break }
                    candidate = node
                    retained = true
                }
                val remaining = maxNodes - visited - queue.size
                val descendants = children(node, remaining)
                if (descendants == null) { complete = false; break }
                if (descendants.size > remaining) {
                    descendants.forEach(release)
                    complete = false
                    break
                }
                queue.addAll(descendants)
            } finally {
                if (!retained) release(node)
            }
        }
        if (!complete) return InputCandidate.Unsafe
        val found = candidate ?: return InputCandidate.Missing
        candidate = null
        return InputCandidate.Found(found)
    } finally {
        candidate?.let(release)
        queue.forEach(release)
    }
}
