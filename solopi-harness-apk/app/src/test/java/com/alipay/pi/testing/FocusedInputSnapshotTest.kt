package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.alipay.pi.service.accessibility.UiLocator

class FocusedInputSnapshotTest {
    private val node = """<node focused="true" enabled="true" password="false" class="android.widget.EditText" package="test.app" resource-id="id/a" content-desc="input" bounds="[0,10][100,60]" text="hello &amp; world"/>"""

    @Test fun acceptsOnlyOneKnownEditableNonPasswordFocus() {
        val result = FocusedInputSnapshot.parse("<hierarchy>$node</hierarchy>")
        assertEquals("hello & world", result?.text)
        assertNull(FocusedInputSnapshot.parse("<hierarchy>$node$node</hierarchy>"))
        assertNull(FocusedInputSnapshot.parse("<hierarchy>${node.replace("password=\"false\"", "password=\"true\"")}</hierarchy>"))
        assertNull(FocusedInputSnapshot.parse("<hierarchy>${node.replace("focused=\"true\"", "focused=\"false\"")}</hierarchy>"))
        assertNull(FocusedInputSnapshot.parse("<!DOCTYPE hierarchy><hierarchy>$node</hierarchy>"))
    }

    @Test fun selectedNodeMustBeKnownNonPasswordAndMatchFocusedIdentity() {
        fun selected(xml: String) = UiLocator.parseXml("<hierarchy>$xml</hierarchy>")?.let(FocusedInputSnapshot::fromNode)
        val before = selected(node)
        assertEquals(FocusedInputSnapshot.parse("<hierarchy>$node</hierarchy>"), before)
        assertNull(selected(node.replace("password=\"false\"", "password=\"true\"")))
        assertNull(selected(node.replace("password=\"false\"", "")))
        assertNull(selected(node.replace("enabled=\"true\"", "enabled=\"false\"")))
    }

    @Test fun movedFocusRequiresStableIdentityAndUniqueTreeOccurrence() {
        val original = requireNotNull(FocusedInputSnapshot.parse("<hierarchy>$node</hierarchy>"))
        val moved = original.copy(bounds = "[0,20][100,70]")
        assertFalse(original.sameTarget(moved))
        assertTrue(original.sameStableIdentity(moved))
        assertFalse(original.sameStableIdentity(moved.copy(text = "changed")))
        assertFalse(original.copy(resourceId = "", description = "").sameStableIdentity(moved.copy(resourceId = "", description = "")))
        val root = requireNotNull(UiLocator.parseXml("<hierarchy>$node</hierarchy>"))
        assertEquals(1, FocusedInputSnapshot.countStableIdentity(root, original))
        val duplicate = requireNotNull(UiLocator.parseXml("<hierarchy><node class=\"Root\">$node$node</node></hierarchy>"))
        assertEquals(2, FocusedInputSnapshot.countStableIdentity(duplicate, original))
    }
}
