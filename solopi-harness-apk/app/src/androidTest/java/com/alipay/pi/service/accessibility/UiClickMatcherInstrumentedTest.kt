package com.alipay.pi.service.accessibility

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UiClickMatcherInstrumentedTest {
    private val query = UiClickMatcher.Query("Save", "save", null)

    @Test fun uniqueNodeIsParsedOnDevice() {
        val xml = """<hierarchy><node text="Save &amp; close" resource-id="pkg:id/save"
            bounds="[10,20][110,120]" /></hierarchy>"""

        assertEquals(
            UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(10, 20, 110, 120)),
            UiClickMatcher.findInXml(xml, query)
        )
    }

    @Test fun nestedMatchingNodesAreAmbiguousOnDevice() {
        val xml = """<hierarchy><node text="Save" resource-id="pkg:id/save" bounds="[0,0][100,100]">
            <node text="Save" resource-id="pkg:id/save" bounds="[10,10][90,90]" />
        </node></hierarchy>"""

        assertEquals(UiClickMatcher.XmlResult.Ambiguous, UiClickMatcher.findInXml(xml, query))
    }

    @Test fun documentTypeIsRejectedOnDevice() {
        val xml = """<!DOCTYPE hierarchy [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <hierarchy><node text="&xxe;" bounds="[0,0][10,10]" /></hierarchy>"""

        assertTrue(runCatching { UiClickMatcher.findInXml(xml, query) }.isFailure)
    }

    @Test fun externalDtdAndInternalEntityExpansionAreRejectedOnDevice() {
        val documents = listOf(
            """<!DOCTYPE hierarchy SYSTEM "https://example.invalid/external.dtd"><hierarchy/>""",
            """<!DOCTYPE hierarchy [<!ENTITY a "Save"><!ENTITY b "&a;&a;">]><hierarchy><node text="&b;" /></hierarchy>"""
        )
        documents.forEach { xml -> assertTrue(runCatching { UiClickMatcher.findInXml(xml, query) }.isFailure) }
    }

    @Test fun escapedDoctypeTextIsParsedOnDevice() {
        val xml = """<hierarchy><node text="Save &lt;!DOCTYPE" resource-id="pkg:id/save" bounds="[0,0][10,10]" /></hierarchy>"""

        assertEquals(
            UiClickMatcher.XmlResult.Found(UiClickMatcher.Bounds(0, 0, 10, 10)),
            UiClickMatcher.findInXml(xml, query)
        )
    }
}
