package com.alipay.pi.testing

/** Pure selection rules for a bounded snapshot of the current target window. */
internal object RecordingNodeSelectionPolicy {
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val valid: Boolean get() = left >= 0 && top >= 0 && right > left && bottom > top
        fun contains(x: Int, y: Int): Boolean = valid && x >= left && x < right && y >= top && y < bottom
        val area: Long get() = (right.toLong() - left) * (bottom.toLong() - top)
    }
    data class Node(
        val bounds: Bounds,
        val resourceId: String?,
        val text: String?,
        val description: String?,
        val visible: Boolean,
        val enabled: Boolean,
        // Includes sensitive ancestors, not just the node itself.
        val sensitive: Boolean,
        val scrollable: Boolean = false,
        val parentIndex: Int = -1
    )
    data class Selection(val node: Node, val locator: Map<String, Any?>)
    data class MenuSelection(val selection: Selection, val onlyScrollable: Boolean)

    fun selectForMenu(nodes: List<Node>, x: Int, y: Int): MenuSelection? {
        select(nodes, x, y)?.let { return MenuSelection(it, false) }
        return selectScrollable(nodes, x, y)?.let { MenuSelection(it, true) }
    }

    fun select(nodes: List<Node>, x: Int, y: Int): Selection? = selectAt(nodes, x, y, false)

    fun selectScrollable(nodes: List<Node>, x: Int, y: Int): Selection? = selectAt(nodes, x, y, true)

    private fun selectAt(nodes: List<Node>, x: Int, y: Int, scrollable: Boolean): Selection? {
        if (nodes.isEmpty() || nodes.size > 10_000 || x < 0 || y < 0) return null
        val atPoint = nodes.filter { it.visible && it.bounds.contains(x, y) }
        if (atPoint.any { it.sensitive }) return null
        val candidates = atPoint.filter { it.enabled && !it.sensitive && (!scrollable || it.scrollable) }
        val smallest = candidates.minOfOrNull { it.bounds.area } ?: return null
        val smallestNodes = candidates.filter { it.bounds.area == smallest }
        val selected = smallestNodes.singleOrNull() ?: run {
            val indexes = java.util.IdentityHashMap<Node, Int>()
            nodes.forEachIndexed { index, node -> indexes[node] = index }
            fun hasAncestor(child: Node, ancestor: Node): Boolean {
                val childIndex = indexes[child] ?: return false
                val targetIndex = indexes[ancestor] ?: return false
                var current = childIndex
                repeat(100) {
                    val parent = nodes[current].parentIndex
                    if (parent < 0 || parent >= current) return false
                    if (parent == targetIndex) return true
                    current = parent
                }
                return false
            }
            smallestNodes.singleOrNull { candidate ->
                smallestNodes.all { it === candidate || hasAncestor(candidate, it) }
            } ?: return null
        }
        if (scrollable && candidates.size > 1) {
            val indexes = java.util.IdentityHashMap<Node, Int>()
            nodes.forEachIndexed { index, node -> indexes[node] = index }
            val selectedIndex = indexes[selected] ?: return null
            val ancestors = mutableSetOf<Int>()
            var parent = selected.parentIndex
            while (parent >= 0) {
                if (parent >= nodes.size || parent >= selectedIndex || !ancestors.add(parent) || ancestors.size > 100) return null
                parent = nodes[parent].parentIndex
            }
            if (candidates.any { it !== selected && indexes[it] !in ancestors }) return null
        }

        fun unique(value: String?, matches: (Node, String) -> Boolean): String? {
            val candidate = value?.takeIf { it.isNotBlank() && it.length <= 4096 } ?: return null
            return candidate.takeIf { nodes.count { node -> matches(node, candidate) } == 1 }
        }
        fun locatorFor(node: Node): Map<String, Any?>? {
            val id = unique(node.resourceId) { candidate, value -> candidate.resourceId == value }
            val desc = unique(node.description) { candidate, value -> candidate.description == value || candidate.text == value }
            val text = unique(node.text) { candidate, value -> candidate.text == value || candidate.description == value }
            return when {
                id != null -> mapOf("resource_id" to id)
                desc != null -> mapOf("desc" to desc)
                text != null -> mapOf("text" to text)
                else -> null
            }
        }
        val selectedIndex = nodes.indexOfFirst { it === selected }
        var index = selectedIndex
        while (index >= 0 && index < nodes.size) {
            val candidate = nodes[index]
            if ((index == selectedIndex || (!scrollable && !candidate.scrollable)) &&
                candidate.visible && candidate.enabled && !candidate.sensitive && candidate.bounds.contains(x, y)) {
                locatorFor(candidate)?.let { return Selection(candidate, it + mapOf("legacy_node" to true, "legacy_accessibility_node" to true)) }
            }
            if (scrollable) break
            val parent = candidate.parentIndex
            if (parent < 0 || parent >= index) break
            index = parent
        }
        return null
    }
}
