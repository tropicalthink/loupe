package com.unixshells.devbrowser.inspector

import org.json.JSONArray
import org.json.JSONObject

class DomNode(
    val id: Int,
    val backendId: Int,
    val type: Int,
    val name: String,
    val localName: String,
    var value: String,
    val attributes: MutableList<Pair<String, String>>,
    var childCount: Int,
    var parent: DomNode?,
    val pseudoType: String?,
) {
    /** null until the children have been requested. */
    var children: MutableList<DomNode>? = null
    var expanded = false

    val isElement get() = type == 1
    val isText get() = type == 3
    val isComment get() = type == 8
    val isDoctype get() = type == 10
    val isDocument get() = type == 9
    val tag get() = localName.ifEmpty { name.lowercase() }
    fun attr(name: String) = attributes.firstOrNull { it.first == name }?.second

    /** Element children shown in the tree, skipping whitespace-only text. */
    fun visibleChildren(): List<DomNode> = children?.filter { !(it.isText && it.value.isBlank()) } ?: emptyList()

    /** Whether the only content is a short text node, shown inline as <p>text</p>. */
    val inlineText: String? get() {
        val kids = children ?: return null
        val vis = kids.filter { !(it.isText && it.value.isBlank()) }
        return if (vis.size == 1 && vis[0].isText && vis[0].value.length <= 80) vis[0].value.trim() else null
    }

    val hasExpandableChildren get() = inlineText == null && (childCount > 0 || !children.isNullOrEmpty())

    /** Short label like div#app.main used in breadcrumbs. */
    fun label(): String = when {
        pseudoType != null -> "::$pseudoType"
        isElement -> tag + (attr("id")?.let { "#$it" } ?: "") +
            (attr("class")?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }?.take(2)?.joinToString("") { ".$it" } ?: "")
        isText -> "#text"
        isDocument -> "#document"
        else -> name
    }
}

/** One line in the flattened Elements tree. */
data class DomRow(val node: DomNode, val depth: Int, val closing: Boolean)

/** The page's DOM as a lazily loaded tree, kept in sync with mutation events. */
class DomModel(private val session: InspectorSession) {
    private val nodes = HashMap<Int, DomNode>()
    var root: DomNode? = null
        private set
    var selected: DomNode? = null
        private set
    val changed = Signal()
    val selectionChanged = Signal()
    private var enabled = false
    private var pendingReveal: Int? = null
    private val readyCallbacks = mutableListOf<() -> Unit>()

    /** Runs [cb] once the document has been loaded. */
    fun whenReady(cb: () -> Unit) { if (root != null) cb() else readyCallbacks += cb }

    fun enable() {
        if (enabled) return
        enabled = true
        session.send("DOM.enable")
        session.send("Overlay.enable")
        session.send("CSS.enable")
        loadDocument()
    }

    fun onNavigated() { if (enabled) loadDocument() }

    private fun loadDocument() {
        session.send("DOM.getDocument", jsonOf("depth" to 2)) { r ->
            nodes.clear()
            val doc = r.result().obj("root") ?: return@send
            root = build(doc, null)
            // Expand <html> and <body> like DevTools does.
            root?.visibleChildren()?.firstOrNull { it.tag == "html" }?.let { html ->
                html.expanded = true
                html.visibleChildren().firstOrNull { it.tag == "body" }?.let { body ->
                    expand(body)
                    if (selected == null) select(body, highlight = false)
                }
            }
            changed.emit()
            val cbs = readyCallbacks.toList(); readyCallbacks.clear(); cbs.forEach { it() }
        }
    }

    private fun build(o: JSONObject, parent: DomNode?): DomNode {
        val attrs = mutableListOf<Pair<String, String>>()
        o.optJSONArray("attributes")?.let { a -> for (i in 0 until a.length() step 2) attrs += a.optString(i) to a.optString(i + 1) }
        val n = DomNode(o.optInt("nodeId"), o.optInt("backendNodeId"), o.optInt("nodeType"), o.optString("nodeName"),
            o.optString("localName"), o.optString("nodeValue"), attrs, o.optInt("childNodeCount", 0), parent,
            o.str("pseudoType"))
        nodes[n.id] = n
        val kids = mutableListOf<DomNode>()
        o.optJSONArray("pseudoElements")?.objects()?.filter { it.optString("pseudoType") == "before" }?.forEach { kids += build(it, n) }
        o.optJSONArray("children")?.let { c -> c.objects().forEach { kids += build(it, n) } }
        o.optJSONObject("contentDocument")?.let { kids += build(it, n) }
        o.optJSONArray("shadowRoots")?.objects()?.forEach { kids += build(it, n) }
        o.optJSONArray("pseudoElements")?.objects()?.filter { it.optString("pseudoType") == "after" }?.forEach { kids += build(it, n) }
        if (o.has("children") || kids.isNotEmpty()) n.children = kids
        if (n.childCount == 0 && kids.isNotEmpty()) n.childCount = kids.size
        return n
    }

    fun node(id: Int) = nodes[id]

    fun expand(n: DomNode) {
        n.expanded = true
        if (n.children == null && n.childCount > 0) {
            session.send("DOM.requestChildNodes", jsonOf("nodeId" to n.id, "depth" to 1))
        }
        changed.emit()
    }

    fun collapse(n: DomNode) { n.expanded = false; changed.emit() }

    /** The tree flattened into rows for a list, including closing tags of open elements. */
    fun rows(): List<DomRow> {
        val out = ArrayList<DomRow>()
        fun walk(n: DomNode, depth: Int) {
            out += DomRow(n, depth, false)
            if (n.expanded && n.hasExpandableChildren) {
                n.visibleChildren().forEach { walk(it, depth + 1) }
                if (n.isElement) out += DomRow(n, depth, true)
            }
        }
        root?.visibleChildren()?.forEach { walk(it, 0) }
        return out
    }

    fun select(n: DomNode?, highlight: Boolean = true) {
        selected = n
        if (n != null && highlight) highlight(n)
        selectionChanged.emit()
    }

    fun highlight(n: DomNode?) {
        if (n == null) { session.send("Overlay.hideHighlight"); return }
        session.send("Overlay.highlightNode", jsonOf("nodeId" to n.id, "highlightConfig" to highlightConfig()))
    }

    private fun highlightConfig() = jsonOf(
        "showInfo" to true, "showStyles" to true, "showExtensionLines" to false,
        "contentColor" to rgba(111, 168, 220, 0.66), "paddingColor" to rgba(147, 196, 125, 0.55),
        "borderColor" to rgba(255, 229, 153, 0.66), "marginColor" to rgba(246, 178, 107, 0.66))

    private fun rgba(r: Int, g: Int, b: Int, a: Double) = jsonOf("r" to r, "g" to g, "b" to b, "a" to a)

    /** Element picker: the next tap on the page selects that element. */
    fun startPicker() {
        enable()
        session.send("Overlay.setInspectMode", jsonOf("mode" to "searchForNode", "highlightConfig" to highlightConfig()))
    }

    fun stopPicker() = session.send("Overlay.setInspectMode", jsonOf("mode" to "none"))

    /** Selects the element at CSS pixel (x, y) in the viewport. */
    fun selectAt(x: Int, y: Int, cb: (Boolean) -> Unit) {
        enable()
        session.send("DOM.getNodeForLocation", jsonOf("x" to x, "y" to y, "includeUserAgentShadowDOM" to false,
            "ignorePointerEventsNone" to true)) { r ->
            val backend = r.result().optInt("backendNodeId", 0)
            if (backend == 0) cb(false) else { revealBackend(backend); cb(true) }
        }
    }

    /** Makes the node with [backendId] known to the tree, expands its ancestors and selects it. */
    fun revealBackend(backendId: Int) {
        session.send("DOM.pushNodesByBackendIdsToFrontend", jsonOf("backendNodeIds" to JSONArray().put(backendId))) { r ->
            val id = r.result().arr("nodeIds").optInt(0, 0)
            if (id != 0) reveal(id)
        }
    }

    /** Selects the element a page expression evaluates to (e.g. one found by elementFromPoint). */
    fun revealExpression(expression: String) {
        enable()
        whenReady {
            session.send("Runtime.evaluate", jsonOf("expression" to expression, "objectGroup" to "elements")) { r ->
                val oid = r.result().obj("result")?.str("objectId") ?: return@send
                session.send("DOM.requestNode", jsonOf("objectId" to oid)) { n ->
                    val id = n.result().optInt("nodeId", 0)
                    if (id != 0) reveal(id)
                }
            }
        }
    }

    fun reveal(nodeId: Int) {
        val n = nodes[nodeId]
        if (n == null) { pendingReveal = nodeId; return }
        var p = n.parent
        while (p != null) { p.expanded = true; p = p.parent }
        select(n)
        changed.emit()
    }

    fun onEvent(method: String, p: JSONObject) {
        when (method) {
            "DOM.documentUpdated" -> { if (enabled) loadDocument(); return }
            "DOM.setChildNodes" -> nodes[p.optInt("parentId")]?.let { parent ->
                parent.children = p.arr("nodes").objects().map { build(it, parent) }.toMutableList()
                parent.childCount = parent.children!!.size
            }
            "DOM.childNodeInserted" -> nodes[p.optInt("parentNodeId")]?.let { parent ->
                val kids = parent.children ?: run { parent.childCount++; null } ?: return@let
                val node = build(p.getJSONObject("node"), parent)
                val prev = p.optInt("previousNodeId", 0)
                val idx = if (prev == 0) 0 else kids.indexOfFirst { it.id == prev } + 1
                kids.add(idx.coerceIn(0, kids.size), node)
                parent.childCount = kids.size
            }
            "DOM.childNodeRemoved" -> nodes[p.optInt("parentNodeId")]?.let { parent ->
                val id = p.optInt("nodeId")
                parent.children?.removeAll { it.id == id }
                parent.childCount = parent.children?.size ?: (parent.childCount - 1).coerceAtLeast(0)
                nodes.remove(id)
                if (selected?.id == id) select(parent, highlight = false)
            }
            "DOM.childNodeCountUpdated" -> nodes[p.optInt("nodeId")]?.childCount = p.optInt("childNodeCount")
            "DOM.attributeModified" -> nodes[p.optInt("nodeId")]?.let { n ->
                val name = p.optString("name"); val v = p.optString("value")
                val i = n.attributes.indexOfFirst { it.first == name }
                if (i >= 0) n.attributes[i] = name to v else n.attributes += name to v
            }
            "DOM.attributeRemoved" -> nodes[p.optInt("nodeId")]?.attributes?.removeAll { it.first == p.optString("name") }
            "DOM.characterDataModified" -> nodes[p.optInt("nodeId")]?.value = p.optString("characterData")
            "Overlay.inspectNodeRequested" -> {
                revealBackend(p.optInt("backendNodeId"))
                stopPicker()
                return
            }
            "Overlay.inspectModeCanceled" -> return
            else -> return
        }
        pendingReveal?.let { id -> if (nodes.containsKey(id)) { pendingReveal = null; reveal(id) } }
        changed.emit()
    }

    // ── Edits ──

    fun setAttributes(n: DomNode, text: String, replacing: String? = null) {
        val params = jsonOf("nodeId" to n.id, "text" to text)
        if (replacing != null) params.put("name", replacing)
        session.send("DOM.setAttributesAsText", params)
    }

    fun removeAttribute(n: DomNode, name: String) = session.send("DOM.removeAttribute", jsonOf("nodeId" to n.id, "name" to name))

    fun outerHtml(n: DomNode, cb: (String?) -> Unit) =
        session.send("DOM.getOuterHTML", jsonOf("nodeId" to n.id)) { cb(it.result().str("outerHTML")) }

    fun setOuterHtml(n: DomNode, html: String) = session.send("DOM.setOuterHTML", jsonOf("nodeId" to n.id, "outerHTML" to html))

    fun setText(n: DomNode, value: String) = session.send("DOM.setNodeValue", jsonOf("nodeId" to n.id, "value" to value))

    fun remove(n: DomNode) = session.send("DOM.removeNode", jsonOf("nodeId" to n.id))

    fun scrollIntoView(n: DomNode) = session.send("DOM.scrollIntoViewIfNeeded", jsonOf("nodeId" to n.id))

    /** Runs a function on the element in the page, e.g. to build a CSS selector. */
    fun callOn(n: DomNode, fn: String, cb: (String?) -> Unit) {
        session.send("DOM.resolveNode", jsonOf("nodeId" to n.id, "objectGroup" to "elements")) { r ->
            val oid = r.result().obj("object")?.str("objectId") ?: return@send cb(null)
            session.send("Runtime.callFunctionOn", jsonOf("objectId" to oid, "functionDeclaration" to fn,
                "returnByValue" to true)) { cb(it.result().obj("result")?.optString("value")) }
        }
    }

    fun cssSelector(n: DomNode, cb: (String?) -> Unit) = callOn(n, """function(){
        var parts=[],el=this;
        while(el&&el.nodeType===1){
          if(el.id){parts.unshift('#'+CSS.escape(el.id));break}
          var s=el.localName,p=el.parentElement;
          if(p){var same=Array.prototype.filter.call(p.children,function(c){return c.localName===el.localName});
            if(same.length>1)s+=':nth-of-type('+(same.indexOf(el)+1)+')'}
          parts.unshift(s);el=p}
        return parts.join(' > ')}""", cb)

    /** Searches by text, CSS selector or XPath; [cb] gets matching nodes (revealed on demand). */
    fun search(query: String, cb: (List<Int>) -> Unit) {
        enable()
        session.send("DOM.performSearch", jsonOf("query" to query, "includeUserAgentShadowDOM" to false)) { r ->
            val sid = r.result().str("searchId") ?: return@send cb(emptyList())
            val count = r.result().optInt("resultCount")
            if (count == 0) { session.send("DOM.discardSearchResults", jsonOf("searchId" to sid)); return@send cb(emptyList()) }
            session.send("DOM.getSearchResults", jsonOf("searchId" to sid, "fromIndex" to 0, "toIndex" to minOf(count, 200))) { res ->
                session.send("DOM.discardSearchResults", jsonOf("searchId" to sid))
                cb(res.result().arr("nodeIds").let { a -> (0 until a.length()).map { a.optInt(it) } })
            }
        }
    }
}
