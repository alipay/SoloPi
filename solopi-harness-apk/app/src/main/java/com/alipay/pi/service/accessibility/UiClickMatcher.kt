package com.alipay.pi.service.accessibility

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/** Matching shared by accessibility and uiautomator click paths. */
internal object UiClickMatcher {
    data class Query(val text: String?, val resourceId: String?, val desc: String?, val exactText: Boolean = false, val exactDesc: Boolean = false)
    data class Candidate(
        val text: String?, val resourceId: String?, val desc: String?,
        val enabled: Boolean, val visible: Boolean,
        val packageName: String? = null, val className: String? = null
    )
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)
    sealed class XmlResult {
        data object Missing : XmlResult()
        data object Ambiguous : XmlResult()
        data class Found(val bounds: Bounds) : XmlResult()
    }

    fun matches(query: Query, candidate: Candidate): Boolean {
        if (!candidate.enabled || !candidate.visible) return false
        if (query.text != null) {
            val matchesText = if (query.exactText) candidate.text?.equals(query.text, ignoreCase = true) == true ||
                candidate.desc?.equals(query.text, ignoreCase = true) == true
            else candidate.text?.contains(query.text, ignoreCase = true) == true ||
                candidate.desc?.contains(query.text, ignoreCase = true) == true
            if (!matchesText) return false
        }
        if (query.desc != null && (if (query.exactDesc) candidate.desc?.equals(query.desc, ignoreCase = true)
                else candidate.desc?.contains(query.desc, ignoreCase = true)) != true) return false
        if (query.resourceId != null) {
            val actual = candidate.resourceId ?: return false
            if (!actual.equals(query.resourceId, ignoreCase = true) &&
                !actual.substringAfterLast('/').equals(query.resourceId, ignoreCase = true)) return false
        }
        return true
    }

    fun remainsSame(query: Query, original: Candidate, current: Candidate): Boolean =
        original == current && matches(query, current)

    fun findInXml(xml: String, query: Query): XmlResult {
        var matches = 0
        var bounds: Bounds? = null
        // XML requires this exact case-sensitive token to introduce a DTD. Android's
        // SAX implementation does not support the standard parser feature to reject it.
        require(!xml.contains("<!DOCTYPE")) { "DOCTYPE is not allowed" }
        val parser = SAXParserFactory.newInstance().newSAXParser()
        parser.parse(InputSource(StringReader(xml)), object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                throw SAXException("External entities are not allowed")
            }

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
                if (qName != "node" && localName != "node") return
                val candidate = Candidate(
                    attributes.getValue("text"), attributes.getValue("resource-id"),
                    attributes.getValue("content-desc"),
                    attributes.getValue("enabled")?.toBooleanStrictOrNull() ?: true,
                    attributes.getValue("visible-to-user")?.toBooleanStrictOrNull() ?: true
                )
                if (!matches(query, candidate)) return
                matches++
                bounds = parseBounds(attributes.getValue("bounds"))
            }
        })
        return when {
            matches > 1 -> XmlResult.Ambiguous
            matches == 1 && bounds != null -> XmlResult.Found(bounds!!)
            else -> XmlResult.Missing
        }
    }

    private fun parseBounds(value: String?): Bounds? {
        val match = value?.let { Regex("""^\[(\d+),(\d+)]\[(\d+),(\d+)]$""").matchEntire(it) } ?: return null
        val values = match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
        return Bounds(values[0], values[1], values[2], values[3]).takeIf {
            it.right > it.left && it.bottom > it.top
        }
    }
}
