package com.alipay.pi.workflow.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class AgentVirtualVisualGuardTest {
    private fun box(l: Int, t: Int, r: Int, b: Int) = JsonObject().apply {
        addProperty("left", l); addProperty("top", t); addProperty("right", r); addProperty("bottom", b)
    }
    private fun node() = JsonObject().apply {
        addProperty("password", false); addProperty("visible", true); addProperty("enabled", true); addProperty("clickable", false)
        addProperty("scrollable", false); addProperty("editable", false)
        add("bounds", box(0, 0, 500, 900)); add("children", JsonArray())
    }
    private fun page() = JsonObject().apply {
        addProperty("complete", true); addProperty("displayId", 7); addProperty("displayWidth", 500)
        addProperty("displayHeight", 900); addProperty("rotation", 0); addProperty("windowId", 9)
        add("root", node()); add("windows", JsonArray().apply { add(JsonObject().apply {
            addProperty("id", 9); addProperty("type", 1); addProperty("layer", 1); add("bounds", box(0, 0, 500, 900))
        }) })
    }
    private fun ocr() = JsonObject().apply {
        addProperty("current", true); addProperty("freshness", "current")
        add("lines", JsonArray().apply { add(JsonObject().apply {
            addProperty("lineId", "ocr-1"); addProperty("text", "VISUAL TARGET")
            addProperty("protected", false); addProperty("pixelsMatch", true); add("bounds", box(100, 200, 300, 250))
        }) })
    }
    private fun plan(page: JsonObject = page(), old: JsonObject = ocr(), fresh: JsonObject = ocr()) =
        AgentVirtualVisualGuard.plan(page, old, fresh, "ocr-1", 500, 900)

    @Test fun progressSignatureUsesOnlyCurrentVerifiedUnprotectedText() {
        val initial = ocr()
        val first = AgentVirtualVisualGuard.progressSignature("tree", initial)!!
        val changed = ocr().apply { getAsJsonArray("lines")[0].asJsonObject.addProperty("text", "VISUAL UP") }
        assertNotEquals(first, AgentVirtualVisualGuard.progressSignature("tree", changed))
        val protected = ocr().apply { getAsJsonArray("lines")[0].asJsonObject.addProperty("protected", true) }
        assertNull(AgentVirtualVisualGuard.progressSignature("tree", protected))
        val unverified = ocr().apply { getAsJsonArray("lines")[0].asJsonObject.addProperty("pixelsMatch", false) }
        assertNull(AgentVirtualVisualGuard.progressSignature("tree", unverified))
        val stale = ocr().apply { addProperty("freshness", "stale") }
        assertNull(AgentVirtualVisualGuard.progressSignature("tree", stale))
    }

    @Test fun requiresUniqueStableTextAndGeometry() {
        assertEquals(AgentBounds(100, 200, 300, 250), plan()?.target)
        val duplicate = ocr(); duplicate.getAsJsonArray("lines").add(duplicate.getAsJsonArray("lines")[0].deepCopy())
        assertNull(plan(old = duplicate))
        val changed = ocr(); changed.getAsJsonArray("lines")[0].asJsonObject.add("bounds", box(101, 200, 300, 250))
        assertNull(plan(fresh = changed))
        val stale = ocr(); stale.getAsJsonArray("lines")[0].asJsonObject.addProperty("pixelsMatch", false)
        assertNull(plan(fresh = stale))
    }

    @Test fun rejectsPasswordDisabledAccessibleAndOverlaidTargets() {
        for (kind in listOf("password", "disabled", "clickable")) {
            val page = page(); val other = node().apply {
                add("bounds", box(100, 200, 300, 250))
                when (kind) { "password" -> addProperty("password", true); "disabled" -> addProperty("enabled", false); else -> addProperty("clickable", true) }
            }
            page.getAsJsonObject("root").getAsJsonArray("children").add(other)
            assertNull(kind, plan(page))
        }
        val page = page(); page.getAsJsonArray("windows").add(JsonObject().apply {
            addProperty("id", 10); addProperty("type", 1); addProperty("layer", 2); add("bounds", box(150, 200, 350, 250))
        })
        assertNull(plan(page))
    }

    @Test fun visualScrollRequiresEmptyRootAndVerifiedTextAndUsesDerivedViewport() {
        val up = AgentVirtualVisualGuard.scrollPlan(page(), ocr(), "up", 500, 900)!!
        val down = AgentVirtualVisualGuard.scrollPlan(page(), ocr(), "down", 500, 900)!!
        assertEquals("viewport-1", up.nodeId); assertEquals(AgentBounds(200, 225, 300, 675), up.evidence)
        assertTrue(up.fromY > up.toY); assertTrue(down.fromY < down.toY)
        assertNull(AgentVirtualVisualGuard.scrollPlan(page(), ocr(), "left", 500, 900))
        val nonempty = page().apply { getAsJsonObject("root").getAsJsonArray("children").add(node()) }
        assertNull(AgentVirtualVisualGuard.scrollPlan(nonempty, ocr(), "up", 500, 900))
        val exposedNode = page().apply { getAsJsonObject("root").addProperty("scrollable", true) }
        assertNull(AgentVirtualVisualGuard.scrollPlan(exposedNode, ocr(), "up", 500, 900))
        val stale = ocr().apply { getAsJsonArray("lines")[0].asJsonObject.addProperty("pixelsMatch", false) }
        assertNull(AgentVirtualVisualGuard.scrollPlan(page(), stale, "up", 500, 900))
    }
}
