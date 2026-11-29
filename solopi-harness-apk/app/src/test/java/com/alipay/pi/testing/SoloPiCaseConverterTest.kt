package com.alipay.pi.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

class SoloPiCaseConverterTest {
    @Test fun legacyScreenshotPreservesNameAndRequiresIt() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("SCREENSHOT", encrypted = false,
            params = mapOf("text" to "${'$'}{name}"))))
        assertTrue(result.error, result.isSuccess)
        assertEquals("${'$'}{name}", result.cases.single().steps.single().arguments["legacy_screenshot_name"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("SCREENSHOT", encrypted = false))).isSuccess)
    }
    @Test fun legacyAssignmentRejectsUnknownFixedType() {
        val invalid = SoloPiCaseConverter.convert(legacyCase(step("LET", encrypted = false,
            params = mapOf("allocKey" to "value", "allocValue" to "2+3", "allocType" to "2"))))
        assertFalse(invalid.isSuccess)
    }

    @Test fun legacyGesturePathVariablesPreserveScopeAndDeferDurationCalculation() {
        val params = mapOf("gesturePath" to "${'$'}{path}", "gestureFilter" to "100")
        val global = SoloPiCaseConverter.convert(legacyCase(step("GLOBAL_GESTURE", params = params, encrypted = false)))
        assertTrue(global.error, global.isSuccess)
        val args = global.cases.single().steps.single().arguments
        assertEquals("${'$'}{path}", args["legacy_screen_points"])
        assertEquals("100", args["legacy_segment_duration_ms"])
        assertEquals(true, args["legacy_dynamic_points"])
        assertFalse(args.containsKey("duration_ms"))
        val node = """{"className":"android.widget.TextView","text":"target"}"""
        val scoped = SoloPiCaseConverter.convert(legacyCase(step("GESTURE", params = params, node = node, encrypted = false)))
        assertTrue(scoped.error, scoped.isSuccess)
        assertEquals("${'$'}{path}", scoped.cases.single().steps.single().arguments["legacy_node_points"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("GESTURE", params = params, encrypted = false))).isSuccess)
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("GLOBAL_GESTURE", params = params + ("gestureFilter" to "0"), encrypted = false))).isSuccess)
    }

    @Test fun legacyBarcodeFormatCanBeResolvedAtReplayAndEmptyDefaultsToEan13() {
        fun convert(format: String?) = SoloPiCaseConverter.convert(legacyCase(step("GENERATE_BAR_CODE", encrypted = false,
            params = mapOf("scheme" to "1234567890128") + (format?.let { mapOf("codeType" to it) } ?: emptyMap()))))
        assertEquals("EAN_13", convert("").cases.single().steps.single().arguments["format"])
        assertEquals("EAN_13", convert(null).cases.single().steps.single().arguments["format"])
        val dynamic = convert("${'$'}{format}")
        assertTrue(dynamic.error, dynamic.isSuccess)
        assertEquals("${'$'}{format}", dynamic.cases.single().steps.single().arguments["format"])
        assertEquals(true, dynamic.cases.single().steps.single().arguments["legacy_barcode_format"])
        assertFalse(convert("unknown").isSuccess)
    }

    @Test fun legacyCoordinateFallbackRejectsMalformedPointsWithoutChangingValidPoints() {
        fun convert(action: String, node: String? = null, position: String? = null): SoloPiCaseConverter.ConversionResult {
            val params = mutableMapOf("text" to if (action == "MULTI_CLICK") "2" else "hello")
            if (position != null) params["localClickPos"] = position
            return SoloPiCaseConverter.convert(legacyCase(step(action, node = node, params = params, encrypted = false)))
        }
        val actions = listOf("CLICK", "LONG_CLICK", "MULTI_CLICK", "CLICK_AND_INPUT")
        for (action in actions) {
            for (position in listOf("100,garbage,200", "NaN,200", "Infinity,200", "2147483648,200", "100,1")) {
                assertFalse("$action must reject $position", convert(action, position = position).isSuccess)
            }
            val valid = convert(action, position = "100,200")
            assertTrue(valid.error, valid.isSuccess)
            assertEquals(100, valid.cases.single().steps.first().arguments["x"])
            assertEquals(200, valid.cases.single().steps.first().arguments["y"])
            val bounds = """{"nodeBound":{"left":10,"top":20,"right":110,"bottom":220}}"""
            assertFalse(convert(action, bounds, "0.5,bad,0.5").isSuccess)
            assertFalse(convert(action, bounds, "1.1,0.5").isSuccess)
            val centered = convert(action, bounds)
            assertTrue(centered.error, centered.isSuccess)
            assertEquals(60, centered.cases.single().steps.first().arguments["x"])
            assertEquals(120, centered.cases.single().steps.first().arguments["y"])
            val relative = convert(action, bounds, "0.25,0.75")
            assertTrue(relative.error, relative.isSuccess)
            assertEquals(35, relative.cases.single().steps.first().arguments["x"])
            assertEquals(170, relative.cases.single().steps.first().arguments["y"])
            val badBounds = """{"nodeBound":{"left":10,"top":20,"right":2147483648,"bottom":220}}"""
            assertFalse(convert(action, badBounds, "100,200").isSuccess)
            assertFalse(convert(action, """{"nodeBound":"invalid"}""", "100,200").isSuccess)
        }
    }

    @Test fun legacyScreenRecordingRejectsInvalidParametersInsteadOfClamping() {
        val params = mapOf("targetAction" to "startRecordScreen", "resolution" to "720x480",
            "INTENT_FRAME_RATE" to "30", "INTENT_VIDEO_BITRATE" to "2500", "INTENT_EXCEPT_DIFF" to "0.2")
        fun convert(values: Map<String, String>) = SoloPiCaseConverter.convert(legacyCase(step("OTHER_GLOBAL", params = values, encrypted = false)))
        val valid = convert(params)
        assertTrue(valid.error, valid.isSuccess)
        val args = valid.cases.single().steps.single().arguments
        assertEquals(720, args["output_width"])
        assertEquals(480, args["output_height"])
        assertEquals(2500, args["bitrate_kbps"])
        assertEquals(0.2, args["difference_threshold_percent"])
        assertFalse(convert(params - "resolution").isSuccess)
        assertFalse(convert(params + ("resolution" to "721x480")).isSuccess)
        assertFalse(convert(params + ("resolution" to "720xinvalidx480")).isSuccess)
        assertFalse(convert(params + ("INTENT_FRAME_RATE" to "121")).isSuccess)
        assertFalse(convert(params + ("INTENT_VIDEO_BITRATE" to "0")).isSuccess)
        assertFalse(convert(params + ("INTENT_EXCEPT_DIFF" to "NaN")).isSuccess)
    }
    @Test fun legacyPerformanceRequiresSupportedSelectedItems() {
        fun convert(items: String?) = SoloPiCaseConverter.convert(legacyCase(step("OTHER_GLOBAL", encrypted = false,
            params = mapOf("targetAction" to "startRecord") + (items?.let { mapOf("checkList" to it) } ?: emptyMap()))))
        assertFalse(convert(null).isSuccess)
        assertFalse(convert("CPU,unknown").isSuccess)
        val valid = convert("CPU,Memory,CPU")
        assertTrue(valid.error, valid.isSuccess)
        assertEquals("CPU,Memory", valid.cases.single().steps.single().arguments["items"])
        val localized = convert("内存,Frame Rate,處理程序狀態,溫度 (BETA)")
        assertTrue(localized.error, localized.isSuccess)
        assertEquals("Memory,FPS,Status,Temperature", localized.cases.single().steps.single().arguments["items"])
        val variable = convert("${'$'}{metrics},Memory")
        assertTrue(variable.error, variable.isSuccess)
        assertEquals("${'$'}{metrics},Memory", variable.cases.single().steps.single().arguments["items"])
    }
    @Test fun importsLongerLegacyGestureWithoutDroppingPoints() {
        fun convert(count: Int): SoloPiCaseConverter.ConversionResult {
            val path = (0 until count).joinToString(prefix = "[", postfix = "]") { """{"x":0.5,"y":0.5}""" }.replace("\"", "\\\"")
            return SoloPiCaseConverter.convert(legacyCase(step("GLOBAL_GESTURE", encrypted = false,
                params = mapOf("gesturePath" to path, "gestureFilter" to "25"))))
        }
        val valid = convert(40)
        assertTrue(valid.error, valid.isSuccess)
        assertEquals(40, (valid.cases.single().steps.single().arguments["legacy_screen_points"] as List<*>).size)
        val long = convert(300)
        assertTrue(long.error, long.isSuccess)
        assertEquals(300, (long.cases.single().steps.single().arguments["legacy_screen_points"] as List<*>).size)
        val max = convert(1024)
        assertTrue(max.error, max.isSuccess)
        assertEquals(25_575L, max.cases.single().steps.single().arguments["duration_ms"])
        assertFalse(convert(1025).isSuccess)
    }
    @Test fun legacyPinchUsesCurrentDisplayInsteadOfRecordedDimensions() {
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("GLOBAL_PINCH_IN", encrypted = false), step("GLOBAL_PINCH_OUT", encrypted = false)
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("in", "out"), steps.map { it.arguments["legacy_pinch_direction"] })
        assertEquals(listOf(600, 600), steps.map { it.arguments["duration_ms"] })
        assertTrue(steps.all { !it.arguments.containsKey("center_x") && !it.arguments.containsKey("start_radius") })
    }
    @Test fun legacyGestureDurationCountsEachSegmentAndRejectsUnsupportedTiming() {
        val path = """[{"x":0.1,"y":0.1},{"x":0.2,"y":0.3},{"x":0.8,"y":0.9}]"""
        fun convert(filter: String?) = SoloPiCaseConverter.convert(legacyCase(step(
            "GLOBAL_GESTURE", encrypted = false,
            params = mapOf("gesturePath" to path.replace("\"", "\\\"")) +
                (filter?.let { mapOf("gestureFilter" to it) } ?: emptyMap())
        )))
        val valid = convert("200")
        assertTrue(valid.error, valid.isSuccess)
        assertEquals(400L, valid.cases.single().steps.single().arguments["duration_ms"])
        assertEquals(true, valid.cases.single().steps.single().arguments["legacy_equal_segment_time"])
        assertEquals(listOf(mapOf("x" to 0.1, "y" to 0.1), mapOf("x" to 0.2, "y" to 0.3), mapOf("x" to 0.8, "y" to 0.9)),
            valid.cases.single().steps.single().arguments["legacy_screen_points"])
        listOf(null, "0", "15001", "invalid").forEach { assertFalse(convert(it).isSuccess) }
        assertEquals(48L, convert("24").cases.single().steps.single().arguments["duration_ms"])
        assertEquals(30_000L, convert("15000").cases.single().steps.single().arguments["duration_ms"])
        val variable = convert("${'$'}{segment}")
        assertTrue(variable.error, variable.isSuccess)
        assertEquals("${'$'}{segment}", variable.cases.single().steps.single().arguments["legacy_segment_duration_ms"])
        assertFalse(variable.cases.single().steps.single().arguments.containsKey("duration_ms"))
    }
    @Test fun legacyNodeGesturePreservesRuntimeLocatorRatherThanRecordedCoordinates() {
        val path = """[{"x":0.2,"y":0.3},{"x":0.8,"y":0.7}]""".replace("\"", "\\\"")
        val params = mapOf("gesturePath" to path, "gestureFilter" to "200")
        val node = """{"nodeType":"AccessibilityNodeTree","text":"target","className":"android.widget.TextView","nodeBound":{"left":1,"top":2,"right":10,"bottom":20}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("GESTURE", node = node, params = params, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val args = result.cases.single().steps.single().arguments
        assertEquals("target", args["text"])
        assertEquals(listOf(mapOf("x" to 0.2, "y" to 0.3), mapOf("x" to 0.8, "y" to 0.7)), args["legacy_node_points"])
        assertFalse(args.containsKey("points"))
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("GESTURE", params = params, encrypted = false))).isSuccess)
        val capture = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val imageResult = SoloPiCaseConverter.convert(legacyCase(step("GESTURE", node = capture, params = params, encrypted = false)))
        assertTrue(imageResult.error, imageResult.isSuccess)
        assertEquals("dGVtcGxhdGU=", imageResult.cases.single().steps.single().arguments["template_base64"])
        val short = SoloPiCaseConverter.convert(legacyCase(step("GESTURE", node = node, params = params + ("gestureFilter" to "25"), encrypted = false)))
        assertTrue(short.error, short.isSuccess)
        assertEquals(25L, short.cases.single().steps.single().arguments["duration_ms"])
    }
    @Test fun legacySearchIsLimitedToActionsThatOriginallyScrollForMissingNodes() {
        val node = """{"text":"target","nodeType":"AccessibilityNodeTree"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK", node = node, encrypted = false),
            step("CLICK_QUICK", node = node, encrypted = false),
            step("CLICK_IF_EXISTS", node = node, encrypted = false),
            step("LONG_CLICK", node = node, encrypted = false),
            step("MULTI_CLICK", node = node, encrypted = false, params = mapOf("text" to "2")),
            step("SLEEP_UNTIL", node = node, encrypted = false, params = mapOf("text" to "1000"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf(true, null, null, true, true, null), steps.map { it.arguments["legacy_search"] })
    }

    @Test fun legacyInputAndFocusUseConfiguredSearch() {
        val node = """{"description":"input","nodeType":"AccessibilityNodeTree"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("INPUT", node = node, encrypted = false, params = mapOf("text" to "value")),
            step("FOCUS", node = node, encrypted = false)
        ))
        assertTrue(result.error, result.isSuccess)
        val focusSteps = result.cases.single().steps.filter { it.toolName in setOf("phone_focus_element", "phone_legacy_input_node") }
        assertEquals(2, focusSteps.size)
        focusSteps.forEach { assertEquals(true, it.arguments["legacy_search"]) }
    }
    @Test fun conditionalAndLoopGuardsPreserveXpathAndNodeType() {
        val node = """{"xpath":"//android.widget.TextView[2]","nodeType":"AccessibilityNodeTree"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("IF", node = node, encrypted = false, params = mapOf("check" to "\${node.text}=Save", "scope" to "0")),
            step("WHILE", node = node, encrypted = false, params = mapOf("check" to "\${node.text}=Save", "scope" to "0"))
        ))
        assertTrue(result.error, result.isSuccess)
        result.cases.single().steps.forEach { step ->
            val locator = step.arguments["locator"] as Map<*, *>
            assertEquals("//android.widget.TextView[2]", locator["legacy_xpath"])
            assertEquals(true, locator["legacy_accessibility_node"])
        }
    }
    @Test fun explicitLegacyNodeTypeControlsAccessibilityStrategies() {
        val node = """{"text":"Save","className":"android.widget.Button","nodeType":"OtherNode"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        assertEquals(false, result.cases.single().steps.single().arguments["legacy_accessibility_node"])
        val accessibility = node.replace("OtherNode", "AccessibilityNodeTree")
        val second = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = accessibility, encrypted = false)))
        assertTrue(second.error, second.isSuccess)
        assertEquals(true, second.cases.single().steps.single().arguments["legacy_accessibility_node"])
        val blank = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node.replace("OtherNode", ""), encrypted = false)))
        assertTrue(blank.error, blank.isSuccess)
        assertEquals(false, blank.cases.single().steps.single().arguments["legacy_accessibility_node"])
    }
    @Test fun initialLocatorModeComesFromAdvancedSettings() {
        val action = step("SLEEP", params = mapOf("text" to "10"), encrypted = false)
        val result = SoloPiCaseConverter.convert(legacyCaseWithSettings("""{"descriptorMode":" captureMode "}""", action))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(ReplayControlFlow.CHANGE_MODE, steps.first().toolName)
        assertEquals("captureMode", steps.first().arguments["mode"])
        assertEquals("phone_wait", steps.last().toolName)
        val blank = SoloPiCaseConverter.convert(legacyCaseWithSettings("""{"descriptorMode":" "}""", action))
        assertTrue(blank.error, blank.isSuccess)
        assertEquals(null, blank.cases.single().steps.single().arguments["legacy_initial_mode"])
        for (settings in listOf("""{"descriptorMode":"unknown"}""", """{"descriptorMode":true}""")) {
            assertFalse(SoloPiCaseConverter.convert(legacyCaseWithSettings(settings, action)).isSuccess)
        }
    }

    @Test fun modeAwareCasesKeepNodeTypeAndMissingNodeBehavior() {
        val node = """{"text":"Save","className":"android.widget.Button","nodeType":"AccessibilityNodeTree"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CHANGE_MODE", params = mapOf("descriptorMode" to "captureMode"), encrypted = false),
            step("CLICK_IF_EXISTS", node = node, encrypted = false),
            step("SLEEP_UNTIL", node = node, params = mapOf("text" to "10"), encrypted = false),
            step("CLICK", node = node, encrypted = false)
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("optional", "wait", "required"), steps.drop(1).map { it.arguments["legacy_node_missing"] })
        assertTrue(steps.drop(1).all { it.arguments["legacy_node_mode"] == "accessibilityMode" })
        val noChange = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node, encrypted = false)))
        assertTrue(noChange.error, noChange.isSuccess)
        assertEquals("accessibilityMode", noChange.cases.single().steps.single().arguments["legacy_node_mode"])
        val capture = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val noChangeCapture = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = capture, encrypted = false)))
        assertTrue(noChangeCapture.error, noChangeCapture.isSuccess)
        assertEquals("captureMode", noChangeCapture.cases.single().steps.single().arguments["legacy_node_mode"])
    }
    @Test fun pureFieldsUseLegacyMatchingForActionsAndConditions() {
        val node = """{"text":"Save"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK", node = node, encrypted = false),
            step("INPUT", node = node, encrypted = false, params = mapOf("text" to "value")),
            step("SLEEP_UNTIL", node = node, encrypted = false, params = mapOf("text" to "1000")),
            step("IF", node = node, encrypted = false, params = mapOf("check" to "\${node.text}=Save", "scope" to "0"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals("phone_click_element_at", steps[0].toolName)
        assertEquals(true, steps[0].arguments["legacy_node"])
        assertEquals(false, steps[0].arguments["legacy_accessibility_node"])
        assertEquals(true, steps[1].arguments["legacy_node"])
        assertEquals(false, steps[1].arguments["legacy_accessibility_node"])
        assertEquals(true, steps.first { it.toolName == "phone_reveal_and_wait_for_element" }.arguments["legacy_node"])
        assertEquals(true, (steps.last().arguments["locator"] as Map<*, *>)["legacy_node"])
        assertEquals(false, (steps.last().arguments["locator"] as Map<*, *>)["legacy_accessibility_node"])
    }

    @Test fun explicitEmptyResourceIdSurvivesLegacyNodeConversion() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = """{"nodeType":"AccessibilityNodeTree","className":"android.widget.TextView","text":"Save","resourceId":""}""", encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val args = result.cases.single().steps.single().arguments
        assertTrue(args.containsKey("resource_id"))
        assertEquals("", args["resource_id"])
    }
    @Test fun recordedBoundsAndScreenSizeArePreservedAsReference() {
        val node = """{"text":"same","nodeBound":{"left":10,"top":20,"right":30,"bottom":40},"extra":{"screenSize":"100,200"}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_click_element_at", converted.toolName)
        val ref = converted.arguments["legacy_reference"] as Map<*, *>
        assertEquals(100, ref["screenWidth"])
        assertEquals(20, ref["top"])
        val invalid = node.replace("100,200", "100,bad,200")
        val invalidResult = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = invalid, encrypted = false)))
        assertTrue(invalidResult.isSuccess)
        assertFalse(invalidResult.cases.single().steps.single().arguments.containsKey("legacy_reference"))
    }
    @Test fun assistantNodesAreRetainedAndMalformedHeightIsRejected() {
        val node = """{"className":"Row","assistantNodes":[{"className":"Label","text":"target","parentHeight":2}]}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_click_element_at", converted.toolName)
        val assistants = converted.arguments["legacy_assistant_nodes"] as List<*>
        assertEquals(2, (assistants.single() as Map<*, *>)["parentHeight"])
        for (field in listOf("\"parentHeight\":0", "\"parentHeight\":null", "")) {
            val updated = node.replace("\"parentHeight\":2", field).replace(",}", "}")
            val parsed = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = updated, encrypted = false)))
            assertTrue(parsed.error, parsed.isSuccess)
            val children = parsed.cases.single().steps.single().arguments["legacy_assistant_nodes"] as List<*>
            assertEquals(0, (children.single() as Map<*, *>)["parentHeight"])
        }
        val bad = node.replace("\"parentHeight\":2", "\"parentHeight\":-1")
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = bad, encrypted = false))).isSuccess)
    }
    @Test fun legacyNodeTextKeepsMeaningfulSpaces() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = """{"nodeType":"AccessibilityNodeTree","text":" Save ","className":"android.widget.TextView"}""", encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        assertEquals(" Save ", result.cases.single().steps.single().arguments["text"])
        val blank = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = """{"nodeType":"AccessibilityNodeTree","text":" "}""", encrypted = false)))
        assertTrue(blank.error, blank.isSuccess)
        assertEquals(" ", blank.cases.single().steps.single().arguments["text"])
    }
    @Test fun legacyNodeRetainsEmptyDescriptionWithoutAcceptingEmptyOnlyLocator() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = """{"nodeType":"AccessibilityNodeTree","text":"same","description":"","className":"android.widget.TextView"}""", encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        assertEquals("", result.cases.single().steps.single().arguments["desc"])
        val empty = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = """{"nodeType":"AccessibilityNodeTree","text":"","description":""}""", encrypted = false)))
        assertFalse(empty.isSuccess)
    }
    @Test fun classWithoutXPathUsesLegacyNodeActions() {
        val node = """{"text":"same","className":"android.widget.EditText"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK", node = node, encrypted = false),
            step("INPUT", node = node, encrypted = false, params = mapOf("text" to "value")),
            step("SLEEP_UNTIL", node = node, encrypted = false, params = mapOf("text" to "1000")),
            step("ASSERT", node = node, encrypted = false, params = mapOf("assertInputContent" to "same"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals("phone_click_element_at", steps[0].toolName)
        val args = steps.filter { it.toolName in setOf("phone_click_element_at", "phone_legacy_input_node", "phone_reveal_and_wait_for_element") }
            .map { it.arguments } + steps.filter { it.toolName == ReplayControlFlow.ASSERT_NODE }.map { it.arguments["locator"] as Map<*, *> }
        assertEquals(4, args.size)
        args.forEach { assertEquals("android.widget.EditText", it["legacy_class_name"]) }
    }
    @Test fun mixedXPathAndFieldsAreKeptForClickVariants() {
        val node = """{"text":"duplicate target","xpath":"//android.widget.TextView[2]"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK_IF_EXISTS", node = node, encrypted = false),
            step("LONG_CLICK", node = node, encrypted = false, params = mapOf("text" to "700")),
            step("MULTI_CLICK", node = node, encrypted = false, params = mapOf("text" to "3"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_click_element_if_exists_at", "phone_long_click_element", "phone_multi_click_element"), steps.map { it.toolName })
        steps.forEach { assertEquals("duplicate target", it.arguments["text"]); assertEquals("//android.widget.TextView[2]", it.arguments["legacy_xpath"]) }
    }
    @Test fun mixedXPathAndTextClickPreservesBoth() {
        val node = """{"text":"duplicate target","xpath":"//android.widget.TextView[2]"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_click_element_at", converted.toolName)
        assertEquals("duplicate target", converted.arguments["text"])
        assertEquals("//android.widget.TextView[2]", converted.arguments["legacy_xpath"])
    }
    @Test fun xpathOnlyNodeReadActionsPreserveLocator() {
        val node = """{"xpath":"//android.widget.TextView[2]"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("ASSERT", node = node, encrypted = false, params = mapOf("assertInputContent" to "target")),
            step("LET_NODE", node = node, encrypted = false, params = mapOf("allocKey" to "value", "allocValue" to "\${node.text}", "allocType" to "1")),
            step("CHECK_NODE", node = node, encrypted = false, params = mapOf("check" to "\${node.text}=target")),
            step("FOCUS", node = node, encrypted = false)
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        for (step in steps.take(3)) assertEquals("//android.widget.TextView[2]", (step.arguments["locator"] as Map<*, *>)["legacy_xpath"])
        assertEquals("//android.widget.TextView[2]", steps[3].arguments["legacy_xpath"])
    }

    @Test fun mixedNodeLocatorsSurviveConversionForInputWaitScrollAndRead() {
        val node = """{"text":"duplicate target","description":"duplicate","className":"android.widget.TextView","xpath":"//android.widget.TextView[2]"}"""
        val source = listOf(
            step("INPUT", node = node, encrypted = false, params = mapOf("text" to "value")),
            step("CLICK_AND_INPUT", node = node, encrypted = false, params = mapOf("text" to "value")),
            step("SLEEP_UNTIL", node = node, encrypted = false, params = mapOf("text" to "1000")),
            step("SCROLL_TO_BOTTOM", node = node, encrypted = false),
            step("ASSERT", node = node, encrypted = false, params = mapOf("assertInputContent" to "target"))
        )
        val result = SoloPiCaseConverter.convert(legacyCase(*source.toTypedArray()))
        assertTrue(result.isSuccess)
        val steps = result.cases.single().steps
        val locators = steps.filter { it.toolName in setOf("phone_legacy_input_node", "phone_click_element_at", "phone_reveal_and_wait_for_element", "phone_scroll") }
            .map { it.arguments } + steps.filter { it.toolName == ReplayControlFlow.ASSERT_NODE }.map { it.arguments["locator"] as Map<*, *> }
        assertEquals(5, locators.size)
        locators.forEach {
            assertEquals("duplicate target", it["text"])
            assertEquals("duplicate", it["desc"])
            assertEquals("//android.widget.TextView[2]", it["legacy_xpath"])
            assertEquals("android.widget.TextView", it["legacy_class_name"])
        }
    }
    @Test fun xpathOnlyNodeScrollUsesCurrentBounds() {
        val node = """{"xpath":"//android.widget.ScrollView","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("SCROLL_TO_TOP", node = node, encrypted = false, params = mapOf("text" to "50"))))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_scroll", converted.toolName)
        assertEquals("//android.widget.ScrollView", converted.arguments["legacy_xpath"])
        assertEquals(true, converted.arguments["node_scope"])
    }
    @Test fun xpathOnlyWaitPreservesPathAndDuration() {
        val node = """{"xpath":"//android.widget.TextView[2]"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("SLEEP_UNTIL", node = node, encrypted = false, params = mapOf("text" to "120001"))))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_reveal_and_wait_for_element", converted.toolName)
        assertEquals("//android.widget.TextView[2]", converted.arguments["legacy_xpath"])
        assertEquals(120001L, converted.arguments["legacy_timeout_ms"])
    }
    @Test fun xpathOnlyOptionalClickUsesNodeLookup() {
        val node = """{"xpath":"//android.widget.TextView[2]","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK_IF_EXISTS", node = node, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_click_element_if_exists_at", converted.toolName)
        assertEquals("//android.widget.TextView[2]", converted.arguments["legacy_xpath"])
    }
    @Test fun xpathOnlyInputTargetsCurrentNode() {
        val node = """{"xpath":"//android.widget.EditText[1]","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("INPUT", node = node, encrypted = false, params = mapOf("text" to "alpha")),
            step("CLICK_AND_INPUT", node = node, encrypted = false, params = mapOf("text" to "beta"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals("phone_legacy_input_node", steps[0].toolName)
        assertEquals("//android.widget.EditText[1]", steps[0].arguments["legacy_xpath"])
        assertEquals("phone_click_element_at", steps[1].toolName)
        assertEquals("//android.widget.EditText[1]", steps[1].arguments["legacy_xpath"])
        assertFalse(steps[1].arguments.containsKey("x"))
    }
    @Test fun xpathOnlyLongAndMultiClickUseCurrentNode() {
        val node = """{"xpath":"//android.widget.TextView[2]","nodeBound":{"left":10,"top":20,"right":50,"bottom":60}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("LONG_CLICK", node = node, encrypted = false, params = mapOf("text" to "700")),
            step("MULTI_CLICK", node = node, encrypted = false, params = mapOf("text" to "3"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_long_click_element", "phone_multi_click_element"), steps.map { it.toolName })
        steps.forEach { assertEquals("//android.widget.TextView[2]", it.arguments["legacy_xpath"]) }
        steps.forEach { assertFalse(it.arguments.containsKey("x")) }
    }
    @Test fun xpathOnlyClickResolvesCurrentNodeRatherThanRecordedCoordinates() {
        val node = """{"xpath":"//android.widget.TextView[2]","nodeBound":{"left":10,"top":20,"right":50,"bottom":60}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = node, encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_click_element_at", converted.toolName)
        assertEquals("//android.widget.TextView[2]", converted.arguments["legacy_xpath"])
        assertFalse(converted.arguments.containsKey("x"))
        assertFalse(converted.arguments.containsKey("y"))
    }
    @Test fun legacyInputTargetsCurrentNodeOrScreenshotBeforeTyping() {
        val node = """{"resourceId":"entry","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""
        val image = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK_AND_INPUT", encrypted = false, node = node, params = mapOf("text" to "hello", "localClickPos" to "0.25,0.75")),
            step("INPUT", encrypted = false, node = image, params = mapOf("text" to "world")),
            step("INPUT_SEARCH", encrypted = false, node = image, params = mapOf("text" to "query", "localClickPos" to "0.8,0.5"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_click_element_at", "phone_legacy_replace_text", "phone_hide_keyboard_if_visible", "phone_click_image", "phone_legacy_replace_text",
            "phone_hide_keyboard_if_visible", "phone_click_image_at", "phone_legacy_replace_text", "phone_press_enter", "phone_hide_keyboard_if_visible"), steps.map { it.toolName })
        assertEquals(0.25, steps[0].arguments["fraction_x"])
        assertEquals(0.8, steps[6].arguments["fraction_x"])
        assertEquals("query", steps[8].arguments["legacy_editor_text"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("CLICK_AND_INPUT", encrypted = false,
            params = mapOf("text" to "hello")))).isSuccess)
    }
    @Test fun optionalRelativeClickSupportsNodeAndCapture() {
        val node = """{"text":"Target"}"""
        val image = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK_IF_EXISTS", encrypted = false, node = node, params = mapOf("localClickPos" to "0.25,0.75")),
            step("CLICK_IF_EXISTS", encrypted = false, node = image)
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_click_element_if_exists_at", "phone_click_image_if_exists"), steps.map { it.toolName })
        assertEquals(0.25, steps[0].arguments["fraction_x"])
        assertEquals(0.5, steps[1].arguments["fraction_x"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("CLICK_IF_EXISTS", encrypted = false,
            node = """{"nodeType":"CaptureTree"}"""))).isSuccess)
    }
    @Test fun relativeClickUsesCurrentNodeOrImageBounds() {
        val node = """{"text":"Target","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""
        val image = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("CLICK", encrypted = false, node = node, params = mapOf("localClickPos" to "0.25,0.75")),
            step("CLICK", encrypted = false, node = image, params = mapOf("localClickPos" to "0.2,0.8"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_click_element_at", "phone_click_image_at"), steps.map { it.toolName })
        assertEquals(0.25, steps[0].arguments["fraction_x"])
        assertEquals(0.8, steps[1].arguments["fraction_y"])
        assertFalse(steps[0].arguments.containsKey("x"))
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("CLICK", encrypted = false, node = node,
            params = mapOf("localClickPos" to "1.1,0.5")))).isSuccess)
    }
    @Test fun dynamicImagePositionsAreResolvedBeforeDispatch() {
        val image = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        for (action in listOf("CLICK", "CLICK_IF_EXISTS", "LONG_CLICK", "MULTI_CLICK", "CLICK_AND_INPUT", "INPUT_SEARCH")) {
            val result = SoloPiCaseConverter.convert(legacyCase(step(action, encrypted = false, node = image,
                params = mapOf("localClickPos" to "${'$'}{position}", "text" to if (action == "MULTI_CLICK") "2" else "hello"))))
            assertTrue(result.error, result.isSuccess)
            val resolved = ReplayControlFlow.resolveStep(result.cases.single().steps.first(), mapOf("position" to "0.2,0.8"))
            assertEquals(0.2, resolved.arguments["fraction_x"])
            assertEquals(0.8, resolved.arguments["fraction_y"])
            assertFalse(resolved.arguments.containsKey("legacy_local_position"))
        }
    }
    @Test fun captureNodePressAndMultiClickUseImageInsteadOfOldBounds() {
        val node = """{"nodeType":"CaptureTree","nodeBound":{"left":1,"top":1,"right":10,"bottom":10},"extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("LONG_CLICK", encrypted = false, node = node, params = mapOf("text" to "700", "localClickPos" to "0.2,0.8")),
            step("MULTI_CLICK", encrypted = false, node = node, params = mapOf("text" to "3"))
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_long_click_image", "phone_multi_click_image"), steps.map { it.toolName })
        assertEquals(0.2, steps[0].arguments["fraction_x"])
        assertEquals(0.8, steps[0].arguments["fraction_y"])
        assertEquals(3, steps[1].arguments["count"])
        assertFalse(steps[0].arguments.containsKey("x"))
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("LONG_CLICK", encrypted = false,
            node = """{"nodeType":"CaptureTree","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""))).isSuccess)
    }
    @Test fun legacyMultiClickUsesCurrentNodeAndRuntimeCount() {
        val node = """{"text":"Target","nodeBound":{"left":1,"top":1,"right":10,"bottom":10}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("MULTI_CLICK", encrypted = false, node = node,
            params = mapOf("text" to "\${count}", "localClickPos" to "0.25,0.75"))))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_multi_click_element", converted.toolName)
        assertEquals("\${count}", converted.arguments["count"])
        assertEquals(0.25, converted.arguments["fraction_x"])
        assertEquals(0.75, converted.arguments["fraction_y"])
        assertFalse(converted.arguments.containsKey("x"))
    }
    @Test fun legacyLongClickUsesCurrentNodeAndRelativePosition() {
        val node = """{"text":"Target","nodeBound":{"left":10,"top":20,"right":110,"bottom":80}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("LONG_CLICK", encrypted = false, node = node,
            params = mapOf("text" to "1500", "localClickPos" to "0.25,0.75"))))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_long_click_element", converted.toolName)
        assertEquals("Target", converted.arguments["text"])
        assertEquals(0.25, converted.arguments["fraction_x"])
        assertEquals(0.75, converted.arguments["fraction_y"])
        assertEquals(1500L, converted.arguments["duration_ms"])
        assertFalse(converted.arguments.containsKey("x"))
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("LONG_CLICK", encrypted = false, node = node,
            params = mapOf("localClickPos" to "1.1,0.5")))).isSuccess)
    }
    @Test fun legacyGlobalScrollDoesNotSilentlyClampFixedDuration() {
        fun duration(value: String): Any? = SoloPiCaseConverter.convert(legacyCase(
            step("GLOBAL_SCROLL_TO_TOP", params = mapOf("ScrollTime" to value), encrypted = false)
        )).cases.single().steps.single().arguments["legacy_global_duration"]
        assertEquals(31_000L, duration("31000"))
        assertEquals(40L, duration("40"))
        assertEquals(300L, duration("0"))
    }
    @Test fun legacyCaptureWaitUsesImageTemplate() {
        val node = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(step("SLEEP_UNTIL", params = mapOf("text" to "\${timeout}"), encrypted = false, node = node)))
        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single().steps.single()
        assertEquals("phone_wait_for_image", converted.toolName)
        assertEquals("dGVtcGxhdGU=", converted.arguments["template_base64"])
        assertEquals("\${timeout}", converted.arguments["legacy_timeout_ms"])
    }

    @Test fun legacyElementWaitPreservesRuntimeTimeoutAndDoesNotTruncate() {
        val node = """{"text":"ready"}"""
        fun convert(value: String) = SoloPiCaseConverter.convert(legacyCase(
            step("SLEEP_UNTIL", params = mapOf("text" to value), encrypted = false, node = node)))
        assertEquals("phone_reveal_and_wait_for_element", convert("90000").cases.single().steps.single().toolName)
        assertEquals("\${timeout}", convert("\${timeout}").cases.single().steps.single().arguments["legacy_timeout_ms"])
        assertEquals(120_001L, convert("120001").cases.single().steps.single().arguments["legacy_timeout_ms"])
        assertFalse(convert("invalid").isSuccess)
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("SLEEP_UNTIL", node = node))).isSuccess)
    }

    @Test fun legacyScrollPreservesRuntimeVariables() {
        val node = """{"resourceId":"list"}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("GLOBAL_SCROLL_TO_TOP", params = mapOf("scrollDistance" to "\${distance}", "ScrollTime" to "\${duration}"), encrypted = false),
            step("SCROLL_TO_TOP", params = mapOf("text" to "\${nodeDistance}"), encrypted = false, node = node)
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals("\${distance}", steps[0].arguments["legacy_global_distance"])
        assertEquals("\${duration}", steps[0].arguments["legacy_global_duration"])
        assertEquals("\${nodeDistance}", steps[1].arguments["distance_percent"])
    }

    @Test fun legacyGestureArgumentsPreserveRuntimeVariables() {
        val node = """{"nodeBound":{"left":10,"top":20,"right":110,"bottom":80}}"""
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("LONG_CLICK", params = mapOf("text" to "\${duration}"), encrypted = false, node = node),
            step("MULTI_CLICK", params = mapOf("text" to "\${count}"), encrypted = false, node = node)
        ))
        assertTrue(result.error, result.isSuccess)
        assertEquals("\${duration}", result.cases.single().steps[0].arguments["duration_ms"])
        assertEquals("\${count}", result.cases.single().steps[1].arguments["count"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("MULTI_CLICK", node = node))).isSuccess)
    }

    @Test fun legacySleepPreservesDurationAndRejectsInvalidInput() {
        fun convert(value: String) = SoloPiCaseConverter.convert(
            legacyCase(step("SLEEP", params = mapOf("text" to value), encrypted = false))
        )
        assertEquals(0.5, convert("0").cases.single().steps.single().arguments["seconds"])
        assertEquals(0.5, convert("-1").cases.single().steps.single().arguments["seconds"])
        assertEquals(61.5, convert("61500").cases.single().steps.single().arguments["seconds"])
        assertEquals("\${delay}", convert("\${delay}").cases.single().steps.single().arguments["legacy_millis"])
        assertFalse(convert("invalid").isSuccess)
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("SLEEP"))).isSuccess)
    }

    @Test fun legacyReloadRefreshesTreeAndLongClickUsesSourceDefault() {
        val result = SoloPiCaseConverter.convert(legacyCase(
            step("RELOAD"), step("LONG_CLICK", node = """{"nodeBound":{"left":10,"top":20,"right":110,"bottom":80}}""")
        ))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_get_ui_tree", "phone_long_click"), steps.map { it.toolName })
        assertEquals(2_000L, steps[1].arguments["duration_ms"])
    }

    @Test fun legacyClearDataReopensOnlyTheSelectedTarget() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("CLEAR_DATA")))
        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_clear_app_data", "phone_open_app"), steps.map { it.toolName })
        assertEquals(listOf("com.example.target", "com.example.target"), steps.map { it.arguments["package_name"] })
        assertFalse(steps.first().continueOnFailure)
    }

    @Test
    fun convertsRecordCaseInfoAndStringOperationLog() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step("CLICK", node = """{"text":"登录","resourceId":"login","nodeBound":{"left":10,"top":20,"right":110,"bottom":80}}"""),
                step("INPUT", params = mapOf("text" to "hello"), encrypted = false, node = """{"resourceId":"account","nodeBound":{"left":0,"top":100,"right":300,"bottom":180}}"""),
                step("BACK")
            )
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals("旧登录用例", result.cases.single().name)
        assertEquals("com.example.target", result.cases.single().targetPackage)
        assertEquals(
            listOf("phone_click_element_at", "phone_legacy_input_node", "phone_press_back"),
            result.cases.single().steps.map { it.toolName }
        )
        assertEquals("hello", result.cases.single().steps[1].arguments["input_text"])
    }

    @Test
    fun requiresExplicitLegacyAesSeedForEncryptedParameters() {
        val seed = "legacy-test-fixture"
        val json = legacyCase(step("INPUT_GLOBAL", params = mapOf("text" to encrypt("hello", seed))))
        val withoutSeed = SoloPiCaseConverter.convert(json)
        assertFalse(withoutSeed.isSuccess)
        assertTrue(withoutSeed.error.orEmpty().contains("AES seed"))

        val step = SoloPiCaseConverter.convert(json, seed).cases.single().steps.single()
        assertEquals("hello", step.arguments["text"])
        assertEquals("phone_legacy_replace_text", step.toolName)
        assertEquals(true, step.arguments["legacy_global_input"])
    }

    @Test
    fun convertsLegacyToastAssertionModes() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step(
                    "ASSERT_TOAST",
                    params = mapOf("assertInputContent" to "保存成功", "assertMode" to "assert_accurate"),
                    encrypted = false
                ),
                step(
                    "ASSERT_TOAST",
                    params = mapOf("assertInputContent" to "10", "assertMode" to "assert_dayuAndEqual"),
                    encrypted = false
                )
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_assert_toast", "phone_assert_toast"), steps.map { it.toolName })
        assertEquals("exact", steps[0].arguments["mode"])
        assertEquals("greater_or_equal", steps[1].arguments["mode"])
        assertEquals("com.example.target", steps[0].arguments["package_name"])
        val dynamic = SoloPiCaseConverter.convert(legacyCase(step("ASSERT_TOAST", encrypted = false,
            params = mapOf("assertInputContent" to "SoloPi", "assertMode" to "${'$'}{mode}"))))
        assertTrue(dynamic.error, dynamic.isSuccess)
        assertEquals("${'$'}{mode}", dynamic.cases.single().steps.single().arguments["legacy_toast_mode"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("ASSERT_TOAST", encrypted = false,
            params = mapOf("assertInputContent" to "SoloPi", "assertMode" to "unknown")))).isSuccess)
    }

    @Test
    fun reportsWrongAesSeedInsteadOfImportingCiphertext() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(step("INPUT_GLOBAL", params = mapOf("text" to encrypt("hello", "legacy-test-fixture")))),
            "wrong-seed"
        )

        assertFalse(result.isSuccess)
        assertTrue(result.error.orEmpty().contains("AES seed"))
    }

    @Test
    fun convertsLegacyImageProviderActionsToLocalMatcherTools() {
        val image = "dGVtcGxhdGU="
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step(
                    "OTHER_NODE",
                    params = mapOf(
                        "targetAction" to "clickByScreenshot",
                        "targetImage" to image,
                        "originSize" to "720,1280",
                        "originPos" to "100,20,250,320"
                    ),
                    encrypted = false
                ),
                step(
                    "OTHER_GLOBAL",
                    params = mapOf(
                        "targetAction" to "assertScreenshot",
                        "targetImage" to image,
                        "originSize" to "720,1280"
                    ),
                    encrypted = false
                )
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(listOf("phone_click_image", "phone_assert_image"), steps.map { it.toolName })
        assertEquals(image, steps[0].arguments["template_base64"])
        assertFalse(steps[0].arguments.containsKey("legacy_capture_scale"))
        assertEquals(0.95, steps[0].arguments["threshold"])
        assertEquals(720, steps[0].arguments["source_screen_width"])
        assertEquals(1280, steps[0].arguments["source_screen_height"])
        assertEquals(
            mapOf("left" to 20, "top" to 100, "right" to 320, "bottom" to 250),
            steps[0].arguments["template_origin"]
        )
    }

    @Test
    fun convertsLegacyPerformanceAndScreenRecordingProviderActions() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step(
                    "OTHER_GLOBAL",
                    params = mapOf(
                        "targetAction" to "startRecord",
                        "checkList" to "cpu,memory,fps",
                        "url" to "https://example.test/performance"
                    ),
                    encrypted = false
                ),
                step("OTHER_GLOBAL", params = mapOf("targetAction" to "stopRecord"), encrypted = false),
                step(
                    "OTHER_GLOBAL",
                    params = mapOf(
                        "targetAction" to "startRecordScreen",
                        "resolution" to "1920x1080",
                        "INTENT_FRAME_RATE" to "60",
                        "INTENT_VIDEO_BITRATE" to "2500",
                        "INTENT_EXCEPT_DIFF" to "2",
                        "url" to "https://example.test/screen",
                        "title" to "legacy-response"
                    ),
                    encrypted = false
                ),
                step("OTHER_GLOBAL", params = mapOf("targetAction" to "stopRecordScreen"), encrypted = false)
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(
            listOf(
                "start_performance_session",
                "stop_performance_session",
                "start_screen_recording",
                "stop_screen_recording"
            ),
            steps.map { it.toolName }
        )
        assertEquals("com.example.target", steps[0].arguments["package"])
        assertEquals("CPU,Memory,FPS", steps[0].arguments["items"])
        assertEquals("legacy_per_metric", steps[0].arguments["sampling_policy"])
        assertEquals("https://example.test/performance", steps[0].arguments["legacy_provider_url"])
        assertEquals("performance", steps[1].arguments["legacy_provider_context"])
        assertEquals(1920, steps[2].arguments["output_width"])
        assertEquals(1080, steps[2].arguments["output_height"])
        assertEquals(60, steps[2].arguments["frame_rate"])
        assertEquals(2500, steps[2].arguments["bitrate_kbps"])
        assertEquals(60, steps[2].arguments["wait_for_permission_seconds"])
        assertEquals(true, steps[3].arguments["analyze_after_stop"])
        assertEquals(true, steps[3].arguments["legacy_require_analysis"])
        assertEquals("https://example.test/screen", steps[2].arguments["legacy_provider_url"])
        assertEquals("screen_recording", steps[3].arguments["legacy_provider_context"])
    }

    @Test
    fun convertsCaptureTreeClickUsingNodeImage() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step(
                    "CLICK",
                    node = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"},"nodeBound":{"left":0,"top":0,"right":720,"bottom":1280}}"""
                )
            )
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals("phone_click_image", result.cases.single().steps.single().toolName)
        assertEquals(true, result.cases.single().steps.single().arguments["legacy_capture_scale"])
    }

    @Test fun convertsExtraFieldsOnlyWhenEveryNonemptyFieldIsSupported() {
        fun arguments(extra: String) = SoloPiCaseConverter.convert(legacyCase(step(
            "CLICK", node = """{"nodeType":"AccessibilityNodeTree","text":"same","extra":$extra}"""
        ))).cases.single().steps.single().arguments
        assertEquals(mapOf("description" to "second", "packageName" to "sample.app"),
            arguments("""{"description":"second","packageName":"sample.app"}""")["legacy_extra_fields"])
        assertEquals(mapOf("xpath" to "/Root/TextView[2]"),
            arguments("""{"xpath":"/Root/TextView[2]"}""")["legacy_extra_fields"])
        assertFalse(arguments("""{"description":"second","screenSize":"1080,2400"}""").containsKey("legacy_extra_fields"))
        assertFalse(arguments("""{"description":"second","other":42}""").containsKey("legacy_extra_fields"))
    }

    @Test fun inaccessibleLegacyNodeNeverFallsBackToRecordedCoordinates() {
        val node = """{"nodeType":"AccessibilityNodeTree","nodeBound":{"left":10,"top":20,"right":110,"bottom":80},"extra":{"screenSize":"1080,2400","captureImage":"dGVtcGxhdGU="}}"""
        for (action in listOf("CLICK", "CLICK_QUICK", "LONG_CLICK", "MULTI_CLICK", "INPUT", "CLICK_AND_INPUT", "INPUT_SEARCH")) {
            val result = SoloPiCaseConverter.convert(legacyCase(step(action, params = mapOf("text" to "2"), encrypted = false, node = node)))
            assertFalse("$action must not use recorded coordinates", result.isSuccess)
        }
        val olderNode = """{"nodeBound":{"left":10,"top":20,"right":110,"bottom":80}}"""
        val coordinateCase = SoloPiCaseConverter.convert(legacyCase(step("CLICK", node = olderNode)))
        assertEquals("phone_click", coordinateCase.cases.single().steps.single().toolName)
    }

    @Test
    fun convertsLegacyDefinitionsSeparateValuesAndOverridePackage() {
        val settings = """
            {
              "overrideApp":"com.example.override",
              "params":[
                {"paramName":"account","paramDesc":"账号","paramDefaultValue":"guest"},
                {"paramName":"environment","paramDesc":"环境","paramDefaultValue":"prod"}
              ],
              "runningParam":{
                "mode":"SEPARATE",
                "paramList":[
                  {"account":"alice,bob"},
                  {"environment":"prod,staging"}
                ]
              }
            }
        """.trimIndent()
        val result = SoloPiCaseConverter.convert(
            legacyCaseWithSettings(settings, step("INPUT_GLOBAL", params = mapOf("text" to "${'$'}{account}"), encrypted = false))
        )

        assertTrue(result.error, result.isSuccess)
        val converted = result.cases.single()
        assertEquals("com.example.override", converted.targetPackage)
        assertEquals(listOf("account", "environment"), converted.parameterConfig.definitions.map { it.name })
        assertEquals(
            listOf(
                mapOf("account" to "alice", "environment" to "prod"),
                mapOf("account" to "alice", "environment" to "staging"),
                mapOf("account" to "bob", "environment" to "prod"),
                mapOf("account" to "bob", "environment" to "staging")
            ),
            TestCaseParameterConfigs.evaluate(converted.parameterConfig).variants
        )
    }

    @Test
    fun rejectsInvalidLegacyParameterConfiguration() {
        val settings = """
            {
              "params":[{"paramName":"known","paramDefaultValue":"x"}],
              "runningParam":{"mode":"UNION","paramList":[{"unknown":"value"}]}
            }
        """.trimIndent()

        val result = SoloPiCaseConverter.convert(
            legacyCaseWithSettings(settings, step("BACK"))
        )

        assertFalse(result.isSuccess)
        assertTrue(result.error.orEmpty().contains("参数配置无效"))
    }

    @Test
    fun convertsLegacySearchRestartModeAndCodeGenerationActions() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step("INPUT_SEARCH", params = mapOf("text" to "SoloPi"), encrypted = false, node = """{"resourceId":"search"}"""),
                step("GOTO_INDEX"),
                step("CHANGE_MODE", params = mapOf("descriptorMode" to "captureMode"), encrypted = false),
                step("GENERATE_QR_CODE", params = mapOf("scheme" to "https://example.test"), encrypted = false),
                step("GENERATE_BAR_CODE", params = mapOf("scheme" to "12345670", "codeType" to "EAN-8"), encrypted = false)
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(
            listOf(
                "phone_click_element_at", "phone_legacy_replace_text", "phone_press_enter", "phone_hide_keyboard_if_visible",
                "phone_reload_app", ReplayControlFlow.CHANGE_MODE,
                "phone_generate_barcode", "phone_generate_barcode"
            ),
            steps.map { it.toolName }
        )
        assertEquals("QR_CODE", steps[6].arguments["format"])
        assertEquals("EAN_8", steps[7].arguments["format"])
        assertEquals(true, steps[6].arguments["legacy_publish_gallery"])
        assertEquals(true, steps[7].arguments["legacy_publish_gallery"])
    }

    @Test
    fun convertsLegacyRuntimeNodeAndRemoteParameterActions() {
        val node = """{"text":"Total","resourceId":"total"}"""
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step(
                    "LET_NODE",
                    params = mapOf("allocKey" to "total", "allocValue" to "${'$'}{node.text}", "allocType" to "1"),
                    encrypted = false,
                    node = node
                ),
                step("LOAD_PARAM", params = mapOf("appUrl" to "https://example.test/params"), encrypted = false),
                step("CHECK", params = mapOf("check" to "${'$'}{environment}=prod"), encrypted = false),
                step("CHECK_NODE", params = mapOf("check" to "${'$'}{node.text}=Total"), encrypted = false, node = node)
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(
            listOf(
                ReplayControlFlow.SET_NODE_VARIABLE,
                ReplayControlFlow.LOAD_VARIABLES,
                ReplayControlFlow.CHECK,
                ReplayControlFlow.CHECK
            ),
            steps.map { it.toolName }
        )
        assertEquals(mapOf("text" to "Total", "resource_id" to "total", "legacy_node" to true,
            "legacy_accessibility_node" to false), steps[0].arguments["locator"])
        assertEquals("https://example.test/params", steps[1].arguments["url"])
    }

    @Test
    fun expandsLegacyControlScopeWhenOneOperationBecomesMultipleToolSteps() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step("IF", params = mapOf("check" to "1=1", "scope" to "1"), encrypted = false),
                step("INPUT_SEARCH", params = mapOf("text" to "query"), encrypted = false, node = """{"resourceId":"search"}"""),
                step("BACK")
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(4, steps.first().arguments["scope"])
        assertEquals("phone_press_back", steps.last().toolName)
    }

    @Test
    fun convertsNodeAssertionAndAssertGuardWithoutFlatteningToWholeScreenText() {
        val node = """{"resourceId":"total","text":"42"}"""
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step(
                    "ASSERT",
                    params = mapOf("assertInputContent" to "42", "assertMode" to "assert_accurate"),
                    encrypted = false,
                    node = node
                ),
                step(
                    "IF",
                    params = mapOf(
                        "check" to "assert::assert",
                        "scope" to "1",
                        "assertInputContent" to "40",
                        "assertMode" to "assert_dayu"
                    ),
                    encrypted = false,
                    node = node
                ),
                step("BACK")
            )
        )

        assertTrue(result.error, result.isSuccess)
        val steps = result.cases.single().steps
        assertEquals(ReplayControlFlow.ASSERT_NODE, steps[0].toolName)
        assertEquals("assert_accurate", steps[0].arguments["mode"])
        assertEquals("assert::assert", steps[1].arguments["expression"])
        assertEquals("40", steps[1].arguments["expected"])
    }

    @Test
    fun convertsLegacyInternalReplayActionsThatHaveDeterministicExecutors() {
        val result = SoloPiCaseConverter.convert(
            legacyCase(
                step("HANDLE_PERMISSION_ALERT"),
                step("HIDE_INPUT_METHOD")
            )
        )

        assertTrue(result.error, result.isSuccess)
        assertEquals(
            listOf("phone_handle_alert", "phone_hide_keyboard_if_visible"),
            result.cases.single().steps.map { it.toolName }
        )
        assertEquals(true, result.cases.single().steps.first().arguments["legacy_permission"])
        assertEquals(true, result.cases.single().steps.last().arguments["legacy_required"])
    }

    @Test fun legacyHandleAlertUsesExactDictionaryMode() {
        val converted = SoloPiCaseConverter.convert(legacyCase(step("HANDLE_ALERT", encrypted = false)))
        assertTrue(converted.error, converted.isSuccess)
        val action = converted.cases.single().steps.single()
        assertEquals("phone_handle_alert", action.toolName)
        assertEquals(true, action.arguments["legacy_alert"])
        assertTrue(LegacyAlertText.matches("下一步"))
        assertFalse(LegacyAlertText.matches("下一步说明"))
        assertFalse(LegacyAlertText.matches(null))
    }

    @Test fun legacyKeyboardInputUsesKeySequenceMode() {
        val converted = SoloPiCaseConverter.convert(legacyCase(step("KEYBOARD_INPUT", encrypted = false, params = mapOf("text" to "a1b"))))
        assertTrue(converted.error, converted.isSuccess)
        val action = converted.cases.single().steps.single()
        assertEquals("phone_input_text", action.toolName)
        assertEquals(true, action.arguments["legacy_keyboard"])
        assertEquals("a1b", action.arguments["text"])
    }

    @Test
    fun rejectsMenuCaseLifecycleAndRemoteControlActionsAsReplaySteps() {
        val actions = listOf(
            "CANCEL", "DELETE_CASE", "EXPORT_CASE", "PLAY_MULTI_TIMES", "GEN_MULTI_PARAM",
            "PAUSE", "RESUME", "NORMAL_EXIT"
        )

        actions.forEach { action ->
            val result = SoloPiCaseConverter.convert(legacyCase(step(action)))
            assertFalse("$action should not be imported as a replay step", result.isSuccess)
            assertTrue(result.error.orEmpty().contains("不是用例回放步骤"))
        }
    }

    @Test
    fun convertsLegacyDeviceInfoToAndroidTool() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("DEVICE_INFO")))
        assertTrue(result.error, result.isSuccess)
        assertEquals("get_device_info", result.cases.single().steps.single().toolName)
    }

    @Test
    fun legacyScrollDirectionsPreserveOriginalFingerMotion() {
        val source = listOf("SCROLL_TO_BOTTOM", "SCROLL_TO_TOP", "GLOBAL_SCROLL_TO_BOTTOM", "GLOBAL_SCROLL_TO_TOP", "GLOBAL_SCROLL_TO_LEFT", "GLOBAL_SCROLL_TO_RIGHT")
        val result = SoloPiCaseConverter.convert(legacyCase(*source.map { step(it, encrypted = false, node = """{"resourceId":"list"}""") }.toTypedArray()))
        assertTrue(result.error, result.isSuccess)
        assertEquals(listOf("down", "up", "down", "up", "left", "right"), result.cases.single().steps.map { it.arguments["direction"] })
    }

    @Test
    fun globalScrollPreservesLegacyDistanceAndDuration() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("GLOBAL_SCROLL_TO_RIGHT", params = mapOf("scrollDistance" to "65", "ScrollTime" to "900"), encrypted = false)))
        assertTrue(result.error, result.isSuccess)
        val args = result.cases.single().steps.single().arguments
        assertEquals("right", args["direction"])
        assertEquals(65, args["distance_percent"])
        assertEquals(900L, args["legacy_global_duration"])
    }

    @Test
    fun nodeScrollPreservesLocatorDistanceAndRelativeStart() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("SCROLL_TO_TOP",
            params = mapOf("text" to "75", "localClickPos" to "0.25,0.75"), encrypted = false,
            node = """{"resourceId":"list"}""")))
        assertTrue(result.error, result.isSuccess)
        val args = result.cases.single().steps.single().arguments
        assertEquals(true, args["node_scope"])
        assertEquals("list", args["resource_id"])
        assertEquals(75, args["distance_percent"])
        assertEquals(0.25, args["node_fraction_x"])
        assertEquals(0.75, args["node_fraction_y"])
        assertFalse(SoloPiCaseConverter.convert(legacyCase(step("SCROLL_TO_TOP", encrypted = false))).isSuccess)
    }

    @Test
    fun nodeScrollResolvesVariableStartAndRejectsInvalidValues() {
        for (position in listOf("${'$'}{position}", "${'$'}{x},${'$'}{y}")) {
            val result = SoloPiCaseConverter.convert(legacyCase(step("SCROLL_TO_TOP", encrypted = false,
                node = """{"resourceId":"list"}""", params = mapOf("localClickPos" to position))))
            assertTrue(result.error, result.isSuccess)
            val step = result.cases.single().steps.single()
            val resolved = ReplayControlFlow.resolveStep(step, mapOf("position" to "0.25,0.75", "x" to "0.25", "y" to "0.75"))
            assertEquals(0.25, resolved.arguments["node_fraction_x"])
            assertEquals(0.75, resolved.arguments["node_fraction_y"])
            assertFalse(resolved.arguments.containsKey("legacy_node_scroll_position"))
            val invalidValues = if (position == "${'$'}{position}")
                listOf("NaN,0.5", "1.1,0.5", "0.5", "0.5,0.5,0.5") else listOf("NaN", "1.1", "bad", "0.5,0.5")
            for (invalid in invalidValues) {
                assertTrue(runCatching { ReplayControlFlow.resolveStep(step,
                    mapOf("position" to invalid, "x" to invalid, "y" to "0.5")) }.isFailure)
            }
            assertTrue(runCatching { ReplayControlFlow.resolveStep(step, emptyMap()) }.isFailure)
        }
    }

    @Test
    fun captureTreeScrollUsesImageTarget() {
        val result = SoloPiCaseConverter.convert(legacyCase(step("SCROLL_TO_TOP", encrypted = false,
            node = """{"nodeType":"CaptureTree","extra":{"captureImage":"dGVtcGxhdGU=","originSize":"720,1280"}}""")))
        assertTrue(result.error, result.isSuccess)
        val args = result.cases.single().steps.single().arguments
        assertEquals("dGVtcGxhdGU=", args["template_base64"])
        assertEquals(true, args["node_scope"])
        assertEquals(720, args["source_screen_width"])
    }

    @Test
    fun classifiesEveryPerformActionEnumFromTheSoloPiSourceBaseline() {
        val sourceActions = listOf(
            "CANCEL", "CLICK", "LONG_CLICK", "INPUT", "MULTI_CLICK", "CLICK_IF_EXISTS",
            "CLICK_QUICK", "CLICK_AND_INPUT", "INPUT_SEARCH", "SCROLL_TO_BOTTOM", "SCROLL_TO_TOP",
            "SCROLL_TO_RIGHT", "SCROLL_TO_LEFT", "GESTURE", "ASSERT", "SLEEP_UNTIL", "OTHER_NODE",
            "BACK", "RELOAD", "HANDLE_ALERT", "JUMP_TO_PAGE", "CHANGE_MODE", "GENERATE_QR_CODE",
            "GENERATE_BAR_CODE", "GLOBAL_SCROLL_TO_BOTTOM", "GLOBAL_SCROLL_TO_TOP",
            "GLOBAL_SCROLL_TO_RIGHT", "GLOBAL_SCROLL_TO_LEFT", "KEYBOARD_INPUT", "INPUT_GLOBAL",
            "GLOBAL_PINCH_OUT", "GLOBAL_PINCH_IN", "GLOBAL_GESTURE", "GOTO_INDEX", "CLEAR_DATA",
            "ASSERT_TOAST", "KILL_PROCESS", "SLEEP", "SCREENSHOT", "HOME", "NOTIFICATION",
            "RECENT_TASK", "DEVICE_INFO", "EXECUTE_SHELL", "PAUSE", "RESUME", "OTHER_GLOBAL",
            "FINISH", "FOCUS", "LET_NODE", "LET", "LOAD_PARAM", "CHECK_NODE", "CHECK", "FORCE_STOP",
            "NORMAL_EXIT", "HANDLE_PERMISSION_ALERT", "HIDE_INPUT_METHOD", "DELETE_CASE", "EXPORT_CASE",
            "PLAY_MULTI_TIMES", "GEN_MULTI_PARAM", "WHILE", "IF", "CONTINUE", "BREAK"
        )
        assertEquals(66, sourceActions.size)

        sourceActions.forEach { action ->
            val sourceStep = when (action) {
                "OTHER_NODE" -> step(
                    action,
                    params = mapOf("targetAction" to "clickByScreenshot", "targetImage" to "dGVtcGxhdGU="),
                    encrypted = false
                )
                "OTHER_GLOBAL" -> step(
                    action,
                    params = mapOf("targetAction" to "startRecord"),
                    encrypted = false
                )
                else -> step(action, encrypted = false)
            }
            val error = SoloPiCaseConverter.convert(legacyCase(sourceStep)).error.orEmpty()
            assertFalse("$action is missing from ACTION_NAMES: $error", error.contains("不支持动作"))
            assertFalse("$action reached the generic no-executor fallback: $error", error.contains("暂无等价执行器"))
        }
    }

    private fun legacyCase(vararg steps: String): String {
        val operationLog = """{"steps":[${steps.joinToString(",") }]}"""
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        return """{"caseName":"旧登录用例","caseDesc":"兼容导入","targetAppPackage":"com.example.target","operationLog":"$operationLog"}"""
    }

    private fun legacyCaseWithSettings(settings: String, vararg steps: String): String {
        val operationLog = """{"steps":[${steps.joinToString(",") }]}"""
        return com.google.gson.JsonObject().apply {
            addProperty("caseName", "旧登录用例")
            addProperty("caseDesc", "兼容导入")
            addProperty("targetAppPackage", "com.example.target")
            addProperty("advanceSettings", settings)
            addProperty("operationLog", operationLog)
        }.toString()
    }

    private fun step(
        action: String,
        params: Map<String, String> = emptyMap(),
        encrypted: Boolean = true,
        node: String? = null
    ): String {
        val paramsJson = params.entries.joinToString(",") { (key, value) -> "\"$key\":\"$value\"" }
        val nodeJson = node?.let { ",\"operationNode\":$it" }.orEmpty()
        return """{"stepId":"step-$action","operationMethod":{"actionEnum":"$action","encrypt":$encrypted,"operationParam":{$paramsJson}}$nodeJson}"""
    }

    private fun encrypt(value: String, seed: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(LegacySoloPiCrypto.deriveKey(seed), "AES"))
        return cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02X".format(it) }
    }

    private object JsonParserHelper {
        fun objectFrom(value: String) = com.google.gson.JsonParser.parseString(value).asJsonObject
    }
}
