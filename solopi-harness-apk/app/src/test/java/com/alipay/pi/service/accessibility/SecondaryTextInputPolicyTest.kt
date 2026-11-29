package com.alipay.pi.service.accessibility

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryTextInputPolicyTest {
    private val eligible = FocusedInputState(true, true, true, true, false, true, true)

    @Test fun rejectsUnsafeOrStaleFocus() {
        assertTrue(SecondaryTextInputPolicy.eligible(eligible))
        listOf(
            eligible.copy(focused = false), eligible.copy(editable = false), eligible.copy(enabled = false),
            eligible.copy(visible = false), eligible.copy(password = true), eligible.copy(sameWindow = false),
            eligible.copy(samePackage = false),
        ).forEach { assertFalse(SecondaryTextInputPolicy.eligible(it)) }
    }

    @Test fun unsafeCandidatesNeverPermitUnseenFallback() {
        listOf(
            eligible.copy(focused = false), eligible.copy(enabled = false), eligible.copy(visible = false),
            eligible.copy(password = true), eligible.copy(sameWindow = false), eligible.copy(samePackage = false),
            eligible.copy(editable = false, password = true),
        ).forEach { assertTrue(SecondaryTextInputPolicy.unsafe(it)) }
        assertFalse(SecondaryTextInputPolicy.unsafe(eligible))
        assertFalse(SecondaryTextInputPolicy.unsafe(eligible.copy(editable = false)))
    }

    @Test fun coordinateFallbackRequiresUnfocusedNonEditableNodeAndCompleteEmptyTree() {
        val focus = FocusedInputState(false, false, true, true, false, true, true)
        assertTrue(SecondaryTextInputPolicy.canTryUnseenAfterUnfocusedLookup(true, focus, InputCandidate.Missing))
        listOf(
            focus.copy(focused = true), focus.copy(editable = true), focus.copy(password = true),
            focus.copy(sameWindow = false), focus.copy(samePackage = false),
        ).forEach { assertFalse(SecondaryTextInputPolicy.canTryUnseenAfterUnfocusedLookup(true, it, InputCandidate.Missing)) }
        assertFalse(SecondaryTextInputPolicy.canTryUnseenAfterUnfocusedLookup(false, focus, InputCandidate.Missing))
        assertFalse(SecondaryTextInputPolicy.canTryUnseenAfterUnfocusedLookup(true, focus, InputCandidate.Unsafe))
        assertFalse(SecondaryTextInputPolicy.canTryUnseenAfterUnfocusedLookup(true, focus, InputCandidate.Found("field")))
    }

    @Test fun requiresExactReadbackWithoutHint() {
        assertTrue(SecondaryTextInputPolicy.verified("余亮", "余亮", false))
        assertFalse(SecondaryTextInputPolicy.verified("余亮", "余", false))
        assertFalse(SecondaryTextInputPolicy.verified("余亮", null, false))
        assertFalse(SecondaryTextInputPolicy.verified("余亮", "余亮", true))
    }

    @Test fun emptyTextMayShowPlaceholder() {
        assertTrue(SecondaryTextInputPolicy.verified("", "", false))
        assertTrue(SecondaryTextInputPolicy.verified("", "搜索", true))
        assertFalse(SecondaryTextInputPolicy.verified("", null, false))
        assertFalse(SecondaryTextInputPolicy.verified("", "旧内容", false))
    }

    private class Node(val name: String, val input: Boolean = false, var children: List<Node>? = emptyList(), val unsafe: Boolean = false)

    private fun select(root: Node, released: MutableList<Node>, maxNodes: Int = 500): InputCandidate<Node> =
        uniqueInputCandidate(root, { node, remaining -> node.children?.takeIf { it.size <= remaining } },
            { it.input }, released::add, maxNodes, { it.unsafe })

    @Test fun focusedEditableRootDoesNotInspectUnrelatedChildren() {
        val root = Node("focused-input", input = true, children = null)
        val released = mutableListOf<Node>()
        assertSame(root, (select(root, released) as InputCandidate.Found).node)
        assertTrue(released.isEmpty())
    }

    @Test fun findsOnlyFocusedEditableDescendantAndReleasesOtherNodes() {
        val input = Node("input", input = true)
        val decoration = Node("decoration")
        val root = Node("focus", children = listOf(decoration, Node("container", children = listOf(input))))
        val released = mutableListOf<Node>()
        assertSame(input, (select(root, released) as InputCandidate.Found).node)
        assertEquals(setOf("focus", "decoration", "container"), released.map { it.name }.toSet())
        assertEquals(3, released.size)
    }

    @Test fun ambiguousCandidatesAreRejectedAndReleased() {
        val first = Node("first", input = true)
        val second = Node("second", input = true)
        val pending = Node("pending")
        val root = Node("focus", children = listOf(first, second, pending))
        val released = mutableListOf<Node>()
        assertEquals(InputCandidate.Unsafe, select(root, released))
        assertEquals(setOf("focus", "first", "second", "pending"), released.map { it.name }.toSet())
        assertEquals(4, released.size)
    }

    @Test fun incompleteOrOversizedTraversalCannotReturnCandidate() {
        for ((root, limit) in listOf(
            Node("focus", children = listOf(Node("input", input = true), Node("unavailable", children = null))) to 500,
            Node("focus", children = listOf(Node("input", input = true), Node("extra"))) to 2,
        )) {
            val released = mutableListOf<Node>()
            assertEquals(InputCandidate.Unsafe, select(root, released, maxNodes = limit))
            val expected = if (limit == 2) 1 else 3
            assertEquals(expected, released.size)
            assertEquals(expected, released.toSet().size)
        }
    }

    @Test fun traversalDoesNotLoadChildrenBeyondRemainingBudget() {
        val root = Node("focus", children = listOf(Node("one"), Node("two")))
        var childBudget = -1
        val released = mutableListOf<Node>()
        val result = uniqueInputCandidate(root, { node, remaining ->
            childBudget = remaining
            node.children?.takeIf { it.size <= remaining }
        }, { it.input }, released::add, maxNodes = 2)
        assertEquals(InputCandidate.Unsafe, result)
        assertEquals(1, childBudget)
        assertEquals(listOf(root), released)
    }

    @Test fun completeTreeWithoutInputIsMissingButUnsafeNodeIsNot() {
        val released = mutableListOf<Node>()
        assertEquals(InputCandidate.Missing, select(Node("focus", children = listOf(Node("label"))), released))
        released.clear()
        val hiddenPassword = Node("password", unsafe = true)
        assertEquals(InputCandidate.Unsafe, select(Node("focus", children = listOf(hiddenPassword)), released))
        assertEquals(setOf("focus", "password"), released.map { it.name }.toSet())
    }

    @Test fun candidateIsReleasedWhenTraversalFindsAnUnsafeNode() {
        val input = Node("input", input = true)
        val unsafe = Node("other-window", unsafe = true)
        val released = mutableListOf<Node>()
        assertEquals(InputCandidate.Unsafe, select(Node("focus", children = listOf(input, unsafe)), released))
        assertEquals(setOf("focus", "input", "other-window"), released.map { it.name }.toSet())
        assertEquals(3, released.size)
    }
}
