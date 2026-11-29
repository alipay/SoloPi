package com.alipay.pi.workflow.agent

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.alipay.pi.testing.TestOperationGate
import org.junit.Assert.*
import org.junit.Test

class AgentTargetContextTest {
    private class Identity(val source: String, override val packageName: String? = "fixture") : AgentNodeIdentity {
        var closes = 0
        override fun sameNode(other: AgentNodeIdentity) = other is Identity && source == other.source
        override fun close() { closes++ }
    }
    private val app = AgentWindowEvidence(1, 1, 10, true, true, AgentBounds(0, 0, 1000, 1000), "fixture")
    private val system = AgentWindowEvidence(2, 3, 20, false, false, AgentBounds(0, 0, 1000, 40), "system")

    private fun node(id: String, text: String, b: AgentBounds, vararg children: JsonObject, clickable: Boolean = false,
                     scrollable: Boolean = false) = JsonObject().apply {
        addProperty("nodeId", id); addProperty("className", "android.view.View"); addProperty("text", text)
        addProperty("visible", true); addProperty("enabled", true); addProperty("clickable", clickable)
        addProperty("editable", false); addProperty("password", false); addProperty("scrollable", scrollable)
        add("bounds", JsonObject().apply {
            addProperty("left", b.left); addProperty("top", b.top); addProperty("right", b.right); addProperty("bottom", b.bottom)
        })
        add("children", JsonArray().apply { children.forEach(::add) })
    }

    private fun frame(signature: String = "old", earlierChild: Boolean = false, targetIdentity: String = "target",
                      parentText: String = "parent", scrollable: Boolean = false,
                      windows: List<AgentWindowEvidence>? = listOf(app, system), overlay: Boolean = false): AgentTargetFrame {
        val target = node(if (earlierChild) "node-5" else "node-4", "button", AgentBounds(100, 100, 200, 200), clickable = true)
        val earlier = if (earlierChild) node("node-2", "changed", AgentBounds(0, 500, 300, 800),
            node("node-3", "extra", AgentBounds(0, 500, 50, 550))) else node("node-2", "old", AgentBounds(0, 500, 300, 800))
        val parent = node(if (earlierChild) "node-4" else "node-3", parentText, AgentBounds(50, 60, 300, 300), target, scrollable = scrollable)
        val root = if (overlay) node("node-1", "root", AgentBounds(0, 0, 1000, 1000), earlier, parent,
            node("node-6", "overlay", AgentBounds(150, 150, 250, 250), clickable = true))
        else node("node-1", "root", AgentBounds(0, 0, 1000, 1000), earlier, parent)
        val page = JsonObject().apply { addProperty("complete", true); addProperty("windowId", 1); addProperty("packageName", "fixture"); add("root", root) }
        val identities = linkedMapOf<List<Int>, AgentNodeIdentity>(emptyList<Int>() to Identity("root"), listOf(0) to Identity("other"),
            listOf(1) to Identity("parent"), listOf(1, 0) to Identity(targetIdentity))
        if (earlierChild) identities[listOf(0, 0)] = Identity("extra")
        if (overlay) identities[listOf(2)] = Identity("overlay")
        return AgentTargetFrame(page, signature, identities, windows)
    }

    @Test fun unrelatedBranchCanChangeAndShiftNodeIdsWithoutChangingTarget() {
        val before = frame(); val fresh = frame("new", earlierChild = true)
        val result = AgentTargetContext.verify(before, fresh, "node-4")
        assertTrue(result.accepted); assertTrue(result.reusable)
        assertEquals(listOf(1, 0), result.path); assertEquals("node-5", result.freshNodeId)
        before.close(); fresh.close()
    }

    @Test fun replacementAndChangedLocalContextFailEvenWhenTextAndGeometryMatch() {
        val before = frame()
        assertEquals("target_replaced", AgentTargetContext.verify(before, frame("new", targetIdentity = "replacement"), "node-4").reason)
        assertEquals("ancestor_changed", AgentTargetContext.verify(before, frame("new", parentText = "changed"), "node-4").reason)
        val duplicate = frame("new")
        val ids = duplicate.identities.toMutableMap().apply { put(listOf(0), Identity("target")) }
        assertEquals("ambiguous_identity", AgentTargetContext.verify(before, AgentTargetFrame(duplicate.page, "new", ids, duplicate.windows), "node-4").reason)
        val wrongPackage = duplicate.identities.toMutableMap().apply { put(listOf(1, 0), Identity("target", "other")) }
        assertEquals("target_package_mismatch", AgentTargetContext.verify(before, AgentTargetFrame(duplicate.page, "new", wrongPackage, duplicate.windows), "node-4").reason)
    }

    @Test fun overlayAndUncertainWindowsFailClosed() {
        val before = frame()
        assertEquals("overlapping_context_changed", AgentTargetContext.verify(before, frame("new", overlay = true), "node-4").reason)
        assertEquals("window_context_changed_or_unknown", AgentTargetContext.verify(before, frame("new", windows = null), "node-4").reason)
        val changed = system.copy(bounds = AgentBounds(0, 0, 1000, 150))
        assertEquals("window_context_changed_or_unknown", AgentTargetContext.verify(before, frame("new", windows = listOf(app, changed)), "node-4").reason)
    }

    @Test fun identicalLookingSiblingReplacementCannotPassLocalContextValidation() {
        fun withSibling(source: String): AgentTargetFrame {
            val base = frame()
            val page = base.page.deepCopy()
            val parent = page.getAsJsonObject("root").getAsJsonArray("children")[1].asJsonObject
            parent.getAsJsonArray("children").add(node("node-5", "sibling", AgentBounds(210, 100, 280, 200)))
            val ids = base.identities.toMutableMap().apply { put(listOf(1, 1), Identity(source)) }
            return AgentTargetFrame(page, "same", ids, base.windows)
        }
        val before = withSibling("sibling-before")
        val after = withSibling("sibling-after")
        assertEquals("local_container_changed", AgentTargetContext.verify(before, after, "node-4").reason)
        before.close(); after.close()
    }

    @Test fun scrollableContextRequiresUnchangedFullPageAndCloseIsIdempotent() {
        val before = frame(scrollable = true)
        assertEquals("stale_observation", AgentTargetContext.verify(before, frame("new", scrollable = true), "node-4").reason)
        val same = AgentTargetContext.verify(before, frame(scrollable = true), "node-4")
        assertTrue(same.accepted); assertFalse(same.reusable)
        val handles = before.identities.values.map { it as Identity }
        before.close(); before.close()
        assertTrue(handles.all { it.closes == 1 })
    }

    @Test fun sessionBindsVerificationToObservationAndReleasesFramesOnReplacementAndCancellation() {
        val gate = TestOperationGate()
        val state = AgentSessionState(object : AgentLease {
            override fun acquire(owner: String) = gate.tryStartAgent(owner)
            override fun held(owner: String) = gate.isAgentOwner(owner)
            override fun release(owner: String) = gate.finishAgent(owner)
        }, object : AgentClock {
            override fun elapsedMs() = 1_000L
            override fun wallMs() = 2_000L
        })
        val token = "owner-token-1234567890"
        val started = state.start(token, AgentSessionConfig(10, 10_000, 5_000, 3, 3, actionValidationStrategy = "target-context-v1")).value!!
        val before = frame()
        val oldHandles = before.identities.values.map { it as Identity }
        val oldPage = JsonObject().apply { addProperty("signature", before.signature); add("page", before.page.deepCopy()) }
        val observation = state.finishObservation(started, oldPage, null, true, before).value!!
        val observationId = observation.get("observationId").asString
        val ticket = state.reserveAction(started.sessionId, token, "step-1", observationId, "click", "hash").value!!.ticket!!
        val after = frame("new", earlierChild = true)
        val fresh = JsonObject().apply { addProperty("signature", after.signature); add("page", after.page.deepCopy()) }
        val action = AgentActionRequest("click", "node-4", null)
        var selected: String? = null
        assertNull(state.dispatchAction(ticket, fresh, "hash", action, after) { proof -> selected = proof?.freshNodeId; true })
        assertEquals("node-5", selected)
        val next = frame("next", earlierChild = true)
        val settled = JsonObject().apply { addProperty("signature", next.signature); add("page", next.page.deepCopy()) }
        val receipt = state.finishAction(ticket, settled, null, next).value!!
        assertEquals("verified", receipt.getAsJsonObject("actionValidation").get("result").asString)
        assertTrue(oldHandles.all { it.closes == 1 })
        val newHandles = next.identities.values.map { it as Identity }
        assertTrue(state.mutate(started.sessionId, token, "cancel").value!!.get("terminal").asBoolean)
        assertTrue(newHandles.all { it.closes == 1 })
        after.close()
    }

    @Test fun cancelledOrStaleFrameIsClosedWithoutAffectingNextSession() {
        val gate = TestOperationGate()
        val state = AgentSessionState(object : AgentLease {
            override fun acquire(owner: String) = gate.tryStartAgent(owner)
            override fun held(owner: String) = gate.isAgentOwner(owner)
            override fun release(owner: String) = gate.finishAgent(owner)
        }, object : AgentClock {
            override fun elapsedMs() = 1_000L
            override fun wallMs() = 2_000L
        })
        val token = "owner-token-1234567890"
        val config = AgentSessionConfig(10, 10_000, 5_000, 3, 3, actionValidationStrategy = "target-context-v1")
        val old = state.start(token, config).value!!
        state.mutate(old.sessionId, token, "cancel")
        val cancelled = frame(); val cancelledHandles = cancelled.identities.values.map { it as Identity }
        val page = JsonObject().apply { addProperty("signature", "old"); add("page", cancelled.page.deepCopy()) }
        assertEquals("terminal_session", state.finishObservation(old, page, null, true, cancelled).error)
        assertTrue(cancelledHandles.all { it.closes == 1 })
        val next = state.start(token, config).value!!
        val stale = frame(); val staleHandles = stale.identities.values.map { it as Identity }
        assertEquals("stale_work", state.finishObservation(old, page, null, true, stale).error)
        assertTrue(staleHandles.all { it.closes == 1 })
        assertTrue(state.status(next.sessionId, token).value!!.get("leaseHeld").asBoolean)
        state.mutate(next.sessionId, token, "cancel")
        state.finishObservation(next, null, "cancelled", true)
        assertTrue(gate.tryStartExecution()); gate.finishExecution()
    }

    @Test fun missingContextCannotAuthorizeClickAndNonClickStillRequiresFullPage() {
        val gate = TestOperationGate()
        val state = AgentSessionState(object : AgentLease {
            override fun acquire(owner: String) = gate.tryStartAgent(owner)
            override fun held(owner: String) = gate.isAgentOwner(owner)
            override fun release(owner: String) = gate.finishAgent(owner)
        }, object : AgentClock {
            override fun elapsedMs() = 1_000L
            override fun wallMs() = 2_000L
        })
        val token = "owner-token-1234567890"
        val initial = state.start(token, AgentSessionConfig(10, 10_000, 5_000, 3, 3, actionValidationStrategy = "target-context-v1")).value!!
        val snapshot = frame()
        val page = JsonObject().apply { addProperty("signature", "old"); add("page", snapshot.page.deepCopy()) }
        val obs = state.finishObservation(initial, page, null, true).value!!.get("observationId").asString
        val click = state.reserveAction(initial.sessionId, token, "missing", obs, "click", "click-hash").value!!.ticket!!
        var dispatched = false
        assertEquals("stale_observation", state.dispatchAction(click, page, "click-hash", AgentActionRequest("click", "node-4", null), snapshot) {
            dispatched = true; true
        })
        val rejected = state.finishAction(click, null, "stale_observation").value!!
        assertEquals("context_unavailable", rejected.getAsJsonObject("actionValidation").get("reason").asString)
        assertFalse(dispatched)
        val wait = state.reserveAction(initial.sessionId, token, "wait", obs, "wait", "wait-hash").value!!.ticket!!
        val changed = page.deepCopy().apply { addProperty("signature", "changed") }
        assertEquals("stale_observation", state.dispatchAction(wait, changed, "wait-hash", AgentActionRequest("wait", null, null)) { true })
        val result = state.finishAction(wait, null, "stale_observation").value!!
        assertEquals("action_requires_full_page", result.getAsJsonObject("actionValidation").get("reason").asString)
        state.mutate(initial.sessionId, token, "end")
        snapshot.close()
    }
}
