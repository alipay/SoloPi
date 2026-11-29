package com.alipay.pi.service.accessibility

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.util.Collections
import java.util.IdentityHashMap
import javax.xml.parsers.SAXParserFactory

/**
 * Multi-strategy UI element locator migrated from SoloPi's `OperationNodeLocator` /
 * `XpathLocator` (pure Kotlin rewrite, no SoloPi runtime dependency).
 *
 * Works against the uiautomator XML dump format (ADB/shell fallback path of
 * `phone_get_ui_tree`), which the previous `findElementBoundsInXml` only handled with a
 * loose substring OR-match that picked the first hit. This evaluator builds an actual node
 * tree from the XML and ranks candidates across strategies — a node matching on more
 * signals (text + resourceId + className) outscores one matching on just text, and ties are
 * broken by normalized distance to a reference point. XPath is supported as a first-class
 * query (chain of `className[index]` / `className[@attr="v"]` segments).
 *
 * Pure functions with bounded XML parsing.
 */
object UiLocator {

    // Strategy flags (mirroring SoloPi's FLAG_* values)
    const val FLAG_CHILDNODE = 0x00000001
    const val FLAG_SELF = 0x00000010
    const val FLAG_XPATH = 0x00000100
    const val FLAG_RESOURCE_ID = 0x00001000
    const val FLAG_TEXT = 0x10000000
    const val FLAG_CLASS_NAME = 0x00100000

    val DEFAULT_FLAGS = FLAG_XPATH or FLAG_RESOURCE_ID or FLAG_SELF or FLAG_TEXT or FLAG_CHILDNODE

    data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        fun area(): Int = width * height
    }

    data class UiNode(
        val className: String = "",
        val text: String = "",
        val description: String = "",
        val resourceId: String = "",   // short id (after last '/')
        val fullResourceId: String = "",
        val bounds: Rect? = null,
        val index: Int = 0,
        val clickable: Boolean = false,
        val enabled: Boolean = true,
        val packageName: String = "",
        val visible: Boolean = true,
        val focusable: Boolean = false,
        val focused: Boolean = false,
        val scrollable: Boolean = false,
        val checkable: Boolean = false,
        val checked: Boolean = false,
        val password: Boolean? = null,
        val children: MutableList<UiNode> = mutableListOf(),
        var parent: UiNode? = null,
        val resourceIdExplicitlyEmpty: Boolean? = null,
        val textExplicitlyEmpty: Boolean? = true,
        val descriptionExplicitlyEmpty: Boolean? = true
    ) {
        val centerX: Int get() = bounds?.centerX ?: 0
        val centerY: Int get() = bounds?.centerY ?: 0
    }

    /** Query shape (subset of SoloPi OperationNode that matters for location). */
    data class NodeQuery(
        val text: String? = null,
        val description: String? = null,
        val resourceId: String? = null,
        val className: String? = null,
        val xpath: String? = null,
        val refBounds: Rect? = null,      // recorded bounds (tie-break by distance)
        val refScreenSize: Pair<Int, Int>? = null,
        val assistantNodes: List<AssistantNode> = emptyList(),
        val currentScreenSize: Pair<Int, Int>? = null,
        val accessibilityNode: Boolean = true,
        val extraFields: Map<String, String> = emptyMap()
    )

    data class AssistantNode(val className: String?, val resourceId: String?, val text: String?,
                             val description: String?, val parentHeight: Int)

    data class RankedHit(val node: UiNode, val score: Int)

    /** Fail closed if an unrelated visible node overlaps the target in this snapshot. */
    internal fun nodeUnobscured(root: UiNode, target: UiNode, point: Pair<Int, Int>? = null,
                                onOverlap: ((UiNode, Boolean) -> Unit)? = null,
                                allowPassivePeers: Boolean = false): Boolean {
        // Code security: a coordinate gesture must not target a visibly overlapping peer node.
        val ancestors = Collections.newSetFromMap(IdentityHashMap<UiNode, Boolean>())
        var cursor: UiNode? = target
        while (cursor != null && ancestors.add(cursor)) cursor = cursor.parent
        if (cursor != null || root !in ancestors) return false
        val box = target.bounds ?: return false
        if (box.width <= 0 || box.height <= 0) return false
        if (point != null && (point.first < box.left || point.first >= box.right || point.second < box.top || point.second >= box.bottom)) return false
        var count = 0
        var found = false
        fun visit(node: UiNode, inTarget: Boolean): Boolean {
            if (++count > 10_000) return false
            if (node === target) found = true
            val descendant = inTarget || node === target
            if (!descendant && node !in ancestors && node.visible) {
                val other = node.bounds ?: return false
                if (other.width > 0 && other.height > 0) {
                    val overlap = if (point == null) box.left < other.right && box.right > other.left && box.top < other.bottom && box.bottom > other.top
                    else point.first >= other.left && point.first < other.right && point.second >= other.top && point.second < other.bottom
                    val passive = allowPassivePeers && point != null && target.packageName.isNotBlank() && node.packageName == target.packageName &&
                        !node.clickable && !node.focusable && !node.scrollable && !node.checkable && node.password == false
                    if (overlap && !passive) { onOverlap?.invoke(node, found); return false }
                }
            }
            return node.children.all { visit(it, descendant) }
        }
        return visit(root, false) && found
    }

    /** Exact XPath produced by SoloPi AccessibilityNodeTree.getXpath(). */
    private fun legacyNodeXpath(node: UiNode): String {
        val segments = mutableListOf<String>()
        var current: UiNode? = node
        while (current != null) {
            val item = current
            val parent = item.parent
            val suffix = if (parent != null && parent.children.size > 1) {
                val index = parent.children.takeWhile { it !== item }.count { it.className == item.className } + 1
                "[$index]"
            } else ""
            segments += item.className + suffix
            current = parent
        }
        return segments.asReversed().joinToString("/", prefix = "/")
    }

    private fun legacyWebText(node: UiNode): String? {
        val seen = Collections.newSetFromMap(IdentityHashMap<UiNode, Boolean>())
        var current: UiNode? = node
        while (current != null && seen.add(current)) {
            if (current.className == "android.webkit.WebView") return node.text.ifEmpty { node.description }
            current = current.parent
        }
        return null
    }

    /** Require one visible scrollable viewport covering both ends of an automatic search swipe. */
    internal fun legacyScrollViewportAvailable(root: UiNode, x1: Int, y1: Int, x2: Int, y2: Int): Boolean {
        var matches = 0
        var visited = 0
        fun visit(node: UiNode, depth: Int) {
            if (++visited > 10_000 || depth > 100) throw IllegalStateException("UI tree exceeds limits")
            val b = node.bounds
            if (node.scrollable && node.visible && node.enabled && b != null &&
                x1 >= b.left && x1 < b.right && x2 >= b.left && x2 < b.right &&
                y1 >= b.top && y1 < b.bottom && y2 >= b.top && y2 < b.bottom) matches++
            node.children.forEach { visit(it, depth + 1) }
        }
        return runCatching { visit(root, 0); matches == 1 }.getOrDefault(false)
    }

    /** Rank legacy XPath and field strategies together; callers must reject tied leaders. */
    fun bestLegacyMatches(root: UiNode, query: NodeQuery): List<UiNode> {
        val all = mutableListOf<UiNode>()
        collectAll(root, all)
        val xpathMatches = Collections.newSetFromMap(IdentityHashMap<UiNode, Boolean>())
        query.xpath?.let { xpathMatches.addAll(findNodeByXpath(it, root, query.accessibilityNode)) }
        val text = query.text?.takeIf { it.isNotEmpty() }
        val desc = query.description?.takeIf { it.isNotEmpty() }
        val id = query.resourceId?.takeIf { it.isNotEmpty() }
        val childScores = IdentityHashMap<UiNode, Int>()
        val childPossibleScores = IdentityHashMap<UiNode, Int>()
        fun fieldMatch(expected: String?, actual: String, explicitEmpty: Boolean?): Boolean? = when {
            expected == null -> true
            expected.isNotEmpty() || actual.isNotEmpty() -> expected == actual
            else -> explicitEmpty
        }
        fun idMatch(expected: String?, node: UiNode): Boolean? = when {
            expected == null -> true
            expected.isNotEmpty() -> legacyResourceIdMatches(node, expected)
            node.fullResourceId.isNotEmpty() || node.resourceId.isNotEmpty() -> false
            else -> node.resourceIdExplicitlyEmpty
        }
        for (assistant in query.assistantNodes) {
            if (assistant.parentHeight !in 0..100) continue
            for (child in all) {
                if (!(assistant.className == "*" || child.className == assistant.className)) continue
                val webText = if (query.accessibilityNode) legacyWebText(child) else null
                val conditions = listOf(fieldMatch(assistant.text, webText ?: child.text, if (webText != null) true else child.textExplicitlyEmpty),
                    fieldMatch(assistant.description, webText ?: child.description, if (webText != null) true else child.descriptionExplicitlyEmpty), idMatch(assistant.resourceId, child))
                if (conditions.any { it == false }) continue
                var ancestor: UiNode? = child
                repeat(assistant.parentHeight) { ancestor = ancestor?.parent }
                val target = ancestor ?: continue
                if (query.className != "*" && query.className != target.className) continue
                childPossibleScores[target] = (childPossibleScores[target] ?: 0) + 2
                if (conditions.all { it == true }) childScores[target] = (childScores[target] ?: 0) + 2
            }
        }
        val ranked = mutableListOf<Triple<UiNode, Int, Int>>()
        for (node in all) {
            var score = (if (node in xpathMatches) 1 else 0) + (childScores[node] ?: 0)
            val webText = if (query.accessibilityNode) legacyWebText(node) else null
            val nodeText = webText ?: node.text
            val nodeDescription = webText ?: node.description
            if (query.accessibilityNode && query.className == "android.widget.EditText" && node.className == query.className) score += 1
            if (id != null && legacyResourceIdMatches(node, id)) score += 2
            if (query.extraFields.isNotEmpty() && query.extraFields.all { (key, value) ->
                    when (key) {
                        "className" -> node.className == value
                        "text" -> nodeText == value
                        "description" -> nodeDescription == value
                        "resourceId" -> node.fullResourceId.ifEmpty { node.resourceId } == value
                        "packageName" -> node.packageName == value
                        "xpath" -> query.accessibilityNode && legacyNodeXpath(node) == value
                        else -> false
                    }
                }) score += 2
            val needle = text ?: desc
            if (query.accessibilityNode && needle != null && (nodeText == needle || nodeDescription == needle)) score += 2
            var possibleScore = score + (childPossibleScores[node] ?: 0) - (childScores[node] ?: 0)
            val selfMatches = listOf(fieldMatch(query.text, nodeText, if (webText != null) true else node.textExplicitlyEmpty),
                fieldMatch(query.description, nodeDescription, if (webText != null) true else node.descriptionExplicitlyEmpty), idMatch(query.resourceId, node),
                query.className == "*" || (!query.className.isNullOrBlank() && node.className == query.className))
            if ((text != null || desc != null) && selfMatches.none { it == false }) {
                possibleScore += 2
                if (selfMatches.all { it == true }) score += 2
            }
            ranked.add(Triple(node, score, possibleScore))
        }
        val best = ranked.maxOfOrNull { it.second } ?: return emptyList()
        if (best <= 0) return emptyList()
        val candidates = ranked.filter { it.third >= best }
        val winners = candidates.map { it.first }
        if (winners.size < 2) return winners
        if (candidates.any { it.second != it.third }) return winners
        val ref = query.refBounds ?: return winners
        val recorded = query.refScreenSize ?: return winners
        val current = query.currentScreenSize ?: return winners
        if (recorded.first <= 0 || recorded.second <= 0 || current.first <= 0 || current.second <= 0 ||
            ref.width <= 0 || ref.height <= 0 || winners.any { it.bounds == null || it.bounds.width <= 0 || it.bounds.height <= 0 }) return winners
        val refX = (ref.left.toDouble() + ref.right) / 2.0 / recorded.first
        val refY = (ref.top.toDouble() + ref.bottom) / 2.0 / recorded.second
        fun distance(node: UiNode): Double {
            val bounds = requireNotNull(node.bounds)
            val dx = (bounds.left.toDouble() + bounds.right) / 2.0 / current.first - refX
            val dy = (bounds.top.toDouble() + bounds.bottom) / 2.0 / current.second - refY
            return dx * dx + dy * dy
        }
        val minimum = winners.minOf(::distance)
        return winners.filter { kotlin.math.abs(distance(it) - minimum) < 1e-12 }
    }

    // ---------- Locating ----------

    /** Locate the best node under [root] matching [query], or null. */
    fun locate(root: UiNode, query: NodeQuery, flags: Int = DEFAULT_FLAGS): UiNode? {
        if (query.xpath != null && flags and FLAG_XPATH != 0) {
            findNodeByXpath(query.xpath, root).firstOrNull()?.let { return it }
        }
        val ranked = RankedResult()
        val all = mutableListOf<UiNode>()
        collectAll(root, all)

        if (flags and FLAG_RESOURCE_ID != 0) {
            ranked.addAll(findByResourceId(all, query), 2)
        }
        if (flags and FLAG_TEXT != 0) {
            ranked.addAll(findByTextOrDesc(all, query), 2)
        }
        if (flags and FLAG_SELF != 0) {
            ranked.addAll(findBySelf(all, query), 2)
        }
        if (flags and FLAG_CLASS_NAME != 0 && !query.className.isNullOrBlank()) {
            ranked.addAll(findByClassName(all, query), 1)
        }
        // Infer screen size from root bounds for tie-break distance normalization.
        val (sw, sh) = root.bounds?.let { it.width to it.height }
            ?: (query.refScreenSize ?: (1080 to 2400))
        return ranked.top(query, sw, sh)?.node
    }

    private fun collectAll(node: UiNode, out: MutableList<UiNode>) {
        out.add(node)
        node.children.forEach { collectAll(it, out) }
    }

    private fun findByResourceId(all: List<UiNode>, q: NodeQuery): List<UiNode> {
        val want = q.resourceId?.trim()?.takeIf { it.isNotBlank() } ?: return emptyList()
        return all.filter { resourceIdMatches(it, want) }
    }

    /** SoloPi TEXT strategy: match on text or description, exact-ish (case-insensitive equals). */
    private fun findByTextOrDesc(all: List<UiNode>, q: NodeQuery): List<UiNode> {
        val wantText = q.text?.trim()?.takeIf { it.isNotBlank() }
        val wantDesc = q.description?.trim()?.takeIf { it.isNotBlank() } ?: wantText
        val needle = wantText ?: wantDesc ?: return emptyList()
        return all.filter {
            it.text.equals(needle, true) || it.description.equals(needle, true) ||
                // looser fallback: contains (preserves prior behavior reachability)
                it.text.contains(needle, true) || it.description.contains(needle, true)
        }
    }

    /** SELF: all provided fields must match (className wildcard "*"). */
    private fun findBySelf(all: List<UiNode>, q: NodeQuery): List<UiNode> {
        return all.filter { matchesSelf(it, q) }
    }

    private fun matchesSelf(n: UiNode, q: NodeQuery): Boolean {
        if (q.text != null && !n.text.equals(q.text, true)) return false
        if (q.description != null && !n.description.equals(q.description, true)) return false
        if (q.resourceId != null && !resourceIdMatches(n, q.resourceId)) return false
        if (q.className != null && q.className != "*" && !n.className.equals(q.className, true)) return false
        // at least one field must actually have been provided
        return q.text != null || q.description != null || q.resourceId != null || q.className != null
    }

    private fun findByClassName(all: List<UiNode>, q: NodeQuery): List<UiNode> {
        val want = q.className?.trim()?.takeIf { it.isNotBlank() && it != "*" } ?: return emptyList()
        return all.filter { it.className.equals(want, true) }
    }

    // ---------- XPath ----------

    /**
     * Mini-XPath, migrated from SoloPi `XpathLocator`. Supports a chain of segments
     * separated by `/` or `//`:
     *   /android.widget.TextView[@text="OK"]
     *   //TextView[2]
     *   /LinearLayout/TextView
     * `className` may be short (TextView) or full (android.widget.TextView); both match
     * against the node's class suffix. `[@k="v"]` filters on text/description/resourceId/
     * className/clickable; `[N]` is a 1-based index among same-class siblings.
     */
    fun findNodeByXpath(xpath: String, root: UiNode): List<UiNode> = findNodeByXpath(xpath, root, false)

    private fun findNodeByXpath(xpath: String, root: UiNode, legacyWeb: Boolean): List<UiNode> {
        val path = xpath.trim()
        if (path.isBlank()) return emptyList()
        // Split keeping track of "//" (descendant) vs "/" (child).
        val segments = parseXpathSegments(path)
        if (segments.isEmpty()) return emptyList()
        val syntheticRoot = UiNode(children = mutableListOf(root))
        var current = listOf(syntheticRoot)
        for (seg in segments) {
            current = matchSegment(current, seg, legacyWeb)
            if (current.isEmpty()) return emptyList()
        }
        return current
    }

    fun isValidXpath(xpath: String): Boolean = xpath.length <= 2048 && parseXpathSegments(xpath.trim()).isNotEmpty()

    private data class XpathSegment(
        val tag: String,
        val descendant: Boolean,   // "//" prefix
        val index: Int,            // 0 = all
        val filters: Map<String, String>
    )

    private fun parseXpathSegments(path: String): List<XpathSegment> {
        val out = mutableListOf<XpathSegment>()
        // Normalize: split on '/' but remember if preceded by another '/' (i.e. "//").
        val parts = mutableListOf<Pair<Boolean, String>>() // (descendant, raw)
        val sb = StringBuilder()
        var i = 0
        var descendant = false
        var brackets = 0
        var quote: Char? = null
        while (i < path.length) {
            val c = path[i]
            if (quote != null) {
                if (c == quote) quote = null
                sb.append(c); i++; continue
            }
            if (brackets > 0 && (c == '\'' || c == '"')) { quote = c; sb.append(c); i++; continue }
            if (c == '[') { brackets++; if (brackets > 1) return emptyList(); sb.append(c); i++; continue }
            if (c == ']') { brackets--; if (brackets < 0) return emptyList(); sb.append(c); i++; continue }
            if (c == '/' && brackets == 0) {
                if (path.startsWith("///", i)) return emptyList()
                if (sb.isNotEmpty()) {
                    parts += descendant to sb.toString()
                    sb.setLength(0)
                }
                descendant = path.startsWith("//", i) || (i > 0 && path[i - 1] == '/')
                // consume the second slash of "//"
                if (path.startsWith("//", i)) { i += 2; descendant = true; continue }
                i++
                continue
            }
            sb.append(c)
            i++
        }
        if (quote != null || brackets != 0 || path.endsWith('/')) return emptyList()
        if (sb.isNotEmpty()) parts += descendant to sb.toString()

        for ((desc, raw) in parts) {
            val seg = parseSegment(raw, desc) ?: return emptyList()
            out += seg
        }
        return out
    }

    private fun parseSegment(raw: String, descendant: Boolean): XpathSegment? {
        // raw like: TextView[@text="OK"][2]  or  TextView  or  TextView[2]
        var s = raw.trim()
        if (s.isEmpty()) return null
        var idx = 0
        val filters = mutableMapOf<String, String>()
        // pull trailing [...] groups
        while (s.endsWith("]")) {
            var open = -1
            var quote: Char? = null
            for (i in s.indices) {
                val c = s[i]
                if (quote != null) {
                    if (c == quote) quote = null
                } else if (c == '\'' || c == '"') {
                    quote = c
                } else if (c == '[') {
                    open = i
                }
            }
            if (open < 0) return null
            val inside = s.substring(open + 1, s.length - 1).trim()
            s = s.substring(0, open).trim()
            val attrMatch = Regex("""@([\w-]+)\s*=\s*(["'])(.*?)\2""").matchEntire(inside)
            if (attrMatch != null) {
                val key = attrMatch.groupValues[1]
                if (key !in setOf("text", "desc", "description", "content-desc", "resource-id", "resourceId", "id", "class", "className", "clickable") || filters.containsKey(key)) return null
                filters[key] = attrMatch.groupValues[3]
            } else {
                val parsed = inside.toIntOrNull()?.takeIf { it > 0 } ?: return null
                if (idx != 0) return null
                idx = parsed
            }
        }
        if (!s.matches(Regex("""(?:\*|[A-Za-z_][\w.$-]*)"""))) return null
        return XpathSegment(tag = s, descendant = descendant, index = idx, filters = filters)
    }

    private fun matchSegment(inputs: List<UiNode>, seg: XpathSegment, legacyWeb: Boolean): List<UiNode> {
        val matched = mutableListOf<UiNode>()
        for (input in inputs) {
            val candidates = if (seg.descendant) {
                mutableListOf<UiNode>().also { collectAll(input, it) }.filter { it !== input }
            } else {
                input.children.toList()
            }
            val filtered = candidates.filter { matchesTagAndFilters(it, seg, legacyWeb) }
            // de-dup by identity (collectAll may revisit; children are unique)
            if (seg.index > 0) {
                if (seg.index <= filtered.size) matched += filtered[seg.index - 1]
            } else {
                matched += filtered
            }
        }
        // de-dup preserving order
        val seen = Collections.newSetFromMap(IdentityHashMap<UiNode, Boolean>())
        return matched.filter { seen.add(it) }
    }

    private fun matchesTagAndFilters(n: UiNode, seg: XpathSegment, legacyWeb: Boolean): Boolean {
        if (!classMatches(n.className, seg.tag)) return false
        val webText = if (legacyWeb && seg.filters.keys.any { it in setOf("text", "desc", "description", "content-desc") }) legacyWebText(n) else null
        for ((k, v) in seg.filters) {
            val actual = when (k) {
                "text" -> webText ?: n.text
                "desc", "description", "content-desc" -> webText ?: n.description
                "resource-id", "resourceId", "id" -> n.resourceId
                "class", "className" -> n.className
                "clickable" -> n.clickable.toString()
                else -> ""
            }
            if (k in setOf("resource-id", "resourceId", "id")) {
                if (!resourceIdMatches(n, v)) return false
            } else if (actual != v) return false
        }
        return true
    }

    private fun resourceIdMatches(node: UiNode, expected: String): Boolean {
        val actual = node.fullResourceId.ifEmpty { node.resourceId }
        return if ('/' in expected) actual == expected else actual.substringAfterLast('/') == expected
    }

    /** SoloPi's legacy strategies compare the recorded node's complete resource ID exactly. */
    private fun legacyResourceIdMatches(node: UiNode, expected: String): Boolean =
        node.fullResourceId.ifEmpty { node.resourceId } == expected

    private fun classMatches(nodeClass: String, tag: String): Boolean {
        if (tag == "*") return true
        val suffix = nodeClass.substringAfterLast(".")
        return nodeClass == tag || suffix == tag
    }

    // ---------- Ranked result ----------

    private class RankedResult {
        private val nodes = mutableListOf<UiNode>()
        private val scores = mutableListOf<Int>()

        fun addAll(list: List<UiNode>, score: Int) {
            for (n in list) {
                val idx = nodes.indexOfFirst { it === n }
                if (idx >= 0) scores[idx] += score
                else { nodes += n; scores += score }
            }
        }

        fun top(q: NodeQuery, screenWidth: Int, screenHeight: Int): RankedHit? {
            if (nodes.isEmpty()) return null
            val maxScore = scores.maxOrNull() ?: return null
            val topNodes = nodes.filterIndexed { i, _ -> scores[i] == maxScore }
            val pick = if (topNodes.size == 1) {
                topNodes[0]
            } else {
                // tie-break: prefer visible/non-empty bounds, then distance to ref point.
                val withBounds = topNodes.filter { it.bounds != null && it.centerX > 0 && it.centerY > 0 }
                val pool = withBounds.ifEmpty { topNodes }
                val ref = q.refBounds
                if (ref == null) pool.first()
                else pool.minByOrNull { node ->
                    val dx = node.centerX.toFloat() / screenWidth - ref.centerX.toFloat() / (q.refScreenSize?.first ?: screenWidth)
                    val dy = node.centerY.toFloat() / screenHeight - ref.centerY.toFloat() / (q.refScreenSize?.second ?: screenHeight)
                    dx * dx + dy * dy
                } ?: pool.first()
            }
            return RankedHit(pick, maxScore)
        }
    }

    // ---------- XML parsing ----------

    /** Parse a uiautomator dump XML into a node tree. Returns the root or null. */
    fun parseXml(xml: String, allowSignedBounds: Boolean = false): UiNode? {
        if (xml.contains("<!DOCTYPE")) return null
        var root: UiNode? = null
        var count = 0
        val stack = ArrayDeque<UiNode>()
        return try {
            SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), object : DefaultHandler() {
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("External entities are not allowed")
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
                    if (qName != "node" && localName != "node") return
                    if (++count > 10_000 || stack.size >= 100) throw SAXException("UI tree exceeds limits")
                    val fields = HashMap<String, String>()
                    for (i in 0 until attributes.length) fields[attributes.getQName(i)] = attributes.getValue(i)
                    val node = parseAttrs(fields, allowSignedBounds)
                    if (stack.isEmpty()) {
                        if (root != null) throw SAXException("Multiple UI roots")
                        root = node
                    } else {
                        node.parent = stack.last()
                        stack.last().children.add(node)
                    }
                    stack.addLast(node)
                }
                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    if (qName == "node" || localName == "node") stack.removeLast()
                }
            })
            root
        } catch (_: Exception) { null }
    }

    private fun parseAttrs(map: Map<String, String>, allowSignedBounds: Boolean): UiNode {
        val bounds = if (allowSignedBounds) parseSignedBounds(map["bounds"]) else parseBounds(map["bounds"])
        val fullId = map["resource-id"] ?: ""
        val shortId = fullId.substringAfterLast("/").takeIf { it.isNotBlank() } ?: ""
        val cls = map["class"] ?: ""
        return UiNode(
            className = cls,
            text = map["text"] ?: "",
            description = map["content-desc"] ?: "",
            resourceId = shortId,
            fullResourceId = fullId,
            resourceIdExplicitlyEmpty = if (fullId.isEmpty()) null else false,
            textExplicitlyEmpty = if (map["text"].isNullOrEmpty()) null else false,
            descriptionExplicitlyEmpty = if (map["content-desc"].isNullOrEmpty()) null else false,
            bounds = bounds,
            index = map["index"]?.toIntOrNull() ?: 0,
            clickable = map["clickable"]?.toBoolean() ?: false,
            enabled = map["enabled"]?.toBoolean() ?: true,
            packageName = map["package"] ?: "",
            visible = map["visible-to-user"]?.toBoolean() ?: true,
            focusable = map["focusable"]?.toBoolean() ?: false,
            focused = map["focused"]?.toBoolean() ?: false,
            scrollable = map["scrollable"]?.toBoolean() ?: false,
            checkable = map["checkable"]?.toBoolean() ?: false,
            checked = map["checked"]?.toBoolean() ?: false,
            password = when (map["password"]) { "true" -> true; "false" -> false; else -> null }
        )
    }

    private fun parseSignedBounds(s: String?): Rect? {
        val match = s?.let { Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""").matchEntire(it) } ?: return null
        val values = (1..4).map { match.groupValues[it].toIntOrNull() ?: return null }
        if (values.any { it !in -1_000_000..1_000_000 } || values[2] <= values[0] || values[3] <= values[1] ||
            values[2].toLong() - values[0] > Int.MAX_VALUE || values[3].toLong() - values[1] > Int.MAX_VALUE) return null
        return Rect(values[0], values[1], values[2], values[3])
    }

    private fun parseBounds(s: String?): Rect? {
        if (s.isNullOrBlank()) return null
        val m = Regex("""\[(\d+),(\d+)\]\[(\d+),(\d+)\]""").find(s) ?: return null
        return Rect(
            m.groupValues[1].toInt(), m.groupValues[2].toInt(),
            m.groupValues[3].toInt(), m.groupValues[4].toInt()
        )
    }

    /** Convenience: parse XML + locate, returning the best node's center coordinates. */
    fun locateCenterInXml(xml: String, query: NodeQuery, flags: Int = DEFAULT_FLAGS): Pair<Int, Int>? {
        val root = parseXml(xml) ?: return null
        val node = locate(root, query, flags) ?: return null
        val b = node.bounds ?: return null
        if (b.centerX <= 0 || b.centerY <= 0) return null
        return b.centerX to b.centerY
    }
}
