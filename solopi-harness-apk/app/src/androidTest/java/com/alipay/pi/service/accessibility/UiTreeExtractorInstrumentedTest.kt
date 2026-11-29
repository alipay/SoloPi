package com.alipay.pi.service.accessibility

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import android.view.Display
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.alipay.pi.workflow.StatusPageTree
import com.google.gson.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

class UiTreeFixtureActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (intent.getBooleanExtra("point_overlap_fixture", false)) {
            val status = TextView(this).apply { text = "overlap-clicks:0" }
            val target = TextView(this).apply {
                contentDescription = "overlap-target"
                text = "Tap target"
                setOnClickListener { status.text = "overlap-clicks:1" }
            }
            val layer = android.widget.FrameLayout(this).apply {
                addView(target, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(TextView(context).apply {
                    text = "unrelated overlay"; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    if (!intent.getBooleanExtra("passive_overlap", false)) setOnClickListener { }
                },
                    android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (80 * resources.displayMetrics.density).toInt(), android.view.Gravity.BOTTOM))
            }
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(status)
                addView(layer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (300 * resources.displayMetrics.density).toInt()))
            })
            return
        }
        if (intent.getBooleanExtra("real_webview_fixture", false)) {
            setContentView(android.webkit.WebView(this).apply {
                settings.javaScriptEnabled = true
                addJavascriptInterface(object {
                    @android.webkit.JavascriptInterface fun clicked() { android.util.Log.i("SoloPiWebFixture", "clicked") }
                }, "testWitness")
                loadDataWithBaseURL(null, "<html><body style=\"padding-top:120px\"><button onclick=\"this.textContent='LegacyWebFixtureClicked';testWitness.clicked()\">LegacyWebFixtureLabel</button></body></html>", "text/html", "UTF-8", null)
            })
            return
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusableInTouchMode = true
            requestFocus()
        }
        repeat(8) { index ->
            list.addView(TextView(this).apply {
                text = "Visible item $index"
                textSize = 16f
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (32 * resources.displayMetrics.density).toInt()))
        }
        list.addView(EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText("fixture-secret")
            contentDescription = "fixture-password-description"
        })
        list.addView(LinearLayout(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.isPassword = true
                }
            }
            addView(TextView(context).apply {
                text = "fixture-child-secret"
                contentDescription = "fixture-child-description"
            })
        })
        list.addView(LinearLayout(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.webkit.WebView"
                }
            }
            addView(TextView(context).apply { text = "fixture-web-child" })
        })
        setContentView(ScrollView(this).apply { addView(list) })
    }
}

@RunWith(AndroidJUnit4::class)
class UiTreeExtractorInstrumentedTest {
    @Test fun recordingNodeSnapshotUsesCompleteTargetTreeAndHidesPasswordSubtrees() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        instrumentation.targetContext.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.UiTreeFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val deadline = SystemClock.uptimeMillis() + 15_000
        var snapshot: RecordingNodeTreeSnapshot.Snapshot? = null
        while (snapshot == null && SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            if (root != null) try {
                snapshot = RecordingNodeTreeSnapshot.capture(root, "com.alipay.pi.test")
                assertTrue(RecordingNodeTreeSnapshot.capture(root, "com.example.other") == null)
            } finally { @Suppress("DEPRECATION") root.recycle() }
            if (snapshot == null) SystemClock.sleep(100)
        }
        val nodes = requireNotNull(snapshot) { "Unable to read complete fixture tree" }.nodes
        assertTrue(nodes.any { it.text == "Visible item 0" })
        assertFalse(nodes.any { it.text?.contains("fixture-secret") == true || it.text == "fixture-child-secret" ||
            it.description == "fixture-password-description" || it.description == "fixture-child-description" })
        assertTrue(nodes.any { it.sensitive })
        val target = nodes.single { it.text == "Visible item 0" }
        val b = target.bounds
        val selection = com.alipay.pi.testing.RecordingNodeSelectionPolicy.select(nodes, (b.left + b.right) / 2, (b.top + b.bottom) / 2)
        assertTrue("Visible fixture item must have a unique locator", selection?.node == target)
    }

    @Test fun legacyLocatorMatchesActualWebViewXPath() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableWebViewLocator") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val checkService = InstrumentationRegistry.getArguments().getString("disposableWebViewService") == "1"
        val automation = if (checkService) instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            else instrumentation.uiAutomation
        instrumentation.targetContext.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.UiTreeFixtureActivity")
            .putExtra("real_webview_fixture", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        fun find(node: AccessibilityNodeInfo, inWeb: Boolean): Pair<String, String>? {
            val web = inWeb || node.className?.toString() == "android.webkit.WebView"
            val text = node.text?.toString().orEmpty()
            val description = node.contentDescription?.toString().orEmpty()
            if (web && node.className?.toString() != "android.webkit.WebView" &&
                ((text == "LegacyWebFixtureLabel" && description.isEmpty()) ||
                    (description == "LegacyWebFixtureLabel" && text.isEmpty()))) {
                return node.className.toString() to if (text.isNotEmpty()) "description" else "text"
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                val result = try { find(child, web) } finally { child.recycle() }
                if (result != null) return result
            }
            return null
        }
        fun copy(node: AccessibilityNodeInfo, parent: UiLocator.UiNode? = null): UiLocator.UiNode {
            val result = UiLocator.UiNode(className = node.className?.toString().orEmpty(),
                text = node.text?.toString().orEmpty(), description = node.contentDescription?.toString().orEmpty(), parent = parent)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                try { result.children.add(copy(child, result)) } finally { child.recycle() }
            }
            return result
        }
        var target: Pair<String, String>? = null
        var snapshot: UiLocator.UiNode? = null
        val loadDeadline = SystemClock.uptimeMillis() + 20_000
        while (target == null && SystemClock.uptimeMillis() < loadDeadline) {
            val root = automation.rootInActiveWindow
            if (root != null) try {
                target = find(root, false)
                if (target != null) snapshot = copy(root)
            } finally { root.recycle() }
            if (target == null) SystemClock.sleep(200)
        }
        val (className, missingField) = requireNotNull(target) { "WebView did not expose the expected accessibility node" }
        val xpath = "//$className[@$missingField='LegacyWebFixtureLabel']"
        val result = UiLocator.bestLegacyMatches(requireNotNull(snapshot), UiLocator.NodeQuery(xpath = xpath))
        assertTrue("Legacy XPath did not uniquely match actual WebView", result.size == 1)
        if (checkService) {
            val serviceDeadline = SystemClock.uptimeMillis() + 30_000
            while (!AccessibilityCoreService.isRunning() && SystemClock.uptimeMillis() < serviceDeadline) SystemClock.sleep(100)
            assertTrue("Accessibility service did not bind", AccessibilityCoreService.isRunning())
            val match = UIQuerier().findXpathMatch(null, Display.DEFAULT_DISPLAY, legacyQuery = UiLocator.NodeQuery(xpath = xpath))
            try {
                assertTrue("Service did not uniquely match WebView", match.windowAvailable && match.count == 1)
                assertTrue("WebView rejected click", requireNotNull(match.node).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            finally { match.node?.recycle() }
            fun containsClicked(node: AccessibilityNodeInfo): Boolean {
                if (node.text?.toString() == "LegacyWebFixtureClicked" || node.contentDescription?.toString() == "LegacyWebFixtureClicked") return true
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    val found = try { containsClicked(child) } finally { child.recycle() }
                    if (found) return true
                }
                return false
            }
            val clickDeadline = SystemClock.uptimeMillis() + 5_000
            var clicked = false
            while (!clicked && SystemClock.uptimeMillis() < clickDeadline) {
                val root = automation.rootInActiveWindow
                if (root != null) clicked = try { containsClicked(root) } finally { root.recycle() }
                if (!clicked) SystemClock.sleep(100)
            }
            assertTrue("WebView did not observe the click", clicked)
        }
    }

    @Test fun locatorRejectsOverdeepTreeWithoutReturningPartialMatch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposableLocatorDepth") == "1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val serviceDeadline = SystemClock.uptimeMillis() + 30_000
        while (!AccessibilityCoreService.isRunning() && SystemClock.uptimeMillis() < serviceDeadline) SystemClock.sleep(100)
        assertTrue("Accessibility service did not bind", AccessibilityCoreService.isRunning())
        fun launch(depth: Int) {
            context.startActivity(Intent().setClassName("com.alipay.pi.test", "com.alipay.pi.service.accessibility.ScrollFixtureActivity")
                .putExtra("locator_depth_fixture", depth).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            SystemClock.sleep(1_000)
        }
        val query = UiClickMatcher.Query("depth fixture target", null, null)
        launch(2)
        val deadline = SystemClock.uptimeMillis() + 10_000
        var normal = UIQuerier().findClickMatch(query, Display.DEFAULT_DISPLAY)
        while ((!normal.windowAvailable || normal.count != 1) && SystemClock.uptimeMillis() < deadline) {
            normal.node?.recycle()
            SystemClock.sleep(100)
            normal = UIQuerier().findClickMatch(query, Display.DEFAULT_DISPLAY)
        }
        try { assertTrue(normal.windowAvailable); assertTrue(normal.count == 1) }
        finally { normal.node?.recycle() }
        launch(105)
        val root = requireNotNull(AccessibilityCoreService.instance?.getActiveWindowRoot())
        fun targetDepth(node: AccessibilityNodeInfo, depth: Int): Int {
            if (node.text?.toString() == "depth fixture target") return depth
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                val found = try { targetDepth(child, depth + 1) } finally { child.recycle() }
                if (found >= 0) return found
            }
            return -1
        }
        try { assertTrue("Fixture must expose a target beyond depth 100", targetDepth(root, 0) > 100) }
        finally { root.recycle() }
        val deep = UIQuerier().findClickMatch(query, Display.DEFAULT_DISPLAY)
        try { assertFalse(deep.windowAvailable); assertTrue(deep.node == null); assertTrue(deep.count == 0) }
        finally { deep.node?.recycle() }
    }

    @Test fun emptyRootBoundsAndEmptyTreeAreIdentified() {
        @Suppress("DEPRECATION")
        val root = AccessibilityNodeInfo.obtain()
        try {
            root.className = "android.widget.FrameLayout"
            root.setBoundsInScreen(Rect())
            val observation = UiTreeExtractor().extractRootObservation(root)
            assertTrue(observation.text, observation.text.startsWith("Screen: 0x0\n"))
            assertTrue(observation.emptyRootWithoutNodes)
        } finally { root.recycle() }
    }

    @Test fun emptyTreeWithValidRootBoundsIsNotIdentifiedAsAnInvalidRoot() {
        @Suppress("DEPRECATION")
        val root = AccessibilityNodeInfo.obtain()
        try {
            root.className = "android.widget.FrameLayout"
            root.setBoundsInScreen(Rect(0, 0, 1080, 1920))
            val observation = UiTreeExtractor().extractRootObservation(root)
            assertTrue(observation.text, observation.text.startsWith("Screen: 1080x1920\n"))
            assertFalse(observation.emptyRootWithoutNodes)
        } finally { root.recycle() }
    }

    @Test fun visibleScrollableItemsBeyondFiveAreIncludedAndPasswordIsHidden() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrumentation.context, UiTreeFixtureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        instrumentation.targetContext.startActivity(intent)
        var fixtureVisible = false
        try {
            val automation = instrumentation.uiAutomation
            val deadline = SystemClock.uptimeMillis() + 10_000
            var root = automation.rootInActiveWindow
            while (root?.packageName?.toString() != instrumentation.context.packageName && SystemClock.uptimeMillis() < deadline) {
                root?.recycle()
                SystemClock.sleep(100)
                root = automation.rootInActiveWindow
            }
            val fixtureRoot = requireNotNull(root) { "Fixture window did not appear" }
            if (fixtureRoot.packageName?.toString() != instrumentation.context.packageName) {
                fixtureRoot.recycle()
                error("Fixture window did not appear")
            }
            fixtureVisible = true
            val tree = try {
                val children = fixtureRoot.findAccessibilityNodeInfosByText("fixture-child-secret")
                assertTrue("Fixture child must be exposed", children.isNotEmpty())
                try {
                    val parent = requireNotNull(children.first().parent)
                    try { assertTrue("Fixture parent must be marked password", parent.isPassword) }
                    finally { parent.recycle() }
                } finally { children.forEach { it.recycle() } }
                val captured = StatusPageTree.capture(fixtureRoot)
                fun findText(node: JsonObject, text: String): JsonObject? {
                    if (node.get("text")?.asString == text) return node
                    for (child in node.getAsJsonArray("children")) {
                        findText(child.asJsonObject, text)?.let { return it }
                    }
                    return null
                }
                fun findClass(node: JsonObject, name: String): JsonObject? {
                    if (node.get("className")?.asString == name) return node
                    for (child in node.getAsJsonArray("children")) {
                        findClass(child.asJsonObject, name)?.let { return it }
                    }
                    return null
                }
                assertTrue(requireNotNull(findClass(captured, "android.webkit.WebView")).get("isWebView").asBoolean)
                assertTrue(requireNotNull(findText(captured, "fixture-web-child")).get("isWebView").asBoolean)
                assertFalse(requireNotNull(findText(captured, "Visible item 0")).get("isWebView").asBoolean)
                UiTreeExtractor().extractRoot(fixtureRoot)
            } finally { fixtureRoot.recycle() }
            assertTrue(tree, tree.contains("Visible item 0"))
            assertTrue(tree, tree.contains("Visible item 7"))
            assertFalse(tree, tree.contains("fixture-secret"))
            assertFalse(tree, tree.contains("fixture-password-description"))
            assertFalse(tree, tree.contains("fixture-child-secret"))
            assertFalse(tree, tree.contains("fixture-child-description"))
        } finally {
            if (fixtureVisible) instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }
}
