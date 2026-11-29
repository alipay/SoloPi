package com.alipay.pi.workflow.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class AgentVirtualActionGuardTest {
    private fun box(left: Int, top: Int, right: Int, bottom: Int) = JsonObject().apply {
        addProperty("left", left); addProperty("top", top); addProperty("right", right); addProperty("bottom", bottom)
    }
    private fun node(id: String, bounds: JsonObject) = JsonObject().apply {
        addProperty("nodeId", id); addProperty("visible", true); addProperty("enabled", true)
        addProperty("password", false); addProperty("clickable", true); addProperty("scrollable", true)
        addProperty("editable", false); add("bounds", bounds); add("children", JsonArray())
    }
    private fun page() = JsonObject().apply {
        addProperty("displayId", 7); addProperty("windowId", 9); addProperty("complete", true)
        addProperty("displayWidth", 500); addProperty("displayHeight", 900); addProperty("rotation", 0)
        add("root", node("node-1", box(0, 0, 500, 900)).apply {
            getAsJsonArray("children").add(node("node-2", box(100, 200, 400, 800)))
        })
        add("windows", JsonArray().apply { add(JsonObject().apply {
            addProperty("id", 9); addProperty("type", 1); addProperty("layer", 1); add("bounds", box(0, 0, 500, 900))
        }) })
    }

    @Test fun derivesClickAndScrollFromTargetWithBoundedCorridor() {
        val page = page()
        val click = AgentVirtualActionGuard.plan(page, AgentActionRequest("click", "node-2", null), 500, 900)!!
        assertEquals(250, click.fromX); assertEquals(500, click.fromY)
        assertEquals(AgentBounds(100, 200, 400, 800), click.evidence)
        val scroll = AgentVirtualActionGuard.plan(page, AgentActionRequest("scroll", "node-2", null, direction = "up"), 500, 900)!!
        assertTrue(scroll.fromY > scroll.toY)
        assertTrue(scroll.target.contains(scroll.evidence))
        assertTrue(scroll.evidence.contains(AgentBounds(scroll.fromX, scroll.toY, scroll.toX + 1, scroll.fromY + 1)))
    }

    @Test fun rejectsProtectedMissingAmbiguousAndOutOfBoundsTargets() {
        val request = AgentActionRequest("click", "node-2", null)
        val protected = page(); protected.getAsJsonObject("root").getAsJsonArray("children")[0].asJsonObject.addProperty("password", true)
        assertNull(AgentVirtualActionGuard.plan(protected, request, 500, 900))
        val outside = page(); outside.getAsJsonObject("root").getAsJsonArray("children")[0].asJsonObject.add("bounds", box(400, 0, 501, 300))
        assertNull(AgentVirtualActionGuard.plan(outside, request, 500, 900))
        val duplicate = page(); duplicate.getAsJsonObject("root").getAsJsonArray("children").add(node("node-2", box(5, 5, 50, 50)))
        assertNull(AgentVirtualActionGuard.plan(duplicate, request, 500, 900))
        assertNull(AgentVirtualActionGuard.plan(page(), AgentActionRequest("click", "unknown", null), 500, 900))
    }

    @Test fun inputRequiresEditableTargetAndRejectsProtectedAncestors() {
        val request = AgentActionRequest("input", "node-2", "fixture")
        val editable = page().apply { getAsJsonObject("root").getAsJsonArray("children")[0].asJsonObject.addProperty("editable", true) }
        assertEquals(AgentBounds(100, 200, 400, 800), AgentVirtualActionGuard.plan(editable, request, 500, 900)?.evidence)
        assertNull(AgentVirtualActionGuard.plan(page(), request, 500, 900))
        editable.getAsJsonObject("root").addProperty("password", true)
        assertNull(AgentVirtualActionGuard.plan(editable, request, 500, 900))
    }

    @Test fun rejectsHigherWindowsAndInteractivePeersOverlappingTheTarget() {
        val request = AgentActionRequest("click", "node-2", null)
        val occluded = page(); occluded.getAsJsonArray("windows").add(JsonObject().apply {
            addProperty("id", 10); addProperty("type", 1); addProperty("layer", 2); add("bounds", box(200, 300, 300, 400))
        })
        assertNull(AgentVirtualActionGuard.plan(occluded, request, 500, 900))
        val peer = page(); peer.getAsJsonObject("root").getAsJsonArray("children").add(node("node-3", box(200, 300, 300, 400)))
        assertNull(AgentVirtualActionGuard.plan(peer, request, 500, 900))
    }
}
