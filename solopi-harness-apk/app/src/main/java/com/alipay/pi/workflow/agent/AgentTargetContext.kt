package com.alipay.pi.workflow.agent

import com.google.gson.JsonObject

/** Platform node identity is retained privately; labels and caller-supplied IDs are never identities. */
internal interface AgentNodeIdentity : AutoCloseable {
    fun sameNode(other: AgentNodeIdentity): Boolean
    val packageName: String?
}

internal data class AgentBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val valid get() = left < right && top < bottom
    fun intersects(other: AgentBounds) = valid && other.valid && left < other.right && other.left < right && top < other.bottom && other.top < bottom
    fun contains(other: AgentBounds) = valid && other.valid && left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom
}

internal data class AgentWindowEvidence(
    val id: Int, val type: Int, val layer: Int, val active: Boolean, val focused: Boolean,
    val bounds: AgentBounds?, val packageName: String?
)

/** Owns every node handle; replacing a frame or terminating its session closes it once. */
internal class AgentTargetFrame(
    page: JsonObject,
    val signature: String,
    identities: Map<List<Int>, AgentNodeIdentity>,
    windows: List<AgentWindowEvidence>?
) : AutoCloseable {
    val page: JsonObject = page.deepCopy()
    val identities: Map<List<Int>, AgentNodeIdentity> = identities.mapKeys { it.key.toList() }
    val windows: List<AgentWindowEvidence>? = windows?.toList()
    private var closed = false
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        identities.values.forEach { runCatching { it.close() } }
    }
}

internal data class AgentTargetVerification(val accepted: Boolean, val reason: String, val freshNodeId: String? = null,
                                            val path: List<Int>? = null, val reusable: Boolean = false)

/** Compares device-owned node identities, local context and windows without fuzzy target lookup. */
internal object AgentTargetContext {
    fun verify(before: AgentTargetFrame, fresh: AgentTargetFrame, nodeId: String): AgentTargetVerification = try {
        verifyChecked(before, fresh, nodeId)
    } catch (_: Exception) { reject("context_unavailable") }

    private fun verifyChecked(before: AgentTargetFrame, fresh: AgentTargetFrame, nodeId: String): AgentTargetVerification {
        if (!before.page.get("complete").asBoolean || !fresh.page.get("complete").asBoolean) return reject("context_unavailable")
        val oldRoot = before.page.getAsJsonObject("root") ?: return reject("context_unavailable")
        val newRoot = fresh.page.getAsJsonObject("root") ?: return reject("context_unavailable")
        val oldNodes = flatten(oldRoot) ?: return reject("context_unavailable")
        val newNodes = flatten(newRoot) ?: return reject("context_unavailable")
        val old = oldNodes.singleOrNull { it.node.get("nodeId")?.asString == nodeId } ?: return reject("target_missing")
        val target = newNodes.singleOrNull { it.path == old.path } ?: return reject("target_missing")
        val oldIdentity = before.identities[old.path] ?: return reject("identity_unavailable")
        val newIdentity = fresh.identities[target.path] ?: return reject("identity_unavailable")
        val packageName = before.page.get("packageName")?.asString ?: return reject("identity_unavailable")
        if (packageName.isEmpty() || fresh.page.get("packageName")?.asString != packageName ||
            oldIdentity.packageName != packageName || newIdentity.packageName != packageName) return reject("target_package_mismatch")
        if (!oldIdentity.sameNode(newIdentity)) return reject("target_replaced")
        if (before.identities.values.count(oldIdentity::sameNode) != 1 || fresh.identities.values.count(newIdentity::sameNode) != 1) return reject("ambiguous_identity")
        if (!target.node.get("visible").asBoolean || !target.node.get("enabled").asBoolean ||
            !target.node.get("clickable").asBoolean || target.node.get("password").asBoolean || target.bounds?.valid != true) return reject("target_not_actionable")
        var fullPageRequired = false
        for (depth in 0..old.path.size) {
            val path = old.path.take(depth)
            val a = oldNodes.singleOrNull { it.path == path } ?: return reject("ancestor_changed")
            val b = newNodes.singleOrNull { it.path == path } ?: return reject("ancestor_changed")
            val aIdentity = before.identities[path] ?: return reject("identity_unavailable")
            val bIdentity = fresh.identities[path] ?: return reject("identity_unavailable")
            if (!aIdentity.sameNode(bIdentity) || aIdentity.packageName != packageName || bIdentity.packageName != packageName ||
                own(a.node) != own(b.node)) return reject("ancestor_changed")
            val name = a.node.get("className")?.takeUnless { it.isJsonNull }?.asString ?: return reject("ancestor_changed")
            if (a.node.get("scrollable").asBoolean || listOf("RecyclerView", "ListView", "GridView", "WebView").any(name::contains)) fullPageRequired = true
        }
        if (old.path.isEmpty() || semantic(old.node) != semantic(target.node)) return reject("target_changed")
        val parent = old.path.dropLast(1)
        if (semantic(oldNodes.single { it.path == parent }.node) != semantic(newNodes.single { it.path == parent }.node)) return reject("local_container_changed")
        // Code security: an identical-looking replacement inside the target container is still a changed context.
        val localPaths = oldNodes.filter { prefix(parent, it.path) }.map { it.path }
        if (localPaths != newNodes.filter { prefix(parent, it.path) }.map { it.path } ||
            localPaths.any { path ->
                val oldNode = before.identities[path]; val newNode = fresh.identities[path]
                oldNode == null || newNode == null || !oldNode.sameNode(newNode) ||
                    oldNode.packageName != packageName || newNode.packageName != packageName
            }) return reject("local_container_changed")
        if (fullPageRequired) return if (before.signature == fresh.signature)
            AgentTargetVerification(true, "unsupported_reusable_context", target.node.get("nodeId").asString, target.path, false)
        else reject("stale_observation")
        if (!sameSafeWindows(before, fresh, target.bounds!!)) return reject("window_context_changed_or_unknown")
        val oldOverlap = overlaps(oldNodes, old)
        if (oldOverlap != overlaps(newNodes, target) || oldOverlap.any { (path, _) ->
                val a = before.identities[path]; val b = fresh.identities[path]
                a == null || b == null || !a.sameNode(b)
            }) return reject("overlapping_context_changed")
        if (newNodes.any { it.path != target.path && !prefix(it.path, target.path) && !prefix(target.path, it.path) &&
                it.bounds?.intersects(target.bounds) == true && it.node.get("visible").asBoolean &&
                (it.node.get("clickable").asBoolean || it.node.get("editable").asBoolean) }) return reject("target_occluded")
        return AgentTargetVerification(true, "target_and_context_unchanged", target.node.get("nodeId").asString, target.path, true)
    }

    private data class Entry(val path: List<Int>, val node: JsonObject, val bounds: AgentBounds?)
    private fun flatten(root: JsonObject): List<Entry>? {
        val out = ArrayList<Entry>()
        fun visit(node: JsonObject, path: List<Int>): Boolean {
            if (path.size > 40 || out.size >= 750) return false
            val b = node.getAsJsonObject("bounds")
            val bounds = b?.let { AgentBounds(it.get("left").asInt, it.get("top").asInt, it.get("right").asInt, it.get("bottom").asInt) }
            out.add(Entry(path, node, bounds))
            val children = node.getAsJsonArray("children") ?: return false
            children.forEachIndexed { index, child -> if (!child.isJsonObject || !visit(child.asJsonObject, path + index)) return false }
            return true
        }
        return if (visit(root, emptyList())) out else null
    }

    private fun sameSafeWindows(before: AgentTargetFrame, fresh: AgentTargetFrame, target: AgentBounds): Boolean {
        val a = before.windows ?: return false; val b = fresh.windows ?: return false
        if (a.isEmpty() || a.sortedBy { it.id } != b.sortedBy { it.id } || a.map { it.id }.toSet().size != a.size) return false
        val windowId = before.page.get("windowId").asInt
        if (windowId != fresh.page.get("windowId").asInt) return false
        val app = b.singleOrNull { it.id == windowId && it.type == 1 && it.active && it.focused } ?: return false
        if (b.count { it.type == 1 } != 1 || app.packageName != before.page.get("packageName").asString || app.bounds?.contains(target) != true) return false
        return b.all { window ->
            window.bounds?.valid == true && !window.packageName.isNullOrEmpty() &&
                (window.id == windowId || (window.type == 3 && !window.active && !window.focused && !window.bounds.intersects(target)))
        }
    }

    private fun overlaps(entries: List<Entry>, target: Entry): List<Pair<List<Int>, JsonObject>> = entries.filter {
        it.bounds?.intersects(requireNotNull(target.bounds)) == true && !prefix(it.path, target.path) && !prefix(target.path, it.path)
    }.map { it.path to own(it.node) }
    private fun prefix(a: List<Int>, b: List<Int>) = a.size <= b.size && b.take(a.size) == a
    private fun own(node: JsonObject) = JsonObject().apply {
        node.entrySet().forEach { (key, value) -> if (key != "nodeId" && key != "children") add(key, value.deepCopy()) }
    }
    private fun semantic(node: JsonObject): JsonObject = own(node).apply {
        add("children", com.google.gson.JsonArray().apply { node.getAsJsonArray("children").forEach { add(semantic(it.asJsonObject)) } })
    }
    private fun reject(reason: String) = AgentTargetVerification(false, reason)
}
