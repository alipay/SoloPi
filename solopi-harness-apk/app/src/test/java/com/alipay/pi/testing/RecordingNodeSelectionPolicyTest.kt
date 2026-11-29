package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecordingNodeSelectionPolicyTest {
    private val screen = RecordingNodeSelectionPolicy.Bounds(0, 0, 300, 300)
    private val box = RecordingNodeSelectionPolicy.Bounds(10, 10, 100, 100)
    private fun node(bounds: RecordingNodeSelectionPolicy.Bounds, id: String? = null, text: String? = null,
                     description: String? = null, visible: Boolean = true, sensitive: Boolean = false) =
        RecordingNodeSelectionPolicy.Node(bounds, id, text, description, visible, true, sensitive)

    @Test fun choosesSmallestSafeNodeAndStableUniqueId() {
        val parent = node(screen, id = "app:id/root")
        val target = node(box, id = "app:id/title", text = "Title")
        val selected = RecordingNodeSelectionPolicy.select(listOf(parent, target), 30, 30)
        assertEquals(target, selected?.node)
        assertEquals("app:id/title", selected?.locator?.get("resource_id"))
        assertEquals(true, selected?.locator?.get("legacy_node"))
    }

    @Test fun rejectsSensitiveOverlapAndEqualSizedAmbiguity() {
        val target = node(box, text = "Title")
        assertNull(RecordingNodeSelectionPolicy.select(listOf(target, node(screen, sensitive = true)), 30, 30))
        assertNull(RecordingNodeSelectionPolicy.select(listOf(target, node(box, id = "other")), 30, 30))
        assertNull(RecordingNodeSelectionPolicy.select(listOf(target), 200, 200))
    }

    @Test fun refusesDuplicateLocatorsIncludingInvisibleAndCrossFieldMatches() {
        val target = node(box, text = "Title")
        assertNull(RecordingNodeSelectionPolicy.select(listOf(target, node(screen, description = "Title", visible = false)), 30, 30))
        val selected = RecordingNodeSelectionPolicy.select(listOf(target.copy(description = "Unique"),
            node(screen, text = "Title", visible = false)), 30, 30)
        assertEquals("Unique", selected?.locator?.get("desc"))
    }

    @Test fun sameSizedParentAndChildSelectsInnermostOnlyWhenUnambiguous() {
        val parent = node(box, id = "app:id/parent")
        val child = node(box, id = "app:id/child").copy(parentIndex = 0)
        assertEquals(child, RecordingNodeSelectionPolicy.selectForMenu(listOf(parent, child), 30, 30)?.selection?.node)
        assertNull(RecordingNodeSelectionPolicy.selectForMenu(listOf(parent, child.copy(parentIndex = -1)), 30, 30))
        assertNull(RecordingNodeSelectionPolicy.selectForMenu(listOf(parent, child.copy(sensitive = true)), 30, 30))
        assertEquals(parent, RecordingNodeSelectionPolicy.selectForMenu(listOf(parent, child.copy(resourceId = null)), 30, 30)?.selection?.node)
    }

    @Test fun scrollSelectionUsesTheInnermostSafeScrollableContainer() {
        val outer = node(screen, id = "app:id/outer").copy(scrollable = true)
        val inner = node(box, id = "app:id/inner").copy(scrollable = true, parentIndex = 0)
        val label = node(RecordingNodeSelectionPolicy.Bounds(20, 20, 40, 40), text = "Item")
        assertEquals(inner, RecordingNodeSelectionPolicy.selectScrollable(listOf(outer, inner, label), 30, 30)?.node)
        assertNull(RecordingNodeSelectionPolicy.selectScrollable(listOf(outer, inner, label.copy(sensitive = true)), 30, 30))
        assertNull(RecordingNodeSelectionPolicy.selectScrollable(listOf(inner, inner.copy(resourceId = "other")), 30, 30))
        assertNull(RecordingNodeSelectionPolicy.selectScrollable(listOf(outer, inner.copy(parentIndex = -1), label), 30, 30))
        val nestedSameSize = outer.copy(resourceId = "app:id/same-size", parentIndex = 0)
        assertEquals(nestedSameSize, RecordingNodeSelectionPolicy.selectScrollable(listOf(outer, nestedSameSize), 30, 30)?.node)
        assertNull(RecordingNodeSelectionPolicy.selectScrollable(listOf(outer, nestedSameSize.copy(parentIndex = -1)), 30, 30))
    }

    @Test fun menuFallsBackOnlyToSafeScrollableContainer() {
        val container = node(screen, id = "app:id/list").copy(scrollable = true)
        val label = node(box, text = "Repeated").copy(parentIndex = 0)
        val duplicate = node(RecordingNodeSelectionPolicy.Bounds(110, 10, 200, 100), text = "Repeated").copy(parentIndex = 0)
        val chosen = RecordingNodeSelectionPolicy.selectForMenu(listOf(container, label, duplicate), 30, 30)
        assertEquals(container, chosen?.selection?.node)
        assertEquals(true, chosen?.onlyScrollable)
        assertNull(RecordingNodeSelectionPolicy.selectForMenu(listOf(container, label.copy(sensitive = true), duplicate), 30, 30))
        val unique = RecordingNodeSelectionPolicy.selectForMenu(listOf(container, label), 30, 30)
        assertEquals(label, unique?.selection?.node)
        assertEquals(false, unique?.onlyScrollable)
    }

    @Test fun repeatedChildUsesUniqueNonScrollableParentBeforeScrollFallback() {
        val list = node(screen, id = "app:id/list").copy(scrollable = true)
        val row = node(box, id = "app:id/row").copy(parentIndex = 0)
        val child = node(RecordingNodeSelectionPolicy.Bounds(15, 15, 60, 60), text = "Repeated").copy(parentIndex = 1)
        val other = node(RecordingNodeSelectionPolicy.Bounds(120, 10, 180, 80), text = "Repeated").copy(parentIndex = 0)
        val selection = RecordingNodeSelectionPolicy.selectForMenu(listOf(list, row, child, other), 30, 30)
        assertEquals(row, selection?.selection?.node)
        assertEquals(false, selection?.onlyScrollable)
        assertNull(RecordingNodeSelectionPolicy.select(listOf(list, row.copy(resourceId = null), child, other), 30, 30))
    }
}
