package com.alipay.pi.service.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiClickMatcherTest {
    @Test fun exactDescriptionDoesNotMatchLongerDescriptions() {
        val query = UiClickMatcher.Query(null, null, "submit", exactDesc = true)
        val exact = UiClickMatcher.Candidate(null, null, "Submit", true, true)
        val longer = exact.copy(desc = "Submit order")
        assertTrue(UiClickMatcher.matches(query, exact))
        assertFalse(UiClickMatcher.matches(query, longer))
        assertTrue(UiClickMatcher.matches(query.copy(exactDesc = false), longer))
    }
    @Test fun exactRecordedTextRejectsPartialAndStillRejectsDuplicates() {
        val exact = UiClickMatcher.Query("b", null, null, exactText = true)
        val xml = """<hierarchy><node text="b" bounds="[0,0][10,10]"/><node text="Result: b" bounds="[10,0][20,10]"/></hierarchy>"""
        assertEquals(UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(0, 0, 10, 10)), UiClickMatcher.findInXml(xml, exact))
        assertEquals(UiClickMatcher.XmlResult.Ambiguous, UiClickMatcher.findInXml(xml, exact.copy(exactText = false)))
        val duplicate = xml.replace("Result: b", "b")
        assertEquals(UiClickMatcher.XmlResult.Ambiguous, UiClickMatcher.findInXml(duplicate, exact))
    }
    @Test fun keyboardTextMatchesWholeTextOrDescriptionIgnoringCase() {
        val query = UiClickMatcher.Query("a", null, null, exactText = true)
        fun candidate(text: String?, description: String? = null) = UiClickMatcher.Candidate(text, null, description, true, true)
        assertTrue(UiClickMatcher.matches(query, candidate("A")))
        assertTrue(UiClickMatcher.matches(query, candidate(null, "a")))
        assertFalse(UiClickMatcher.matches(query, candidate("Cancel")))
        assertFalse(UiClickMatcher.matches(query, candidate("ab")))
    }
    private val query = UiClickMatcher.Query("Save", "save", null)

    @Test fun conditionsMustMatchOneEnabledVisibleNode() {
        assertTrue(UiClickMatcher.matches(query, UiClickMatcher.Candidate("Save now", "pkg:id/save", null, true, true)))
        assertFalse(UiClickMatcher.matches(query, UiClickMatcher.Candidate("Save", "pkg:id/other", null, true, true)))
        assertFalse(UiClickMatcher.matches(query, UiClickMatcher.Candidate("Save", "pkg:id/save", null, false, true)))
        assertFalse(UiClickMatcher.matches(query, UiClickMatcher.Candidate("Save", "pkg:id/save", null, true, false)))
    }

    @Test fun idOnlyMatchDoesNotHideChangesToOtherNodeProperties() {
        val idQuery = UiClickMatcher.Query(null, "save", null)
        val original = UiClickMatcher.Candidate("Alice", "pkg:id/save", "Save Alice", true, true, "pkg", "Button")
        assertTrue(UiClickMatcher.remainsSame(idQuery, original, original.copy()))
        assertFalse(UiClickMatcher.remainsSame(idQuery, original, original.copy(text = "Bob")))
        assertFalse(UiClickMatcher.remainsSame(idQuery, original, original.copy(desc = "Save Bob")))
        assertFalse(UiClickMatcher.remainsSame(idQuery, original, original.copy(packageName = "other")))
        assertFalse(UiClickMatcher.remainsSame(idQuery, original, original.copy(className = "TextView")))
    }

    @Test fun xmlRequiresOneMatchingNodeIncludingNestedNodes() {
        val xml = """<hierarchy><node text="Save" resource-id="pkg:id/save" bounds="[0,0][100,100]">
            <node text="Save" resource-id="pkg:id/save" bounds="[10,10][90,90]" />
        </node></hierarchy>"""
        assertEquals(UiClickMatcher.XmlResult.Ambiguous, UiClickMatcher.findInXml(xml, query))
    }

    @Test fun xmlDoesNotCombineConditionsFromDifferentNodes() {
        val xml = """<hierarchy><node text="Save" resource-id="pkg:id/other" bounds="[0,0][10,10]" />
            <node text="Cancel" resource-id="pkg:id/save" bounds="[10,0][20,10]" /></hierarchy>"""
        assertEquals(UiClickMatcher.XmlResult.Missing, UiClickMatcher.findInXml(xml, query))
    }

    @Test fun xmlIgnoresDisabledMatchesAndDecodesAttributes() {
        val xml = """<hierarchy><node text="Save &amp; close" resource-id="pkg:id/save" bounds="[0,0][20,10]" />
            <node text="Save" resource-id="pkg:id/save" enabled="false" bounds="[0,10][20,20]" /></hierarchy>"""
        assertEquals(UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(0, 0, 20, 10)), UiClickMatcher.findInXml(xml, query))
    }

    @Test fun invalidBoundsCannotBeClicked() {
        val xml = """<hierarchy><node text="Save" resource-id="pkg:id/save" bounds="[5,0][5,10]" /></hierarchy>"""
        assertEquals(UiClickMatcher.XmlResult.Missing, UiClickMatcher.findInXml(xml, query))
    }

    @Test fun rejectsDocumentTypeDeclarations() {
        val xml = """<!DOCTYPE hierarchy [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <hierarchy><node text="&xxe;" bounds="[0,0][10,10]" /></hierarchy>"""
        assertTrue(runCatching { UiClickMatcher.findInXml(xml, query) }.isFailure)
    }

    @Test fun rejectsExternalDtdAndInternalEntityExpansion() {
        val documents = listOf(
            """<!DOCTYPE hierarchy SYSTEM "https://example.invalid/external.dtd"><hierarchy/>""",
            """<!DOCTYPE hierarchy [<!ENTITY a "Save"><!ENTITY b "&a;&a;">]><hierarchy><node text="&b;" /></hierarchy>"""
        )
        documents.forEach { xml -> assertTrue(runCatching { UiClickMatcher.findInXml(xml, query) }.isFailure) }
    }

    @Test fun acceptsEscapedDoctypeTextAsData() {
        val xml = """<hierarchy><node text="Save &lt;!DOCTYPE" resource-id="pkg:id/save" bounds="[0,0][10,10]" /></hierarchy>"""
        assertEquals(UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(0, 0, 10, 10)), UiClickMatcher.findInXml(xml, query))
    }
}
