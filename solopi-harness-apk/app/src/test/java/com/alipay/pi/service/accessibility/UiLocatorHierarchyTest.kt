package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLocatorHierarchyTest {
    @Test fun signedBoundsAreAvailableOnlyToLegacyWait() {
        fun parse(bounds: String, signed: Boolean) = UiLocator.parseXml("""<hierarchy><node class="Label" bounds="$bounds"/></hierarchy>""", signed)?.bounds
        assertNull(parse("[-20,10][0,40]", false))
        val left = requireNotNull(parse("[-20,10][0,40]", true))
        assertEquals("right", PhoneActionSupport.offscreenDirection(PhoneActionSupport.ScreenRect(left.left, left.top, left.right, left.bottom), 100, 200))
        val above = requireNotNull(parse("[10,-20][40,0]", true))
        assertEquals("down", PhoneActionSupport.offscreenDirection(PhoneActionSupport.ScreenRect(above.left, above.top, above.right, above.bottom), 100, 200))
        assertNull(parse("[-20,10][0,40]suffix", true))
        assertNull(parse("[-2147483649,0][1,2]", true))
        assertNull(parse("[20,10][10,40]", true))
        assertNull(parse("[-1000001,0][10,20]", true))
    }
    @Test fun legacyXpathUsesNormalizedWebViewTextWithoutChangingOrdinaryXpath() {
        val root = UiLocator.UiNode(className = "Root")
        val web = UiLocator.UiNode(className = "android.webkit.WebView", parent = root)
        val first = UiLocator.UiNode(className = "Label", text = "first", description = "different", parent = web)
        val second = UiLocator.UiNode(className = "Label", description = "second", parent = web)
        val native = UiLocator.UiNode(className = "Label", text = "first", description = "different", parent = root)
        root.children.addAll(listOf(web, native)); web.children.addAll(listOf(first, second))
        val query = UiLocator.NodeQuery(xpath = "//Label[@description='first']")
        assertSame(first, UiLocator.bestLegacyMatches(root, query).single())
        assertTrue(UiLocator.findNodeByXpath(query.xpath!!, root).isEmpty())
        assertTrue(UiLocator.bestLegacyMatches(root, query.copy(accessibilityNode = false)).isEmpty())
        assertSame(second, UiLocator.bestLegacyMatches(root, query.copy(xpath = "//Label[@text='second']")).single())
        assertSame(second, UiLocator.bestLegacyMatches(root, query.copy(xpath = "/Root/android.webkit.WebView/Label[2]")).single())
        assertSame(native, UiLocator.bestLegacyMatches(root, query.copy(xpath = "/Root/Label[@description='different']")).single())
    }
    @Test fun legacyWebViewNormalizesTextForSelfExtraAndAssistant() {
        val root = UiLocator.UiNode(className = "Root")
        val web = UiLocator.UiNode(className = "android.webkit.WebView", parent = root)
        val row = UiLocator.UiNode(className = "Row", parent = web)
        val child = UiLocator.UiNode(className = "Label", text = "chosen", description = "other", parent = row)
        val native = UiLocator.UiNode(className = "Label", text = "chosen", description = "other", parent = root)
        root.children.addAll(listOf(web, native)); web.children.add(row); row.children.add(child)
        val query = UiLocator.NodeQuery(className = "Label", text = "chosen", description = "chosen")
        assertSame(child, UiLocator.bestLegacyMatches(root, query).single())
        assertSame(child, UiLocator.bestLegacyMatches(root, query.copy(description = null,
            extraFields = mapOf("description" to "chosen"))).single())
        val assistant = UiLocator.AssistantNode("Label", null, "chosen", "chosen", 1)
        assertSame(row, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(assistant))).single())
        assertTrue(UiLocator.bestLegacyMatches(root, query.copy(accessibilityNode = false)).isEmpty())
    }

    @Test fun legacyWebViewUsesDescriptionWhenTextIsEmpty() {
        val root = UiLocator.UiNode(className = "Root")
        val web = UiLocator.UiNode(className = "android.webkit.WebView", parent = root)
        val child = UiLocator.UiNode(className = "Label", description = "description", parent = web)
        root.children.add(web); web.children.add(child)
        val query = UiLocator.NodeQuery(className = "Label", text = "description", description = "description")
        assertSame(child, UiLocator.bestLegacyMatches(root, query).single())
        assertTrue(UiLocator.bestLegacyMatches(root, query.copy(accessibilityNode = false)).isEmpty())
    }
    @Test fun xpathRejectsTripleSlashWithoutDiscardingPredicates() {
        val node = UiLocator.UiNode(className = "Button", text = "safe")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(node))
        assertFalse(UiLocator.isValidXpath("///Button"))
        assertFalse(UiLocator.isValidXpath("/Root///Button[@text='safe']"))
        assertTrue(UiLocator.findNodeByXpath("/Root///Button[@text='safe']", root).isEmpty())
        assertTrue(UiLocator.isValidXpath("/Root/Button[@text='safe']"))
        assertSame(node, UiLocator.findNodeByXpath("//Button[@text='safe']", root).single())
        assertTrue(UiLocator.isValidXpath("//Button[@text='a///b']"))
    }
    @Test fun legacySearchSwipeRequiresExactlyOneVisibleEnabledViewportCoveringBothPoints() {
        val rect = UiLocator.Rect(0, 0, 100, 200)
        val root = UiLocator.UiNode(bounds = rect)
        assertFalse(UiLocator.legacyScrollViewportAvailable(root, 50, 40, 50, 160))
        root.children.add(UiLocator.UiNode(bounds = rect, scrollable = true))
        assertTrue(UiLocator.legacyScrollViewportAvailable(root, 50, 40, 50, 160))
        assertFalse(UiLocator.legacyScrollViewportAvailable(root, 50, 40, 50, 200))
        root.children.add(UiLocator.UiNode(bounds = rect, scrollable = true))
        assertFalse(UiLocator.legacyScrollViewportAvailable(root, 50, 40, 50, 160))
        root.children[1] = UiLocator.UiNode(bounds = rect, scrollable = true, visible = false)
        assertTrue(UiLocator.legacyScrollViewportAvailable(root, 50, 40, 50, 160))
    }
    @Test fun legacySelfStrategyDistinguishesEmptyDescriptionFromMissing() {
        val empty = UiLocator.UiNode(className = "TextView", text = "same", description = "")
        val described = UiLocator.UiNode(className = "TextView", text = "same", description = "other")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(empty, described))
        val query = UiLocator.NodeQuery(text = "same", description = "", className = "TextView")
        assertSame(empty, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(description = null)).size)
    }
    @Test fun legacyTextPreservesLeadingTrailingAndWhitespaceOnlyContent() {
        val padded = UiLocator.UiNode(className = "TextView", text = " Save ")
        val plain = UiLocator.UiNode(className = "TextView", text = "Save")
        val space = UiLocator.UiNode(className = "TextView", text = " ")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(padded, plain, space))
        assertSame(padded, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = " Save ", className = "TextView")).single())
        assertSame(space, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = " ", className = "TextView")).single())
    }
    @Test fun legacyNodeGuardRejectsVisibleOverlapOutsideItsOwnSubtree() {
        val target = UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 100, 100))
        target.children.add(UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 100, 100), parent = target))
        val other = UiLocator.UiNode(bounds = UiLocator.Rect(0, 75, 100, 125))
        val root = UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 100, 200), children = mutableListOf(target, other))
        target.parent = root; other.parent = root
        assertFalse(UiLocator.nodeUnobscured(root, target))
        assertTrue(UiLocator.nodeUnobscured(root, target, 50 to 50))
        assertFalse(UiLocator.nodeUnobscured(root, target, 50 to 80))
        assertFalse(UiLocator.nodeUnobscured(root, target, 100 to 50))
        val clear = UiLocator.UiNode(bounds = UiLocator.Rect(0, 125, 100, 175), parent = root)
        root.children.add(clear)
        assertTrue(UiLocator.nodeUnobscured(root, clear))
        assertFalse(UiLocator.nodeUnobscured(root, UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 10, 10))))
    }
    @Test fun semanticFallbackAllowsOnlyPassiveSamePackagePeers() {
        val target = UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 100, 100), packageName = "fixture", password = false)
        val peer = UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 100, 100), packageName = "fixture", password = false)
        val root = UiLocator.UiNode(bounds = UiLocator.Rect(0, 0, 100, 100), children = mutableListOf(peer, target))
        target.parent = root; peer.parent = root
        assertFalse(UiLocator.nodeUnobscured(root, target, 50 to 50))
        assertTrue(UiLocator.nodeUnobscured(root, target, 50 to 50, allowPassivePeers = true))
        fun blocked(other: UiLocator.UiNode) {
            root.children[0] = other.also { it.parent = root }
            assertFalse(UiLocator.nodeUnobscured(root, target, 50 to 50, allowPassivePeers = true))
        }
        blocked(peer.copy(clickable = true))
        blocked(peer.copy(focusable = true))
        blocked(peer.copy(scrollable = true))
        blocked(peer.copy(checkable = true))
        blocked(peer.copy(password = true))
        blocked(peer.copy(password = null))
        blocked(peer.copy(packageName = "other"))
        root.children[0] = peer.copy(packageName = "").also { it.parent = root }
        val unknownTarget = target.copy(packageName = "").also { it.parent = root }
        root.children[1] = unknownTarget
        assertFalse(UiLocator.nodeUnobscured(root, unknownTarget, 50 to 50, allowPassivePeers = true))
    }
    @Test fun extraXpathRequiresExactSoloPiPath() {
        val first = UiLocator.UiNode(className = "TextView", text = "same")
        val other = UiLocator.UiNode(className = "Button")
        val second = UiLocator.UiNode(className = "TextView", text = "same")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, other, second))
        root.children.forEach { it.parent = root }
        val query = UiLocator.NodeQuery(text = "same", className = "TextView", extraFields = mapOf("xpath" to "/Root/TextView[2]"))
        assertSame(second, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(extraFields = mapOf("xpath" to "//TextView[2]"))).size)
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(accessibilityNode = false)).size)
    }
    @Test fun extraFieldsAwardScoreOnlyWhenAllFieldsMatch() {
        val first = UiLocator.UiNode(className = "TextView", text = "same", description = "first", packageName = "sample.app")
        val second = UiLocator.UiNode(className = "TextView", text = "same", description = "second", packageName = "sample.app")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        val query = UiLocator.NodeQuery(text = "same", extraFields = mapOf("description" to "second", "packageName" to "sample.app"))
        assertSame(second, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(extraFields = query.extraFields + ("unknown" to "value"))).size)
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(extraFields = mapOf("description" to "SECOND"))).size)
    }
    @Test fun extraResourceIdUsesFullExactValue() {
        val first = UiLocator.UiNode(className = "TextView", text = "same", resourceId = "target", fullResourceId = "first.app:id/target")
        val second = UiLocator.UiNode(className = "TextView", text = "same", resourceId = "target", fullResourceId = "second.app:id/target")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        val query = UiLocator.NodeQuery(text = "same", extraFields = mapOf("resourceId" to "second.app:id/target"))
        assertSame(second, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(extraFields = mapOf("resourceId" to "target"))).size)
    }
    @Test fun onlyAccessibilityNodesEnableIndependentTextAndEditTextStrategies() {
        val label = UiLocator.UiNode(className = "android.widget.TextView", text = "Save")
        val input = UiLocator.UiNode(className = "android.widget.EditText")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(label, input))
        val textQuery = UiLocator.NodeQuery(text = "Save", className = "android.widget.Button")
        assertSame(label, UiLocator.bestLegacyMatches(root, textQuery).single())
        assertTrue(UiLocator.bestLegacyMatches(root, textQuery.copy(accessibilityNode = false)).isEmpty())
        val inputQuery = UiLocator.NodeQuery(className = "android.widget.EditText")
        assertSame(input, UiLocator.bestLegacyMatches(root, inputQuery).single())
        assertTrue(UiLocator.bestLegacyMatches(root, inputQuery.copy(accessibilityNode = false)).isEmpty())
        assertSame(label, UiLocator.bestLegacyMatches(root, textQuery.copy(className = label.className, accessibilityNode = false)).single())
    }
    @Test fun legacyStrategiesAndXpathRespectCase() {
        val upper = UiLocator.UiNode(className = "android.widget.TextView", text = "Save", resourceId = "Action")
        val lower = UiLocator.UiNode(className = "android.widget.TextView", text = "save", resourceId = "action")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(upper, lower))
        assertSame(upper, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = "Save", className = "android.widget.TextView")).single())
        assertSame(lower, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(resourceId = "action")).single())
        assertSame(upper, UiLocator.findNodeByXpath("//android.widget.TextView[@text='Save']", root).single())
        assertTrue(UiLocator.findNodeByXpath("//android.widget.textview[@text='Save']", root).isEmpty())
        assertTrue(UiLocator.findNodeByXpath("//android.widget.TextView[@text='SAVE']", root).isEmpty())
    }
    @Test fun fullResourceIdsDoNotCollapseAcrossPackages() {
        val xml = """<hierarchy><node class="Root"><node class="TextView" resource-id="first.app:id/shared"/><node class="TextView" resource-id="second.app:id/shared"/></node></hierarchy>"""
        val root = requireNotNull(UiLocator.parseXml(xml))
        val first = root.children[0]
        val second = root.children[1]
        assertSame(second, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(resourceId = "second.app:id/shared")).single())
        assertSame(first, UiLocator.findNodeByXpath("//TextView[@resourceId='first.app:id/shared']", root).single())
        assertTrue(UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(resourceId = "shared")).isEmpty())
        assertTrue(UiLocator.findNodeByXpath("//TextView[@resourceId='other.app:id/shared']", root).isEmpty())
    }
    @Test fun legacyShortResourceIdDoesNotAddScoreOrSelectAnAssistant() {
        val first = UiLocator.UiNode(className = "Row", text = "same", resourceId = "target", fullResourceId = "first.app:id/target")
        val second = UiLocator.UiNode(className = "Row", text = "same", resourceId = "other", fullResourceId = "first.app:id/other")
        val child = UiLocator.UiNode(className = "Label", resourceId = "target", fullResourceId = "first.app:id/target", parent = first)
        first.children.add(child)
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        first.parent = root; second.parent = root
        val query = UiLocator.NodeQuery(text = "same", className = "Row", resourceId = "target")
        assertEquals(2, UiLocator.bestLegacyMatches(root, query).size)
        assertSame(first, UiLocator.bestLegacyMatches(root, query.copy(resourceId = "first.app:id/target")).single())
        val assistant = UiLocator.AssistantNode("Label", "target", null, null, 1)
        assertTrue(UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(assistant))).isEmpty())
        assertSame(first, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(assistant.copy(resourceId = "first.app:id/target")))).single())
    }
    @Test fun legacyReferenceBreaksOnlyUnequalPositionTiesAcrossScreenSizes() {
        val first = UiLocator.UiNode(className = "TextView", text = "same", bounds = UiLocator.Rect(10, 10, 30, 30))
        val second = UiLocator.UiNode(className = "TextView", text = "same", bounds = UiLocator.Rect(150, 150, 170, 170))
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        val query = UiLocator.NodeQuery(text = "same", refBounds = UiLocator.Rect(75, 75, 85, 85),
            refScreenSize = 100 to 100, currentScreenSize = 200 to 200)
        assertSame(second, UiLocator.bestLegacyMatches(root, query).single())
        val midway = query.copy(refBounds = UiLocator.Rect(40, 40, 50, 50))
        assertEquals(2, UiLocator.bestLegacyMatches(root, midway).size)
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(currentScreenSize = null)).size)
    }
    @Test fun assistantChildScoresItsAncestorAndTiesRemainAmbiguous() {
        fun parent(label: String): UiLocator.UiNode {
            val result = UiLocator.UiNode(className = "Row")
            val container = UiLocator.UiNode(className = "Container", parent = result)
            container.children.add(UiLocator.UiNode(className = "Label", text = label, parent = container))
            result.children.add(container)
            return result
        }
        val first = parent("first")
        val second = parent("second")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        first.parent = root; second.parent = root
        val query = UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(UiLocator.AssistantNode("Label", null, "second", null, 2)))
        assertSame(second, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(assistantNodes = listOf(UiLocator.AssistantNode("Label", null, null, null, 2)))).size)
        assertTrue(UiLocator.bestLegacyMatches(root, query.copy(assistantNodes = listOf(UiLocator.AssistantNode("Label", null, "second", null, 1)))).isEmpty())
    }

    @Test fun zeroHeightAssistantScoresTheNodeItself() {
        val first = UiLocator.UiNode(className = "Row", text = "same", description = "first")
        val second = UiLocator.UiNode(className = "Row", text = "same", description = "second")
        val root = UiLocator.UiNode(children = mutableListOf(first, second))
        val assistant = UiLocator.AssistantNode("Row", null, null, "second", 0)
        val query = UiLocator.NodeQuery(className = "Row", text = "same", assistantNodes = listOf(assistant))
        assertSame(second, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(assistantNodes = listOf(assistant.copy(description = "missing")))).size)
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(assistantNodes = listOf(assistant.copy(description = null)))).size)
    }

    @Test fun assistantEmptyTextAndDescriptionAreExactConditions() {
        val first = UiLocator.UiNode(className = "Row")
        val second = UiLocator.UiNode(className = "Row")
        first.children.add(UiLocator.UiNode(className = "Label", text = "", description = "", parent = first))
        second.children.add(UiLocator.UiNode(className = "Label", text = "other", description = "named", parent = second))
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        first.parent = root; second.parent = root
        val assistant = UiLocator.AssistantNode("Label", null, "", "", 1)
        val query = UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(assistant))
        assertSame(first, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, query.copy(assistantNodes = listOf(assistant.copy(text = null, description = null)))).size)
        assertTrue(UiLocator.bestLegacyMatches(root, query.copy(assistantNodes = listOf(assistant.copy(resourceId = "")))).isEmpty())
    }

    @Test fun explicitEmptyResourceIdIsDistinctFromNullOrUnknown() {
        val empty = UiLocator.UiNode(className = "Row", text = "same", resourceIdExplicitlyEmpty = true)
        val unknown = UiLocator.UiNode(className = "Row", text = "same", resourceIdExplicitlyEmpty = false)
        val named = UiLocator.UiNode(className = "Row", text = "same", resourceId = "item", fullResourceId = "pkg:id/item")
        val root = UiLocator.UiNode(children = mutableListOf(empty, unknown, named))
        val query = UiLocator.NodeQuery(className = "Row", text = "same", resourceId = "")
        assertSame(empty, UiLocator.bestLegacyMatches(root, query).single())
        assertEquals(3, UiLocator.bestLegacyMatches(root, query.copy(resourceId = null)).size)
        assertEquals(2, UiLocator.bestLegacyMatches(UiLocator.UiNode(children = mutableListOf(unknown, named)), query).size)
    }

    @Test fun assistantEmptyResourceIdOnlyMatchesConfirmedEmpty() {
        val first = UiLocator.UiNode(className = "Row")
        val second = UiLocator.UiNode(className = "Row")
        first.children.add(UiLocator.UiNode(className = "Label", parent = first, resourceIdExplicitlyEmpty = true))
        second.children.add(UiLocator.UiNode(className = "Label", parent = second, resourceIdExplicitlyEmpty = false))
        val root = UiLocator.UiNode(children = mutableListOf(first, second))
        val query = UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(UiLocator.AssistantNode("Label", "", null, null, 1)))
        assertSame(first, UiLocator.bestLegacyMatches(root, query).single())
        second.children.clear()
        second.children.add(UiLocator.UiNode(className = "Label", parent = second, resourceIdExplicitlyEmpty = null))
        assertEquals(2, UiLocator.bestLegacyMatches(root, query).size)
    }

    @Test fun legacyEmptyDescriptionDistinguishesNullAndKeepsUnknownCandidates() {
        val empty = UiLocator.UiNode(className = "Row", text = "same", descriptionExplicitlyEmpty = true, bounds = UiLocator.Rect(0, 0, 10, 10))
        val absent = UiLocator.UiNode(className = "Row", text = "same", descriptionExplicitlyEmpty = false, bounds = UiLocator.Rect(90, 0, 100, 10))
        val root = UiLocator.UiNode(children = mutableListOf(empty, absent))
        val query = UiLocator.NodeQuery(className = "Row", text = "same", description = "")
        assertSame(empty, UiLocator.bestLegacyMatches(root, query).single())
        val unknown = root.copy(children = mutableListOf(empty.copy(descriptionExplicitlyEmpty = null), absent.copy(descriptionExplicitlyEmpty = null)))
        val hinted = query.copy(refBounds = UiLocator.Rect(0, 0, 10, 10), refScreenSize = 100 to 100, currentScreenSize = 100 to 100)
        assertEquals(2, UiLocator.bestLegacyMatches(unknown, hinted).size)
    }

    @Test fun legacyEmptyAssistantTextIsNotAssumedWhenUnknown() {
        val first = UiLocator.UiNode(className = "Row")
        val second = UiLocator.UiNode(className = "Row")
        first.children.add(UiLocator.UiNode(className = "Label", textExplicitlyEmpty = true, parent = first))
        second.children.add(UiLocator.UiNode(className = "Label", textExplicitlyEmpty = false, parent = second))
        val root = UiLocator.UiNode(children = mutableListOf(first, second))
        val query = UiLocator.NodeQuery(className = "Row", assistantNodes = listOf(UiLocator.AssistantNode("Label", null, "", null, 1)))
        assertSame(first, UiLocator.bestLegacyMatches(root, query).single())
        val uncertain = UiLocator.UiNode(className = "Row")
        uncertain.children.add(UiLocator.UiNode(className = "Label", textExplicitlyEmpty = null, parent = uncertain))
        assertTrue(UiLocator.bestLegacyMatches(UiLocator.UiNode(children = mutableListOf(uncertain)), query).isEmpty())
    }
    private val xml = """<hierarchy><node class="android.widget.FrameLayout" bounds="[0,0][100,100]"><node class="android.widget.LinearLayout" bounds="[0,0][100,100]"><node class="android.widget.TextView" text="First &amp; one" index="0" bounds="[10,10][50,30]"/><node class="android.widget.TextView" text="Second" index="1" bounds="[10,10][50,30]"/></node></node></hierarchy>"""

    @Test fun preservesEqualBoundsHierarchyAndDecodesEntities() {
        val root = requireNotNull(UiLocator.parseXml(xml))
        val container = root.children.single()
        assertSame(root, container.parent)
        assertEquals(listOf("First & one", "Second"), container.children.map { it.text })
        assertSame(container, container.children[0].parent)
    }

    @Test fun xpathSupportsAbsoluteAndDescendantPaths() {
        val root = requireNotNull(UiLocator.parseXml(xml))
        val absolute = UiLocator.findNodeByXpath("/android.widget.FrameLayout/android.widget.LinearLayout/android.widget.TextView[2]", root)
        val descendant = UiLocator.findNodeByXpath("//android.widget.TextView[@text=\"Second\"]", root)
        assertEquals(listOf("Second"), absolute.map { it.text })
        assertEquals(listOf("Second"), descendant.map { it.text })
    }

    @Test fun indexedXpathKeepsTreeOrderAcrossParents() {
        val first = UiLocator.UiNode(className = "Label", text = "first", index = 3)
        val second = UiLocator.UiNode(className = "Label", text = "second", index = 0)
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(
            UiLocator.UiNode(className = "Container", children = mutableListOf(first)),
            UiLocator.UiNode(className = "Container", children = mutableListOf(second))
        ))
        assertSame(first, UiLocator.findNodeByXpath("//Label[1]", root).single())
        assertSame(second, UiLocator.findNodeByXpath("//Label[2]", root).single())
        val direct = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        assertSame(first, UiLocator.findNodeByXpath("/Root/Label[1]", direct).single())
        assertSame(second, UiLocator.findNodeByXpath("/Root/Label[2]", direct).single())
    }

    @Test fun refusesMalformedAndEntityBearingXml() {
        assertNull(UiLocator.parseXml("<hierarchy><node>"))
        assertNull(UiLocator.parseXml("<!DOCTYPE hierarchy [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><hierarchy><node text='&x;'/></hierarchy>"))
    }

    @Test fun xpathDoesNotDropUnsupportedPredicatesOrSplitQuotedSlashes() {
        assertFalse(UiLocator.isValidXpath("//TextView[@text=broken]"))
        assertFalse(UiLocator.isValidXpath("//TextView[@unknown=\"value\"]"))
        assertFalse(UiLocator.isValidXpath("//TextView[0]"))
        assertTrue(UiLocator.isValidXpath("//TextView[@resource-id='pkg/id/target']"))
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(
            UiLocator.UiNode(className = "TextView", resourceId = "pkg/id/target")
        ))
        assertEquals(1, UiLocator.findNodeByXpath("//TextView[@resource-id='pkg/id/target']", root).size)
    }

    @Test fun xpathPreservesBracketsAndSlashesInsideAttributeValues() {
        val target = UiLocator.UiNode(className = "TextView", text = "item [2]/details")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(target))
        val xpath = "//TextView[@text='item [2]/details']"
        assertTrue(UiLocator.isValidXpath(xpath))
        assertSame(target, UiLocator.findNodeByXpath(xpath, root).single())
        assertTrue(UiLocator.findNodeByXpath("//TextView[@text='item [3]/details']", root).isEmpty())
    }

    @Test fun legacyStrategiesRankTogetherAndPreserveAmbiguity() {
        val first = UiLocator.UiNode(className = "android.widget.TextView", text = "duplicate", index = 0)
        val second = UiLocator.UiNode(className = "android.widget.TextView", text = "duplicate", index = 1)
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(first, second))
        val selected = UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = "duplicate", xpath = "//TextView[2]"))
        assertEquals(1, selected.size)
        assertSame(second, selected.single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = "duplicate", xpath = "//Button")).size)
    }

    @Test fun legacyClassParticipatesInSelfAndEditTextStrategies() {
        val label = UiLocator.UiNode(className = "android.widget.TextView", text = "same")
        val field = UiLocator.UiNode(className = "android.widget.EditText", text = "same")
        val root = UiLocator.UiNode(className = "Root", children = mutableListOf(label, field))
        assertSame(field, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = "same", className = "android.widget.EditText", xpath = "//Missing")).single())
        assertEquals(2, UiLocator.bestLegacyMatches(root, UiLocator.NodeQuery(text = "same", className = "*", xpath = "//Missing")).size)
    }
}
