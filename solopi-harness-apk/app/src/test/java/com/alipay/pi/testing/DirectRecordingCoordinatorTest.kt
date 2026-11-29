package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectRecordingCoordinatorTest {
    @Test fun pausedSessionKeepsDraftAndResumesWithoutDeduplicatingNextAction() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app")
        val id = requireNotNull(session.state.value.recordingId)
        val click = interaction(DirectInteractionType.CLICK, 100, packageName = "demo.app", text = "Same")
        session.accept(click)
        assertFalse(session.setPaused("stale", true))
        assertTrue(session.setPaused(id, true))
        session.accept(click.copy(timestampMs = 200, text = "Ignored"))
        assertFalse(session.appendManual(com.alipay.pi.data.model.TestStep(toolName = "phone_press_back"), id))
        assertTrue(session.setPaused(id, false))
        session.accept(click.copy(timestampMs = 300))
        assertEquals(listOf("phone_open_app", "phone_click_element", "phone_click_element"),
            session.state.value.steps.map { it.toolName })
        assertEquals(id, session.state.value.recordingId)
        session.stop()
        assertFalse(session.state.value.isPaused)
        assertFalse(session.setPaused(id, true))
    }
    @Test fun homeThenReturnRecordsTargetTransition() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app")
        val id = requireNotNull(session.state.value.recordingId)
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 100, packageName = "demo.app"))
        assertTrue(session.appendManual(com.alipay.pi.data.model.TestStep(toolName = "phone_press_home"), id))
        session.markForegroundDeparture("stale")
        assertEquals("demo.app", session.state.value.currentPackage)
        session.markForegroundDeparture(id)
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 200, packageName = "demo.app"))
        assertEquals(listOf("phone_open_app", "phone_press_home", "phone_open_app"),
            session.state.value.steps.map { it.toolName })
    }
    @Test fun manualStepPreservesOrderAndRejectsStaleOrStoppedSession() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app")
        val id = requireNotNull(session.state.value.recordingId)
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 100, text = "Before"))
        val assertion = com.alipay.pi.data.model.TestStep(toolName = ReplayControlFlow.ASSERT_NODE,
            arguments = mapOf("locator" to mapOf("text" to "Title"), "expected" to "Title"))
        assertFalse(session.appendManual(assertion, "stale"))
        assertTrue(session.appendManual(assertion, id))
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 1000, text = "After"))
        assertEquals(listOf("phone_open_app", "phone_click_element", ReplayControlFlow.ASSERT_NODE, "phone_click_element"),
            session.state.value.steps.map { it.toolName })
        session.stop()
        assertFalse(session.appendManual(assertion, id))
    }
    @Test fun eitherTextSourceCanDetectOversizedInput() {
        val allowed = "a".repeat(4000)
        val oversized = "b".repeat(4001)
        assertFalse(recordedInputTooLong(allowed, allowed))
        assertTrue(recordedInputTooLong(allowed, oversized))
        assertTrue(recordedInputTooLong(oversized, allowed))
        assertFalse(recordedInputTooLong(null, null))
    }
    @Test fun oversizedInputStopsAndRemovesLastKnownPartialValue() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app")
        val input = DirectInteraction(DirectInteractionType.INPUT_TEXT, "demo.app", 100,
            resourceId = "demo:id/input", centerX = 10, centerY = 20, text = "x".repeat(4000))
        session.accept(input)
        assertEquals(4000, (session.state.value.steps.last().arguments["text"] as String).length)
        session.accept(input.copy(timestampMs = 10_000, text = null, inputTooLong = true))
        assertFalse(session.state.value.isRecording)
        assertTrue(session.state.value.inputTooLong)
        assertTrue(session.state.value.hasDraft)
        assertTrue(session.state.value.steps.none { it.toolName == "phone_input_text" })
    }

    @Test fun unknownInputIdentityPreservesDraftAndSensitiveInputIsIgnored() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app")
        val input = DirectInteraction(DirectInteractionType.INPUT_TEXT, "demo.app", 100, text = "prior")
        session.accept(input)
        session.accept(input.copy(timestampMs = 200, text = null, sensitive = true, inputTooLong = true))
        assertTrue(session.state.value.isRecording)
        session.accept(input.copy(timestampMs = 300, text = null, inputTooLong = true))
        assertFalse(session.state.value.isRecording)
        assertTrue(session.state.value.inputTooLong)
        assertEquals("prior", session.state.value.steps.last().arguments["text"])
    }

    @Test
    fun savedSnapshotCannotDiscardChangedOrReplacementDraft() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "selected.app")
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 100, packageName = "selected.app"))
        session.accept(interaction(DirectInteractionType.CLICK, 200, packageName = "selected.app", text = "First"))
        session.stop()
        val saved = session.state.value
        session.addDraftScroll("down")
        assertFalse(session.discardIfUnchanged(saved))
        assertTrue(session.state.value.steps.size > saved.steps.size)
        val changed = session.state.value
        assertTrue(session.discardIfUnchanged(changed))
        session.start(targetPackage = "other.app")
        assertFalse(session.discardIfUnchanged(saved))
        assertTrue(session.state.value.isRecording)
    }

    @Test
    fun clickLabelDoesNotConcatenateSeparateEventTextEntries() {
        assertEquals("Network & internet", recordedInteractionLabel(null,
            listOf("Network & internet", "Wi-Fi, mobile, data usage, and hotspot")))
        assertEquals("Submit", recordedInteractionLabel(" Submit ", listOf("Other", "Details")))
        assertEquals("Fallback", recordedInteractionLabel(" ", listOf(" ", " Fallback ")))
        assertEquals(null, recordedInteractionLabel(null, emptyList()))
    }

    @Test
    fun selectedTargetSurvivesCrossApplicationInteractions() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "selected.app", suggestedName = "Example")
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 100, packageName = "selected.app"))
        session.accept(interaction(DirectInteractionType.CLICK, 200, packageName = "other.app", text = "Continue"))
        session.stop()

        assertEquals("selected.app", session.state.value.targetPackage)
        assertEquals("Example", session.state.value.suggestedName)
        assertTrue(session.state.value.targetWindowObserved)
        assertTrue(session.state.value.steps.any { it.arguments["package_name"] == "other.app" })
        assertEquals(true, session.state.value.steps.single { it.arguments["package_name"] == "other.app" }.arguments["recorded_foreground_transition"])
    }

    @Test
    fun targetLaunchRequiresTargetWindowEvent() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "selected.app")
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 100, packageName = "other.app"))
        session.accept(interaction(DirectInteractionType.CLICK, 200, packageName = "selected.app", text = "A"))
        assertFalse(session.state.value.targetWindowObserved)

        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 300, packageName = "selected.app"))
        assertTrue(session.state.value.targetWindowObserved)
    }

    @Test
    fun capturesTargetLaunchAndStableLocatorClick() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()

        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 100, packageName = "demo.app"))
        session.accept(
            interaction(
                DirectInteractionType.CLICK,
                200,
                packageName = "demo.app",
                resourceId = "demo.app:id/submit",
                text = "Submit",
                centerX = 320,
                centerY = 640
            )
        )
        session.stop()

        val state = session.state.value
        assertEquals("demo.app", state.targetPackage)
        assertEquals(listOf("phone_open_app", "phone_click_element"), state.steps.map { it.toolName })
        assertEquals("demo.app:id/submit", state.steps[1].arguments["resource_id"])
        assertFalse(state.isRecording)
    }

    @Test
    fun preservesConsecutiveClicksAndCoalescesTyping() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.CLICK, 1_000, text = "Name", centerX = 10, centerY = 20))
        session.accept(interaction(DirectInteractionType.CLICK, 1_000, text = "Name", centerX = 10, centerY = 20))
        session.accept(interaction(DirectInteractionType.CLICK, 1_200, text = "Name", centerX = 10, centerY = 20))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 2_000, resourceId = "name", centerX = 10, centerY = 20, text = "a"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 2_100, resourceId = "name", centerX = 10, centerY = 20, text = "ab"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 2_200, resourceId = "name", centerX = 10, centerY = 20, text = "abc"))

        val actions = session.state.value.steps.drop(1)
        assertEquals(3, actions.size)
        assertEquals("phone_click_element", actions[0].toolName)
        assertEquals("phone_click_element", actions[1].toolName)
        assertEquals("abc", actions[2].arguments["text"])
    }

    @Test
    fun distinctOrUnidentifiedFieldsAreNotCoalesced() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 100, resourceId = "field", centerX = 10, centerY = 20, text = "first"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 200, resourceId = "field", centerX = 10, centerY = 40, text = "second"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 300, resourceId = "other", centerX = 10, centerY = 40, text = "third"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 400, text = "same"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 500, text = "same"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 600, packageName = "other.app", resourceId = "field", centerX = 10, centerY = 20, text = "last"))
        assertEquals(listOf("first", "second", "third", "same", "same", "last"),
            session.state.value.steps.filter { it.toolName == "phone_input_text" }.map { it.arguments["text"] })
    }

    @Test
    fun interveningWindowsSensitiveEventsAndOutOfOrderEventsEndCoalescing() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        fun input(time: Long, value: String, sensitive: Boolean = false) =
            interaction(DirectInteractionType.INPUT_TEXT, time, resourceId = "field", centerX = 10, centerY = 20, text = value, sensitive = sensitive)
        session.accept(input(100, "one"))
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 150))
        session.accept(input(200, "two"))
        session.accept(input(250, "secret", sensitive = true))
        session.accept(input(300, "three"))
        session.accept(input(290, "four"))
        assertEquals(listOf("one", "two", "three", "four"),
            session.state.value.steps.filter { it.toolName == "phone_input_text" }.map { it.arguments["text"] })
    }

    @Test
    fun dropsControllerAndSensitiveTextEvents() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.CLICK, 100, packageName = "com.alipay.pi", text = "Record"))
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 150))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 200, text = "secret", sensitive = true))

        assertEquals(1, session.state.value.steps.size)
        assertEquals("phone_open_app", session.state.value.steps.single().toolName)
    }

    @Test
    fun recordingPreservesWhitespaceAndEmptyTextAsReplacement() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 100, resourceId = "field", centerX = 10, centerY = 20, text = "  value  "))
        val first = session.state.value.steps.last()
        assertEquals("  value  ", first.arguments["text"])
        assertEquals(true, first.arguments["clearFirst"])
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 200, resourceId = "field", centerX = 10, centerY = 20, text = ""))
        val cleared = session.state.value.steps.last()
        assertEquals("", cleared.arguments["text"])
        assertEquals(true, cleared.arguments["clearFirst"])
        assertEquals(2, session.state.value.steps.size)
    }

    @Test
    fun editableFocusCreatesReplayableClickBeforeText() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.FOCUS, 100, centerX = 25, centerY = 50))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 200, text = "hello"))
        val steps = session.state.value.steps
        assertEquals(listOf("phone_open_app", "phone_click", "phone_input_text"), steps.map { it.toolName })
        assertEquals(mapOf("x" to 25, "y" to 50), steps[1].arguments)
        assertEquals(true, steps[2].arguments["clearFirst"])
    }

    @Test fun coordinateActionsCarryTheirRecordingGeometry() {
        val geometry = com.alipay.pi.data.model.RecordedDisplay(1080, 1920, 0)
        for (type in listOf(DirectInteractionType.CLICK, DirectInteractionType.LONG_CLICK, DirectInteractionType.FOCUS)) {
            val session = DirectRecordingSession("com.alipay.pi")
            session.start()
            session.accept(DirectInteraction(type, "demo.app", 100, centerX = 540, centerY = 960, recordedDisplay = geometry))
            val step = session.state.value.steps.last()
            assertEquals(geometry, step.recordedDisplay)
            val mapped = RecordedDisplayMapper.map(step, com.alipay.pi.data.model.RecordedDisplay(720, 1280, 0)).getOrThrow()
            assertEquals(360, mapped.arguments["x"])
            assertEquals(640, mapped.arguments["y"])
            assertTrue(RecordedDisplayMapper.map(step, geometry.copy(rotation = 1)).isFailure)
        }
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 100,
            text = "label", centerX = 540, centerY = 960, recordedDisplay = geometry))
        assertEquals(null, session.state.value.steps.last().recordedDisplay)
    }

    @Test
    fun rawModeDoesNotDuplicateAccessibilityActionsAndStopsSafely() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app", rawTouchMode = true)
        val startedAt = session.state.value.recordingId
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 100))
        session.accept(interaction(DirectInteractionType.WINDOW_CHANGE, 150, packageName = "other.app"))
        session.accept(interaction(DirectInteractionType.CLICK, 200, text = "button"))
        session.accept(interaction(DirectInteractionType.INPUT_TEXT, 300, text = "secret"))
        assertEquals(listOf("phone_open_app"), session.state.value.steps.map { it.toolName })
        val step = com.alipay.pi.data.model.TestStep(toolName = "phone_click", arguments = mapOf("x" to 1, "y" to 2))
        session.appendRaw(step, startedAt)
        session.skipRaw(startedAt)
        session.stopWithError()
        session.appendRaw(step, startedAt)
        assertEquals(2, session.state.value.steps.size)
        assertFalse(session.state.value.isRecording)
        assertTrue(session.state.value.recordingError)
        assertEquals(1, session.state.value.rawSkippedCount)
    }

    @Test fun lateRawCallbacksCannotModifyNewRecording() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start(targetPackage = "demo.app", rawTouchMode = true)
        val oldId = session.state.value.recordingId
        session.discard()
        session.start(targetPackage = "demo.app", rawTouchMode = true)
        val newId = session.state.value.recordingId
        assertTrue(oldId != newId)
        val step = com.alipay.pi.data.model.TestStep(toolName = "phone_click", arguments = mapOf("x" to 1, "y" to 2))
        session.appendRaw(step, oldId)
        session.skipRaw(oldId)
        assertTrue(session.state.value.steps.isEmpty())
        assertEquals(0, session.state.value.rawSkippedCount)
        session.appendRaw(step, newId)
        assertEquals(1, session.state.value.steps.size)
    }

    @Test
    fun sensitiveClickDoesNotPersistNodeText() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.CLICK, 100, resourceId = "demo:id/password", text = "secret", sensitive = true))
        val click = session.state.value.steps.last()
        assertEquals(mapOf("resource_id" to "demo:id/password"), click.arguments)
        assertFalse(click.expected.orEmpty().contains("secret"))
    }

    @Test fun completeRecordedNodeTextRequestsExactMatching() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 100, text = "b", exactText = true))
        assertEquals(true, session.state.value.steps.last().arguments["exact_text"])
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 200, text = "secret", sensitive = true, exactText = true, centerX = 1, centerY = 1))
        assertFalse(session.state.value.steps.last().arguments.containsKey("exact_text"))
    }

    @Test fun recordedTextFallbackRequiresAnotherLocatorAndNeverUsesSensitiveText() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 100, text = "Changed", contentDescription = "stable", exactText = true))
        val click = session.state.value.steps.last()
        assertEquals(true, click.arguments["recorded_stable_fallback"])
        assertEquals("Changed", click.arguments["text"])
        assertEquals("stable", click.arguments["desc"])
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 200, text = "Only text"))
        assertFalse(session.state.value.steps.last().arguments.containsKey("recorded_stable_fallback"))
        session.accept(DirectInteraction(DirectInteractionType.CLICK, "demo.app", 300, resourceId = "demo:id/secret", text = "secret", sensitive = true))
        assertFalse(session.state.value.steps.last().arguments.containsKey("recorded_stable_fallback"))
    }

    @Test fun unknownOnlyDraftCanBeRepairedWithScrollSteps() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.addDraftScroll("up")
        assertTrue(session.state.value.steps.isEmpty())
        session.accept(interaction(DirectInteractionType.SCROLL, 100, scrollDirection = null))
        session.stop()
        assertTrue(session.state.value.hasDraft)
        session.addDraftScroll("invalid")
        assertTrue(session.state.value.steps.isEmpty())
        for (direction in listOf("up", "down", "left", "right")) session.addDraftScroll(direction)
        assertEquals(listOf("up", "down", "left", "right"), session.state.value.steps.map { it.arguments["direction"] })
        val lastId = session.state.value.steps.last().id
        session.moveStep(lastId, -1)
        assertEquals(lastId, session.state.value.steps[2].id)
        assertEquals(1, session.state.value.unknownScrollCount)
    }

    @Test fun recordedScrollRetainsContainerLocatorWhenAvailable() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(DirectInteraction(DirectInteractionType.SCROLL, "demo.app", 100,
            resourceId = "demo.app:id/list", contentDescription = "results", scrollDirection = "up"))
        val scoped = session.state.value.steps.last()
        assertEquals(mapOf("direction" to "up", "node_scope" to true,
            "recorded_node_scroll" to true, "resource_id" to "demo.app:id/list", "desc" to "results"), scoped.arguments)
        session.accept(DirectInteraction(DirectInteractionType.SCROLL, "demo.app", 2000, scrollDirection = "down"))
        assertEquals(mapOf("direction" to "down"), session.state.value.steps.last().arguments)
    }

    @Test
    fun unknownScrollDirectionIsReportedInsteadOfRecordedAsUp() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.SCROLL, 100, scrollDirection = null))
        assertEquals(1, session.state.value.unknownScrollCount)
        assertTrue(session.state.value.steps.none { it.toolName == "phone_scroll" })
        session.accept(interaction(DirectInteractionType.SCROLL, 200, scrollDirection = "down"))
        assertEquals("down", session.state.value.steps.last().arguments["direction"])
        session.stop()
        assertEquals(1, session.state.value.unknownScrollCount)
        session.start()
        assertEquals(0, session.state.value.unknownScrollCount)
        assertEquals(null, scrollDirectionFromDeltas(0, 0))
        assertEquals("up", scrollDirectionFromDeltas(0, 5))
        assertEquals("down", scrollDirectionFromDeltas(0, -5))
        assertEquals("right", scrollDirectionFromDeltas(Int.MIN_VALUE, 0))
    }

    @Test
    fun fallsBackToCoordinatesAndSupportsDraftEditing() {
        val session = DirectRecordingSession("com.alipay.pi")
        session.start()
        session.accept(interaction(DirectInteractionType.CLICK, 100, centerX = 12, centerY = 34))
        session.accept(interaction(DirectInteractionType.SCROLL, 1_000, scrollDirection = "up"))
        session.stop()

        val click = session.state.value.steps[1]
        val scroll = session.state.value.steps[2]
        assertEquals("phone_click", click.toolName)
        assertEquals(12, click.arguments["x"])

        session.moveStep(scroll.id, -1)
        assertEquals(scroll.id, session.state.value.steps[1].id)
        session.removeStep(click.id)
        assertTrue(session.state.value.steps.none { it.id == click.id })
    }

    private fun interaction(
        type: DirectInteractionType,
        timestampMs: Long,
        packageName: String = "demo.app",
        resourceId: String? = null,
        text: String? = null,
        centerX: Int? = null,
        centerY: Int? = null,
        scrollDirection: String? = null,
        sensitive: Boolean = false
    ) = DirectInteraction(
        type = type,
        packageName = packageName,
        timestampMs = timestampMs,
        resourceId = resourceId,
        text = text,
        centerX = centerX,
        centerY = centerY,
        scrollDirection = scrollDirection,
        sensitive = sensitive
    )
}
