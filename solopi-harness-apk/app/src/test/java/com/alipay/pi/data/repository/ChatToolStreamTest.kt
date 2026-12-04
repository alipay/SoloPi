package com.alipay.pi.data.repository

import com.alipay.pi.ui.chat.StreamEvent
import com.alipay.pi.ui.chat.draftReply
import com.google.gson.Gson
import java.io.BufferedReader
import java.io.StringReader
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ChatToolStreamTest {
    @Test
    fun previewCanShowThreeTextChunksBeforeTerminalEventIsReleased() = runBlocking {
        val frames = listOf("First", " **second**", " third").map { text ->
            "data: {\"choices\":[{\"delta\":{\"content\":\"$text\"}}]}"
        } + "data: [DONE]"
        val available = Semaphore(0)
        val reader = object : BufferedReader(StringReader("")) {
            var index = 0
            override fun readLine(): String? {
                check(available.tryAcquire(3, TimeUnit.SECONDS))
                return frames.getOrNull(index++)
            }
        }
        val events = Channel<StreamEvent>(1)
        val producer = async(Dispatchers.IO) {
            try {
                readToolStream(reader, Gson(), { events.trySendBlocking(it).isSuccess }, strict = true)
            } finally {
                events.close()
            }
        }
        withTimeout(5_000) {
            val draft = StringBuilder()
            for (expected in listOf("First", "First **second**", "First **second** third")) {
                available.release()
                draft.append((events.receive() as StreamEvent.Content).text)
                assertEquals(expected, draftReply(draft.toString(), emptySet()))
                assertTrue(events.tryReceive().isFailure)
            }
            available.release()
            assertEquals(StreamEvent.Done(null), events.receive())
            producer.await()
        }
    }

    @Test
    fun slowConsumerReceivesEveryChunkInOrder() = runBlocking {
        val payload = buildString {
            repeat(200) { append("data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n\n") }
            append("data: [DONE]\n\n")
        }
        val channel = Channel<StreamEvent>(1)
        val producer = async(Dispatchers.IO) {
            try {
                readToolStream(BufferedReader(StringReader(payload)), Gson(), { channel.trySendBlocking(it).isSuccess })
            } finally {
                channel.close()
            }
        }
        val received = mutableListOf<StreamEvent>()
        withTimeout(10_000) {
            for (event in channel) {
                received += event
                delay(1)
            }
            producer.await()
        }
        assertEquals((0 until 200).map { it.toString() }, received.filterIsInstance<StreamEvent.Content>().map { it.text })
        assertEquals(1, received.filterIsInstance<StreamEvent.Done>().size)
    }

    @Test
    fun closingConsumerUnblocksProducerWithoutReadingRemainingEvents() = runBlocking {
        val payload = buildString {
            repeat(500) { append("data: {\"choices\":[{\"delta\":{\"content\":\"$it\"}}]}\n") }
        }
        val reader = TrackingReader(payload)
        val channel = Channel<StreamEvent>(1)
        val producer = async(Dispatchers.IO) {
            readToolStream(reader, Gson(), { channel.trySendBlocking(it).isSuccess })
        }
        withTimeout(5_000) {
            channel.receive()
            channel.cancel()
            producer.await()
        }
        assertTrue(reader.linesRead < 500)
    }

    @Test
    fun malformedAndNullChunksDoNotHideFollowingToolCalls() {
        val payload = """
            : heartbeat
            data: invalid
            data: null
            DATA: {"choices":[{"delta":{"content":"ok","tool_calls":[{"index":2,"id":"call","function":{"name":"lookup","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}
            data: [DONE]
            data: {"choices":[{"delta":{"content":"ignored"}}]}
        """.trimIndent()
        val events = mutableListOf<StreamEvent>()
        var malformed = 0
        readToolStream(BufferedReader(StringReader(payload)), Gson(), { events.add(it) }, onMalformed = { malformed++ })
        assertEquals(2, malformed)
        assertEquals(StreamEvent.Content("ok"), events[0])
        assertEquals(StreamEvent.ToolCallDelta(2, "call", "lookup", "{}"), events[1])
        assertEquals(StreamEvent.Done("tool_calls"), events[2])
        assertEquals(3, events.size)
    }

    @Test
    fun readFailurePropagatesWithoutEmittingCompletion() {
        val events = mutableListOf<StreamEvent>()
        val reader = object : BufferedReader(StringReader("")) {
            var first = true
            override fun readLine(): String {
                if (first) {
                    first = false
                    return "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}"
                }
                throw IOException("disconnected")
            }
        }
        val failure = assertThrows(IOException::class.java) {
            readToolStream(reader, Gson(), { events.add(it) })
        }
        assertEquals("disconnected", failure.message)
        assertEquals(listOf(StreamEvent.Content("partial")), events)
    }

    @Test
    fun strictStreamRejectsMalformedAndNullChunksBeforeDone() {
        listOf("invalid", "null", "{\"choices\": [").forEach { invalid ->
            val payload = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n" +
                "data: $invalid\ndata: [DONE]\n"
            val events = mutableListOf<StreamEvent>()
            val error = assertThrows(IOException::class.java) {
                readToolStream(BufferedReader(StringReader(payload)), Gson(), { events.add(it) }, strict = true)
            }
            assertTrue(error.message.orEmpty().startsWith("Malformed model stream chunk"))
            assertEquals(listOf(StreamEvent.Content("partial")), events)
        }
    }

    @Test
    fun multilineFramesAndLegacyLinesShareOneTerminalEvent() {
        val payload = """
            : heartbeat
            event: message
            data: {"choices":[{
            data: "delta":{"content":"hello 世界"}}]}

            data: {"choices":[{"delta":{"content":"!"}}]}
            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}
            data: [DONE]
        """.trimIndent()
        val events = mutableListOf<StreamEvent>()
        readToolStream(BufferedReader(StringReader(payload)), Gson(), { events.add(it) }, strict = true)
        assertEquals(listOf(StreamEvent.Content("hello 世界"), StreamEvent.Content("!"), StreamEvent.Done("stop")), events)
    }

    @Test
    fun eofWithoutCompletionAndInBandErrorsNeverComplete() {
        val partial = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n"
        listOf(
            partial,
            partial + "data: {\"error\":{\"message\":\"private provider details\"}}\n",
            partial + "data: {\"choices\":[] }\n"
        ).forEach { payload ->
            val events = mutableListOf<StreamEvent>()
            val error = assertThrows(IOException::class.java) {
                readToolStream(BufferedReader(StringReader(payload)), Gson(), { events.add(it) }, strict = true)
            }
            assertTrue(!error.message.orEmpty().contains("private provider details"))
            assertEquals(listOf(StreamEvent.Content("partial")), events)
        }
    }

    @Test
    fun providerErrorsFailEvenInCompatibleMode() {
        assertThrows(IOException::class.java) {
            readToolStream(BufferedReader(StringReader("data: {\"error\":{}}\ndata: [DONE]\n")), Gson(), { true })
        }
    }

    @Test
    fun doneOnlyProtocolRemainsCompatibleAndLengthReasonIsPreserved() {
        listOf("[DONE]" to null, "{\"choices\":[{\"finish_reason\":\"length\"}]}" to "length").forEach { (chunk, reason) ->
            val events = mutableListOf<StreamEvent>()
            readToolStream(BufferedReader(StringReader("data: $chunk\ndata: [DONE]\n")), Gson(), { events.add(it) }, strict = true)
            assertEquals(listOf(StreamEvent.Done(reason)), events)
        }
    }

    @Test
    fun consumerCanCancelDuringMultilineFrame() {
        val reader = TrackingReader("data: {\"choices\":[{\ndata: \"delta\":{\"content\":\"first\"}}]}\ndata: [DONE]\n")
        readToolStream(reader, Gson(), { false }, strict = true)
        assertEquals(2, reader.linesRead)
    }

    @Test
    fun doneAfterUnclosedJsonFailsImmediatelyWithoutReadingTheConnectionAgain() {
        val reader = object : BufferedReader(StringReader("")) {
            var reads = 0
            override fun readLine(): String {
                reads++
                return when (reads) {
                    1 -> "data: {\"choices\":["
                    2 -> "data: [DONE]"
                    else -> throw AssertionError("Must not await EOF or another heartbeat after DONE")
                }
            }
        }
        listOf(false, true).forEach { strict ->
            reader.reads = 0
            val events = mutableListOf<StreamEvent>()
            assertThrows(IOException::class.java) {
                readToolStream(reader, Gson(), { events.add(it) }, strict = strict)
            }
            assertEquals(2, reader.reads)
            assertTrue(events.isEmpty())
        }
    }

    private class TrackingReader(payload: String) : BufferedReader(StringReader(payload)) {
        var linesRead = 0
            private set

        override fun readLine(): String? = super.readLine().also { if (it != null) linesRead++ }
    }
}
