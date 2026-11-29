package com.alipay.pi.workflow.agent

import com.alipay.pi.testing.TestOperationGate
import com.alipay.pi.service.accessibility.AccessibilityUiEventClock
import com.google.gson.JsonObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AgentWorkflowCoordinatorTest {
    private val token = "test-owner-1234567890"
    private class Clock : AgentClock {
        override fun elapsedMs() = System.nanoTime() / 1_000_000
        override fun wallMs() = System.currentTimeMillis()
    }
    private fun session(gate: TestOperationGate) = AgentSessionState(object : AgentLease {
        override fun acquire(owner: String) = gate.tryStartAgent(owner)
        override fun held(owner: String) = gate.isAgentOwner(owner)
        override fun release(owner: String) = gate.finishAgent(owner)
    }, Clock())
    private fun page() = AgentPageResult(JsonObject().apply {
        addProperty("signature", "fixture"); add("page", JsonObject().apply { addProperty("complete", true) })
    })

    @Test fun virtualCapabilitiesReflectCurrentConnectionAndPermission() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var connection = false
            var permissions = false
            var mainCapture = true
            val screenshots = object : AgentScreenshotSource {
                override val supportsVirtual = true
                override val supportsVirtualOcr = true
                override val mainCaptureAvailable get() = mainCapture
                override suspend fun capture(sessionId: String): AgentScreenshotResult = error("not used")
                override fun discard(artifact: AgentScreenshotArtifact) = Unit
            }
            val coordinator = AgentWorkflowCoordinator(session(TestOperationGate()), AgentPageSource { page() }, { permissions }, scope,
                screenshots = screenshots, virtualFactory = AgentVirtualFactory { error("not used") }, virtualAvailable = { connection })
            suspend fun capability() = coordinator.execute(mapOf("type" to "capabilities"), false).data
            fun assertAvailable(value: JsonObject, expected: Boolean) {
                for (field in listOf("virtualScreenshotAvailable", "virtualVisualClickAvailable", "virtualVisualScrollAvailable"))
                    assertEquals(field, expected, value.get(field).asBoolean)
                assertTrue(value.get("virtualOcrBundled").asBoolean)
            }
            assertAvailable(capability(), false)
            assertFalse(capability().get("screenshotAvailable").asBoolean)
            connection = true
            assertAvailable(capability(), false)
            permissions = true
            assertAvailable(capability(), true)
            assertTrue(capability().get("screenshotAvailable").asBoolean)
            mainCapture = false
            assertFalse(capability().get("screenshotAvailable").asBoolean)
            mainCapture = true
            connection = false
            assertAvailable(capability(), false)
        } finally { scope.cancel() }
    }

    @Test fun invalidSessionBoundsUseProtocolErrorWithoutTakingLease() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gate = TestOperationGate()
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope)
            val invalid = listOf("maxSteps" to "0", "maxDurationMs" to "1800001", "idleTimeoutMs" to "bad",
                "maxRepeatedActions" to "21", "maxNoProgressSteps" to "9223372036854775808")
            for ((key, value) in invalid) {
                val result = coordinator.execute(mapOf("type" to "start", "ownerToken" to token, key to value), true)
                assertEquals("invalid_parameter", result.errorCode)
                assertTrue(result.message.startsWith("$key must be between "))
                assertTrue(gate.tryStartExecution())
                gate.finishExecution()
            }
        } finally { scope.cancel() }
    }

    @Test fun protectedSessionCapturesObservationsAndAdvertisesAvailableActions() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gate = TestOperationGate()
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope)
            assertEquals("adb_required", coordinator.execute(mapOf("type" to "start", "ownerToken" to token), false).errorCode)
            val caps = coordinator.execute(mapOf("type" to "capabilities"), false).data
            assertTrue(caps.get("partial").asBoolean)
            assertEquals(7, caps.getAsJsonArray("actions").size())
            assertEquals("virtual_screen_unavailable", coordinator.execute(mapOf("type" to "start", "ownerToken" to token, "screenMode" to "virtual"), true).errorCode)
            val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            assertTrue(start.success)
            val session = start.data.getAsJsonObject("session")
            assertEquals(session.get("settleStrategy").asString, caps.get("defaultSettleStrategy").asString)
            assertEquals(session.get("actionValidationStrategy").asString, caps.get("defaultActionValidationStrategy").asString)
            val id = start.data.getAsJsonObject("session").get("sessionId").asString
            withTimeout(2_000) {
                while (coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation").isJsonNull) delay(5)
            }
            val params = mapOf("sessionId" to id, "ownerToken" to token)
            assertEquals("owner_mismatch", coordinator.execute(params + mapOf("type" to "status", "ownerToken" to "wrong-owner-123456"), false).errorCode)
            val observation = coordinator.execute(params + ("type" to "observe"), false)
            assertTrue(observation.success)
            assertEquals("fixture", observation.data.getAsJsonObject("observation").get("signature").asString)
            assertEquals("adb_required", coordinator.execute(params + ("type" to "cancel"), false).errorCode)
            assertEquals("missing_parameter", coordinator.execute(params + ("type" to "act"), true).errorCode)
            assertTrue(coordinator.execute(params + ("type" to "end"), true).success)
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { scope.cancel() }
    }

    @Test fun virtualSessionUsesOnlyItsOwnResourceAndReleasesAfterEnd() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate()
            val mainCaptures = AtomicInteger(); val releases = AtomicInteger(); val launches = AtomicInteger()
            val control = object : AgentVirtualControl {
                override suspend fun create() = true
                override suspend fun launch() = launches.incrementAndGet() == 1
                override fun capture() = page().also { result -> result.page!!.getAsJsonObject("page").apply {
                    addProperty("displayId", 7)
                    add("windowBounds", JsonObject().apply {
                        addProperty("left", 0); addProperty("top", 0); addProperty("right", 100); addProperty("bottom", 200)
                    })
                } }
                override fun displayId() = 7
                override suspend fun release() = releases.incrementAndGet() == 1
            }
            val screenshots = object : AgentScreenshotSource {
                override val supportsVirtual = true
                override suspend fun capture(sessionId: String): AgentScreenshotResult = error("main capture used")
                override suspend fun captureVirtual(sessionId: String, displayId: Int, bounds: AgentBounds) =
                    AgentScreenshotResult(AgentScreenshotArtifact(File("/test-only/unwritten"), JsonObject()))
                override fun discard(artifact: AgentScreenshotArtifact) = Unit
            }
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { mainCaptures.incrementAndGet(); page() },
                { true }, scope, screenshots = screenshots, events = { AccessibilityUiEventClock.Snapshot(7, 0, true) },
                virtualFactory = AgentVirtualFactory { control }, virtualAvailable = { true })
            val args = mapOf("type" to "start", "ownerToken" to token, "screenMode" to "virtual", "targetPackage" to "example.test")
            assertTrue(coordinator.execute(mapOf("type" to "capabilities"), false).data.getAsJsonArray("screenModes").any { it.asString == "virtual" })
            assertEquals("invalid_target_package", coordinator.execute(args + ("targetPackage" to "bad"), true).errorCode)
            assertEquals("virtual_strategy_unsupported", coordinator.execute(args + ("actionValidationStrategy" to "target-context-v1"), true).errorCode)
            val started = coordinator.execute(args, true)
            assertTrue(started.success)
            val id = started.data.getAsJsonObject("session").get("sessionId").asString
            val params = mapOf("sessionId" to id, "ownerToken" to token)
            val observation = withTimeout(2_000) {
                var found: JsonObject? = null
                while (found == null) {
                    val result = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                    if (!result.isJsonNull) found = result.asJsonObject else delay(5)
                }
                found
            }
            assertTrue(observation.get("screenshotAvailable").asBoolean)
            val notification = coordinator.execute(params + ("type" to "notification-status"), false)
            assertTrue(notification.success)
            assertEquals(setOf("available", "epoch", "sequence"), notification.data.getAsJsonObject("notification").keySet())
            assertEquals("owner_mismatch", coordinator.execute(params + mapOf("type" to "notification-status", "ownerToken" to "wrong-owner-123456"), false).errorCode)
            assertEquals("virtual_action_unsupported", coordinator.execute(params + mapOf("type" to "act", "stepId" to "unsupported", "observationId" to observation.get("observationId").asString, "action" to "home"), true).errorCode)
            assertEquals(0, mainCaptures.get())
            assertEquals(1, launches.get())
            assertTrue(coordinator.execute(params + ("type" to "end"), true).success)
            assertEquals("terminal_session", coordinator.execute(params + ("type" to "notification-status"), false).errorCode)
            withTimeout(2_000) {
                while (coordinator.execute(params + ("type" to "status"), false).data.getAsJsonObject("session").get("cleanupPending").asBoolean) delay(5)
            }
            assertEquals(1, releases.get())
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { scope.cancel() }
    }

    @Test fun virtualOcrNeedsFreshMatchingPixelsAndDiscardsOnlyVerificationImage() = runBlocking {
        for (matching in listOf(true, false)) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val captures = AtomicInteger(); val discarded = mutableListOf<String>()
                val control = object : AgentVirtualControl {
                    override suspend fun create() = true
                    override suspend fun launch() = true
                    override fun displayId() = 7
                    override suspend fun release() = true
                    override fun capture() = page().also { result -> result.page!!.getAsJsonObject("page").apply {
                        addProperty("displayId", 7)
                        add("windowBounds", JsonObject().apply {
                            addProperty("left", 0); addProperty("top", 0); addProperty("right", 100); addProperty("bottom", 200)
                        })
                    } }
                }
                val source = object : AgentScreenshotSource {
                    override val supportsVirtual = true
                    override val supportsVirtualOcr = true
                    override suspend fun capture(sessionId: String) = error("unexpected main capture")
                    override suspend fun captureVirtual(sessionId: String, displayId: Int, bounds: AgentBounds): AgentScreenshotResult {
                        val number = captures.incrementAndGet()
                        return AgentScreenshotResult(AgentScreenshotArtifact(File("/fixture/$number"), JsonObject().apply {
                            addProperty("width", 100); addProperty("height", 200); addProperty("fixture", number)
                        }))
                    }
                    override suspend fun recognizeVirtual(sessionId: String, image: JsonObject, page: JsonObject) = JsonObject().apply {
                        addProperty("current", true); add("lines", com.google.gson.JsonArray())
                    }
                    override fun compareVirtualRegionBatch(sessionId: String, before: JsonObject, after: JsonObject, regions: List<AgentBounds>): Boolean {
                        assertEquals(1, before.get("fixture").asInt); assertEquals(2, after.get("fixture").asInt)
                        return matching
                    }
                    override fun discard(artifact: AgentScreenshotArtifact) { synchronized(discarded) { discarded.add(artifact.file.name) } }
                }
                val coordinator = AgentWorkflowCoordinator(session(TestOperationGate()), AgentPageSource { page() }, { true }, scope,
                    screenshots = source, events = { AccessibilityUiEventClock.Snapshot(7, 0, true) },
                    virtualFactory = AgentVirtualFactory { control }, virtualAvailable = { true })
                val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token, "screenMode" to "virtual", "targetPackage" to "example.test"), true)
                val id = start.data.getAsJsonObject("session").get("sessionId").asString
                val observed = withTimeout(2_000) {
                    var value: JsonObject? = null
                    while (value == null) {
                        val item = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                        if (item.isJsonNull) delay(5) else value = item.asJsonObject
                    }
                    value
                }
                assertEquals(1, observed.getAsJsonObject("screenshotArtifact").get("fixture").asInt)
                if (matching) assertTrue(observed.getAsJsonObject("ocr").get("current").asBoolean)
                else assertEquals("ocr_pixels_changed", observed.get("ocrError").asString)
                assertEquals(listOf("2"), synchronized(discarded) { discarded.toList() })
                assertTrue(coordinator.execute(mapOf("type" to "end", "sessionId" to id, "ownerToken" to token), true).success)
            } finally { scope.cancel() }
        }
    }

    @Test fun virtualCreationCancelledBeforeLaunchIsCleanedWithoutLaunching() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CompletableDeferred<Unit>(); val resume = CompletableDeferred<Unit>()
        try {
            val gate = TestOperationGate(); val launches = AtomicInteger(); val releases = AtomicInteger()
            val control = object : AgentVirtualControl {
                override suspend fun create(): Boolean { entered.complete(Unit); resume.await(); return true }
                override suspend fun launch() = launches.incrementAndGet() > 0
                override fun capture() = page()
                override suspend fun release() = releases.incrementAndGet() > 0
            }
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope,
                virtualFactory = AgentVirtualFactory { control }, virtualAvailable = { true })
            val started = coordinator.execute(mapOf("type" to "start", "ownerToken" to token, "screenMode" to "virtual", "targetPackage" to "example.test"), true)
            val id = started.data.getAsJsonObject("session").get("sessionId").asString
            withTimeout(2_000) { entered.await() }
            val params = mapOf("sessionId" to id, "ownerToken" to token)
            assertTrue(coordinator.execute(params + ("type" to "cancel"), true).success)
            assertFalse(gate.tryStartExecution())
            resume.complete(Unit)
            withTimeout(2_000) {
                while (coordinator.execute(params + ("type" to "status"), false).data.getAsJsonObject("session").get("cleanupPending").asBoolean) delay(5)
            }
            assertEquals(0, launches.get()); assertEquals(1, releases.get())
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { resume.complete(Unit); scope.cancel() }
    }

    @Test fun virtualScreenshotRequiresSameDisplayPageAndEventGeneration() = runBlocking {
        for (mode in listOf("stable", "recent", "transition", "changed", "protected")) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val eventSequence = AtomicInteger(1); val discarded = AtomicInteger(); val captures = AtomicInteger()
                val eventCalls = AtomicInteger(); val recentEventAt = java.util.concurrent.atomic.AtomicLong()
                val firstCaptureAt = java.util.concurrent.atomic.AtomicLong()
                val virtualPage = {
                    page().also { result -> result.page!!.getAsJsonObject("page").apply {
                        addProperty("displayId", 7)
                        add("windowBounds", JsonObject().apply {
                            addProperty("left", 0); addProperty("top", 0); addProperty("right", 100); addProperty("bottom", 200)
                        })
                    } }
                }
                val control = object : AgentVirtualControl {
                    override suspend fun create() = true
                    override suspend fun launch() = true
                    override fun capture() = virtualPage()
                    override fun displayId() = 7
                    override suspend fun release() = true
                }
                val source = object : AgentScreenshotSource {
                    override val supportsVirtual = true
                    override suspend fun capture(sessionId: String): AgentScreenshotResult = error("main capture used")
                    override suspend fun captureVirtual(sessionId: String, displayId: Int, bounds: AgentBounds): AgentScreenshotResult {
                        assertEquals(7, displayId); assertEquals(AgentBounds(0, 0, 100, 200), bounds)
                        firstCaptureAt.compareAndSet(0, System.nanoTime())
                        val count = captures.incrementAndGet()
                        if (mode == "protected") return AgentScreenshotResult(error = "virtual_protected_or_blank_frame")
                        if (mode == "transition" && count == 1) return AgentScreenshotResult(error = "virtual_window_unavailable")
                        if (mode == "changed") eventSequence.incrementAndGet()
                        return AgentScreenshotResult(AgentScreenshotArtifact(File("/test-only/unwritten"), JsonObject()))
                    }
                    override fun discard(artifact: AgentScreenshotArtifact) { discarded.incrementAndGet() }
                }
                val coordinator = AgentWorkflowCoordinator(session(TestOperationGate()), AgentPageSource { error("main page used") },
                    { true }, scope, screenshots = source,
                    events = {
                        val last = if (mode == "recent" && eventCalls.getAndIncrement() == 0) {
                            val now = System.nanoTime(); recentEventAt.set(now); now / 1_000_000L
                        } else 0L
                        AccessibilityUiEventClock.Snapshot(eventSequence.get().toLong(), last, true)
                    },
                    virtualFactory = AgentVirtualFactory { control }, virtualAvailable = { true })
                val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token,
                    "screenMode" to "virtual", "targetPackage" to "example.test"), true)
                val id = start.data.getAsJsonObject("session").get("sessionId").asString
                val result = withTimeout(2_000) {
                    var value: JsonObject? = null
                    while (value == null) {
                        val current = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data
                        if (!current.get("observation").isJsonNull || current.getAsJsonObject("session").get("terminal").asBoolean) value = current
                        else delay(5)
                    }
                    value
                }
                if (mode == "protected" || mode == "changed") {
                    assertTrue(result.get("observation").isJsonNull)
                    assertEquals(if (mode == "protected") "virtual_protected_or_blank_frame" else "page_changed_during_capture",
                        result.getAsJsonObject("session").get("terminalReason").asString)
                    assertEquals(if (mode == "changed") 3 else 0, discarded.get())
                } else {
                    val observed = result.getAsJsonObject("observation")
                    assertTrue(observed.get("screenshotAvailable").asBoolean)
                    assertEquals(if (mode == "transition") 2 else 1, captures.get())
                    assertEquals(0, discarded.get())
                    if (mode == "recent") assertTrue("Recent events should delay capture",
                        firstCaptureAt.get() - recentEventAt.get() >= 35_000_000L)
                    coordinator.execute(mapOf("type" to "end", "sessionId" to id, "ownerToken" to token), true)
                }
            } finally { scope.cancel() }
        }
    }

    @Test fun actionIsAsynchronousIdempotentAndProtected() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate()
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope)
            val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = start.data.getAsJsonObject("session").get("sessionId").asString
            val obs = withTimeout(2_000) {
                var observationId: String? = null
                while (observationId == null) {
                    val result = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                    if (!result.isJsonNull) observationId = result.asJsonObject.get("observationId").asString else delay(5)
                }
                observationId
            }
            val request = mapOf("type" to "act", "sessionId" to id, "ownerToken" to token,
                "stepId" to "test-step", "observationId" to obs, "action" to "wait", "durationMs" to "100")
            assertEquals("adb_required", coordinator.execute(request, false).errorCode)
            assertTrue(coordinator.execute(request, true).success)
            assertTrue(coordinator.execute(request, true).data.get("duplicate").asBoolean)
            assertEquals("step_id_conflict", coordinator.execute(request + ("durationMs" to "200"), true).errorCode)
            withTimeout(5_000) {
                while (true) {
                    val result = coordinator.execute(request + ("type" to "receipt"), false)
                    if (result.data.getAsJsonObject("receipt").get("status").asString == "succeeded") break
                    delay(5)
                }
            }
            assertEquals("owner_mismatch", coordinator.execute(request + mapOf("type" to "receipt", "ownerToken" to "wrong-owner-123456"), false).errorCode)
            assertTrue(coordinator.execute(request + ("type" to "end"), true).success)
        } finally { scope.cancel() }
    }

    @Test fun inputUsesObservedNodeAndDoesNotExposeActionArgumentsInReceipt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate()
            var submitted: AgentActionRequest? = null
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope,
                AgentActionExecutor { action, signature, complete -> submitted = action; (signature == "fixture").also(complete) })
            val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = start.data.getAsJsonObject("session").get("sessionId").asString
            val obs = withTimeout(2_000) {
                var observationId: String? = null
                while (observationId == null) {
                    val result = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                    if (!result.isJsonNull) observationId = result.asJsonObject.get("observationId").asString else delay(5)
                }
                observationId
            }
            val request = mapOf("type" to "act", "sessionId" to id, "ownerToken" to token, "stepId" to "input-step",
                "observationId" to obs, "action" to "input", "nodeId" to "node-2", "text" to "fixture-private-input")
            assertEquals("invalid_action", coordinator.execute(request - "nodeId", true).errorCode)
            assertTrue(coordinator.execute(request, true).success)
            assertEquals("step_id_conflict", coordinator.execute(request + ("text" to "different"), true).errorCode)
            val receipt = withTimeout(5_000) {
                var value: JsonObject? = null
                while (value == null) {
                    val current = coordinator.execute(request + ("type" to "receipt"), false).data.getAsJsonObject("receipt")
                    if (current.get("status").asString == "succeeded") value = current else delay(5)
                }
                value
            }
            assertEquals("node-2", submitted?.nodeId)
            assertEquals("fixture-private-input", submitted?.text)
            assertFalse(receipt.toString().contains("fixture-private-input"))
            val timing = receipt.getAsJsonObject("settledObservation").getAsJsonObject("settleTiming")
            assertFalse(timing.get("settled").asBoolean)
            assertTrue(timing.get("timedOut").asBoolean)
            assertTrue(coordinator.execute(request + ("type" to "end"), true).success)
        } finally { scope.cancel() }
    }

    @Test fun cancelledInitialCaptureDoesNotReleaseLeaseUntilItReturns() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            val gate = TestOperationGate()
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource {
                entered.countDown(); release.await(3, TimeUnit.SECONDS); page()
            }, { true }, scope)
            val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = start.data.getAsJsonObject("session").get("sessionId").asString
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val cancelled = coordinator.execute(mapOf("type" to "cancel", "sessionId" to id, "ownerToken" to token), true)
            assertTrue(cancelled.data.getAsJsonObject("session").get("cleanupPending").asBoolean)
            assertFalse(gate.tryStartExecution())
            release.countDown()
            withTimeout(2_000) {
                while (coordinator.execute(mapOf("type" to "status", "sessionId" to id, "ownerToken" to token), false)
                    .data.getAsJsonObject("session").get("cleanupPending").asBoolean) delay(5)
            }
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun terminalResourceCleanupRunsOnceAndProtectedRetryRetainsLease() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate()
            val state = session(gate)
            val ticket = state.start(token, AgentSessionConfig(10, 10_000, 5_000, 3, 3)).value!!
            val attempted = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            assertTrue(state.attachResource(ticket, AgentSessionResource {
                val count = attempts.incrementAndGet()
                attempted.complete(Unit)
                count > 1
            }))
            state.finishObservation(ticket, page().page, null, true)
            val coordinator = AgentWorkflowCoordinator(state, AgentPageSource { page() }, { true }, scope)
            val params = mapOf("sessionId" to ticket.sessionId, "ownerToken" to token)
            assertTrue(coordinator.execute(params + ("type" to "cancel"), true).success)
            withTimeout(2_000) { attempted.await() }
            assertFalse(gate.tryStartExecution())
            assertEquals("adb_required", coordinator.execute(params + ("type" to "cleanup"), false).errorCode)
            assertEquals("owner_mismatch", coordinator.execute(params + mapOf("type" to "cleanup", "ownerToken" to "wrong-owner-123456"), true).errorCode)
            withTimeout(2_000) {
                while (!coordinator.execute(params + ("type" to "cleanup"), true).success) delay(10)
            }
            assertEquals(2, attempts.get())
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { scope.cancel() }
    }

    @Test fun cancelledGestureAndCancelledScopeHoldLeaseUntilPlatformCallback() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val callback = AtomicReference<((Boolean) -> Unit)?>()
        val entered = CountDownLatch(1)
        try {
            val gate = TestOperationGate()
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope,
                AgentActionExecutor { _, _, complete -> callback.set(complete); entered.countDown(); true })
            val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = start.data.getAsJsonObject("session").get("sessionId").asString
            val obs = withTimeout(2_000) {
                var observationId: String? = null
                while (observationId == null) {
                    val value = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                    if (!value.isJsonNull) observationId = value.asJsonObject.get("observationId").asString else delay(5)
                }
                observationId
            }
            val params = mapOf("sessionId" to id, "ownerToken" to token)
            val request = params + mapOf("type" to "act", "stepId" to "gesture", "observationId" to obs,
                "action" to "longClick", "nodeId" to "node-1", "durationMs" to "1000")
            assertTrue(coordinator.execute(request, true).success)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(coordinator.execute(params + ("type" to "cancel"), true).data.getAsJsonObject("session").get("cleanupPending").asBoolean)
            scope.cancel()
            assertFalse(gate.tryStartExecution())
            callback.get()!!.invoke(false)
            withTimeout(2_000) {
                while (coordinator.execute(params + ("type" to "status"), false).data.getAsJsonObject("session").get("cleanupPending").asBoolean) delay(5)
            }
            assertEquals("failed", coordinator.execute(params + mapOf("type" to "receipt", "stepId" to "gesture"), false)
                .data.getAsJsonObject("receipt").get("status").asString)
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { callback.get()?.invoke(false); scope.cancel() }
    }

    @Test fun changedPageDiscardsScreenshotInsteadOfAttachingWrongEvidence() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate()
            val captures = AtomicInteger()
            val discarded = AtomicInteger()
            val source = object : AgentScreenshotSource {
                override suspend fun capture(sessionId: String) = AgentScreenshotResult(AgentScreenshotArtifact(
                    File("/test-only/unwritten"), JsonObject().apply { addProperty("relative_path", "fixture") }))
                override fun discard(artifact: AgentScreenshotArtifact) { discarded.incrementAndGet() }
            }
            val pages = AgentPageSource {
                page().also { it.page!!.addProperty("signature", if (captures.incrementAndGet() == 1) "before" else "after") }
            }
            val coordinator = AgentWorkflowCoordinator(session(gate), pages, { true }, scope, screenshots = source)
            val started = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = started.data.getAsJsonObject("session").get("sessionId").asString
            val observed = withTimeout(2_000) {
                var value: JsonObject? = null
                while (value == null) {
                    val result = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                    if (!result.isJsonNull) value = result.asJsonObject else delay(5)
                }
                value
            }
            assertFalse(observed.get("screenshotAvailable").asBoolean)
            assertEquals("page_changed_during_capture", observed.get("screenshotError").asString)
            assertFalse(observed.has("screenshotArtifact"))
            assertEquals(1, discarded.get())
            assertTrue(coordinator.execute(mapOf("type" to "end", "sessionId" to id, "ownerToken" to token), true).success)
        } finally { scope.cancel() }
    }

    @Test fun cancelledScreenshotKeepsLeaseAndDiscardsUnpublishedArtifact() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val discarded = AtomicInteger()
        try {
            val gate = TestOperationGate()
            val source = object : AgentScreenshotSource {
                override suspend fun capture(sessionId: String): AgentScreenshotResult {
                    entered.countDown(); release.await(3, TimeUnit.SECONDS)
                    return AgentScreenshotResult(AgentScreenshotArtifact(File("/test-only/unwritten"), JsonObject()))
                }
                override fun discard(artifact: AgentScreenshotArtifact) { discarded.incrementAndGet() }
            }
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope, screenshots = source)
            val started = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = started.data.getAsJsonObject("session").get("sessionId").asString
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val params = mapOf("sessionId" to id, "ownerToken" to token)
            assertTrue(coordinator.execute(params + ("type" to "cancel"), true).data.getAsJsonObject("session").get("cleanupPending").asBoolean)
            assertFalse(gate.tryStartExecution())
            release.countDown()
            withTimeout(2_000) {
                while (coordinator.execute(params + ("type" to "status"), false).data.getAsJsonObject("session").get("cleanupPending").asBoolean) delay(5)
            }
            assertEquals(1, discarded.get())
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun screenshotIsDiscardedWhenPostCapturePageCheckThrows() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate(); val calls = AtomicInteger(); val discarded = AtomicInteger()
            val screenshots = object : AgentScreenshotSource {
                override suspend fun capture(sessionId: String) = AgentScreenshotResult(AgentScreenshotArtifact(File("/test-only/unwritten"), JsonObject()))
                override fun discard(artifact: AgentScreenshotArtifact) { discarded.incrementAndGet() }
            }
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource {
                if (calls.incrementAndGet() == 1) page() else throw IllegalStateException("fixture error")
            }, { true }, scope, screenshots = screenshots)
            val start = coordinator.execute(mapOf("type" to "start", "ownerToken" to token), true)
            val id = start.data.getAsJsonObject("session").get("sessionId").asString
            withTimeout(2_000) {
                while (coordinator.execute(mapOf("type" to "status", "sessionId" to id, "ownerToken" to token), false)
                    .data.getAsJsonObject("session").get("active").asBoolean) delay(5)
            }
            assertEquals(1, discarded.get())
            assertTrue(gate.tryStartExecution()); gate.finishExecution()
        } finally { scope.cancel() }
    }

    @Test fun eventStableStrategyIsAppliedToInitialObserveAndAction() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val gate = TestOperationGate()
            val coordinator = AgentWorkflowCoordinator(session(gate), AgentPageSource { page() }, { true }, scope,
                events = { AccessibilityUiEventClock.Snapshot(7, 0, true) })
            val started = coordinator.execute(mapOf("type" to "start", "ownerToken" to token, "settleStrategy" to "event-stable-v1"), true)
            val id = started.data.getAsJsonObject("session").get("sessionId").asString
            val params = mapOf("sessionId" to id, "ownerToken" to token)
            val initial = withTimeout(3_000) {
                var result: JsonObject? = null
                while (result == null) {
                    val value = coordinator.execute(mapOf("type" to "start-status", "ownerToken" to token), false).data.get("observation")
                    if (!value.isJsonNull) result = value.asJsonObject else delay(5)
                }
                result
            }
            assertEquals("event-stable-v1", initial.getAsJsonObject("settleTiming").get("strategy").asString)
            val observed = coordinator.execute(params + ("type" to "observe"), false)
            assertEquals("event-stable-v1", observed.data.getAsJsonObject("observation").getAsJsonObject("settleTiming").get("strategy").asString)
            val observation = observed.data.getAsJsonObject("observation").get("observationId").asString
            val request = params + mapOf("type" to "act", "stepId" to "wait-event", "observationId" to observation,
                "action" to "wait", "durationMs" to "100")
            assertTrue(coordinator.execute(request, true).success)
            val receipt = withTimeout(5_000) {
                var result: JsonObject? = null
                while (result == null) {
                    val current = coordinator.execute(params + mapOf("type" to "receipt", "stepId" to "wait-event"), false)
                        .data.getAsJsonObject("receipt")
                    if (current.get("status").asString != "accepted") result = current else delay(5)
                }
                result
            }
            assertEquals("succeeded", receipt.get("status").asString)
            val timing = receipt.getAsJsonObject("settledObservation").getAsJsonObject("settleTiming")
            assertEquals("event-stable-v1", timing.get("strategy").asString)
            assertTrue(timing.get("timedOut").asBoolean)
            assertTrue(coordinator.execute(params + ("type" to "end"), true).success)
        } finally { scope.cancel() }
    }
}
