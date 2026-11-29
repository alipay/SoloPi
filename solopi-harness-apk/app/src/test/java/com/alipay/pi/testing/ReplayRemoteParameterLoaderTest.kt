package com.alipay.pi.testing

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import com.alipay.pi.data.model.TestStep

class ReplayRemoteParameterLoaderTest {
    private val loader = ReplayRemoteParameterLoader(OkHttpClient())

    @Test fun replayResolvesCurrentUrlVariablesBeforeRealLocalRequests() = runBlocking {
        val server = ServerSocket(0, 2, InetAddress.getLoopbackAddress())
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = thread(name = "parameter-variable-test") {
            try {
                repeat(2) {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        val request = requireNotNull(input.readLine())
                        val path = request.split(' ')[1]
                        paths.add(path)
                        while (!input.readLine().isNullOrEmpty()) Unit
                        val body = if (path == "/first") """{"loaded":"first"}""" else """{"loaded":"second"}"""
                        socket.getOutputStream().bufferedWriter().use { output ->
                            output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n")
                            output.write("Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n")
                            output.write(body)
                        }
                    }
                }
            } catch (_: SocketException) { }
        }
        val source = """{"caseName":"parameters","operationLog":{"steps":[
            {"stepId":"first","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"path","allocValue":"first"}}},
            {"stepId":"load1","operationMethod":{"actionEnum":"LOAD_PARAM","encrypt":false,"operationParam":{"appUrl":"${'$'}{base}/${'$'}{path}"}}},
            {"stepId":"second","operationMethod":{"actionEnum":"LET","encrypt":false,"operationParam":{"allocKey":"path","allocValue":"second"}}},
            {"stepId":"load2","operationMethod":{"actionEnum":"LOAD_PARAM","encrypt":false,"operationParam":{"appUrl":"${'$'}{base}/${'$'}{path}"}}}]}}"""
        val converted = SoloPiCaseConverter.convert(source)
        org.junit.Assert.assertTrue(converted.error, converted.isSuccess)
        val hookCalls = AtomicInteger()
        val hooks = object : ReplayRuntimeInterpreter.Hooks {
            override suspend fun execute(step: TestStep) = true
            override suspend fun recordInternal(step: TestStep, passed: Boolean, error: String?, observed: String?, executionDurationMs: Long) = passed
            override suspend fun resolveNode(locator: Map<String, Any?>): Map<String, String>? = null
            override suspend fun loadParameters(url: String): Map<String, String> { hookCalls.incrementAndGet(); return loader.load(url) }
        }
        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val result = ReplayRuntimeInterpreter(converted.cases.single().steps, mapOf("base" to base)).run(hooks)
            org.junit.Assert.assertTrue(result.completed)
            assertEquals("second", result.variables["loaded"])
            assertEquals(listOf("/first", "/second"), paths.toList())
            val missing = ReplayRuntimeInterpreter(converted.cases.single().steps, emptyMap()).run(hooks)
            org.junit.Assert.assertFalse(missing.completed)
            assertEquals(2, hookCalls.get())
        } finally { server.close(); worker.join(2_000) }
    }

    @Test
    fun acceptsHttpsAndLoopbackHttpOnly() {
        assertEquals("https", loader.validateUrl("https://example.test/params").scheme)
        assertEquals("127.0.0.1", loader.validateUrl("http://127.0.0.1:8080/params").host)
        assertThrows(IllegalArgumentException::class.java) {
            loader.validateUrl("http://example.test/params")
        }
    }

    @Test
    fun parsesBoundedPrimitiveObject() {
        assertEquals(
            mapOf("environment" to "prod", "retry" to "2", "enabled" to "true"),
            loader.parseObject("""{"environment":"prod","retry":2,"enabled":true}""")
        )
        assertThrows(IllegalArgumentException::class.java) { loader.parseObject("[]") }
        assertThrows(IllegalArgumentException::class.java) { loader.parseObject("""{"bad-key":"x"}""") }
        assertThrows(IllegalArgumentException::class.java) { loader.parseObject("""{"nested":{"x":1}}""") }
    }

    @Test
    fun rejectsRedirectBeforeContactingRedirectTarget() {
        val requests = AtomicInteger()
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val worker = thread(name = "parameter-redirect-test") {
            try {
                repeat(2) {
                    server.accept().use { socket ->
                        requests.incrementAndGet()
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        val location = "http://127.0.0.1:${server.localPort}/params"
                        socket.getOutputStream().bufferedWriter().use { output ->
                            output.write("HTTP/1.1 302 Found\r\n")
                            output.write("Location: $location\r\n")
                            output.write("Content-Length: 0\r\n")
                            output.write("Connection: close\r\n\r\n")
                        }
                    }
                }
            } catch (_: SocketException) {
                // The main test closes the listener after the first rejected response.
            }
        }

        try {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { loader.load("http://127.0.0.1:${server.localPort}/redirect") }
            }
        } finally {
            server.close()
            worker.join(2_000)
        }
        assertEquals(1, requests.get())
    }

    @Test
    fun loadsSmallLoopbackResponseWithoutRequiringMaximumByteCount() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val body = """{"environment":"api30","retry":2}"""
        val worker = thread(name = "parameter-success-test") {
            try {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().bufferedWriter().use { output ->
                        output.write("HTTP/1.1 200 OK\r\n")
                        output.write("Content-Type: application/json\r\n")
                        output.write("Content-Length: ${body.toByteArray().size}\r\n")
                        output.write("Connection: close\r\n\r\n")
                        output.write(body)
                    }
                }
            } catch (_: SocketException) {
                // The listener is closed by the main test after the request completes.
            }
        }

        try {
            assertEquals(
                mapOf("environment" to "api30", "retry" to "2"),
                runBlocking { loader.load("http://127.0.0.1:${server.localPort}/params") }
            )
        } finally {
            server.close()
            worker.join(2_000)
        }
    }
}
