package com.alipay.pi.workflow.agent

import com.alipay.pi.testing.TestOperationGate
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentTimelineStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val token = "owner-secret-1234567890"
    private val config = AgentSessionConfig(10, 10_000, 2_000, 3, 3)
    private class Clock : AgentClock {
        override fun elapsedMs() = 100L
        override fun wallMs() = 1_000L
    }
    private fun state(sink: AgentTimelineSink): AgentSessionState {
        val gate = TestOperationGate()
        return AgentSessionState(object : AgentLease {
            override fun acquire(owner: String) = gate.tryStartAgent(owner)
            override fun held(owner: String) = gate.isAgentOwner(owner)
            override fun release(owner: String) = gate.finishAgent(owner)
        }, Clock(), sink)
    }
    private fun page() = JsonObject().apply {
        addProperty("signature", "before")
        add("page", JsonObject().apply { addProperty("complete", true) })
    }

    @Test fun persistedTimelineBindsStepsWithoutWritingCallerSecrets() {
        val sink = AgentTimelineStore(temp.root)
        val state = state(sink)
        val ticket = state.start(token, config).value!!
        val observation = state.finishObservation(ticket, page(), null, true).value!!
        val id = observation.get("observationId").asString
        val work = state.reserveAction(ticket.sessionId, token, token, id, "back", "hash").value!!.ticket!!
        assertNull(state.dispatchAction(work, page(), "hash") { true })
        state.finishAction(work, page(), null)
        val invalid = state.reserveAction(ticket.sessionId, token, "bad-step", token, "back", "other").value!!.ticket!!
        assertEquals("stale_observation", state.dispatchAction(invalid, page(), "other") { true })
        state.finishAction(invalid, null, "stale_observation")
        state.mutate(ticket.sessionId, token, "end")
        assertEquals("owner_mismatch", state.timeline(ticket.sessionId, "wrong-owner-token-123").error)
        val timeline = state.timeline(ticket.sessionId, token).value!!
        assertTrue(timeline.get("timelineAvailable").asBoolean)
        assertTrue(timeline.get("timelineComplete").asBoolean)
        val file = File(temp.root, timeline.get("timelinePath").asString)
        val lines = file.readLines()
        assertFalse(lines.joinToString().contains(token))
        val events = lines.map { JsonParser.parseString(it).asJsonObject }
        assertEquals((1..events.size).toList(), events.map { it.get("sequence").asInt })
        assertTrue(events.any { it.get("type").asString == "action_settled" && it.has("stepIdSha256") })
        assertTrue(events.any { it.get("type").asString == "action_rejected" })
        assertEquals("session_terminal", events[events.size - 2].get("type").asString)
        assertFalse(sink.exists("../" + timeline.get("timelinePath").asString))
        assertFalse(sink.exists("harness_exports/agent-timelines/../../outside"))
    }

    @Test fun failedAppendIsReportedAndNeverResumedAsComplete() {
        var appends = 0
        val sink = object : AgentTimelineSink {
            override fun append(sessionId: String, event: JsonObject): String? =
                if (++appends == 1) "first" else null
            override fun exists(relativePath: String) = relativePath == "first"
        }
        val state = state(sink)
        val ticket = state.start(token, config).value!!
        state.finishObservation(ticket, page(), null, true)
        state.mutate(ticket.sessionId, token, "end")
        val timeline = state.timeline(ticket.sessionId, token).value!!
        assertTrue(timeline.get("timelineAvailable").asBoolean)
        assertFalse(timeline.get("timelineComplete").asBoolean)
        assertEquals(2, appends)
    }

    @Test fun sessionSymlinkCannotRedirectTimelineToAnotherDirectory() {
        val root = File(temp.root, "harness_exports/agent-timelines").apply { mkdirs() }
        val actual = File(root, "another-session").apply { mkdirs() }
        val id = "agent-session-00000000-0000-0000-0000-000000000000"
        Files.createSymbolicLink(File(root, id).toPath(), actual.toPath())
        val event = JsonObject().apply { addProperty("sequence", 1) }
        assertNull(AgentTimelineStore(temp.root).append(id, event))
        assertFalse(File(actual, "timeline.jsonl").exists())
    }
}
