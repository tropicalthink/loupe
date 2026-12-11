package com.unixshells.devbrowser.inspector

import org.json.JSONArray
import org.json.JSONObject

data class CssProp(
    val name: String,
    val value: String,
    val important: Boolean,
    val disabled: Boolean,
    val text: String?,
    val implicit: Boolean,
    val parsedOk: Boolean,
    var overridden: Boolean = false,
)

class CssRule(
    val selector: String,
    val origin: String,
    val styleSheetId: String?,
    val range: JSONObject?,
    val props: List<CssProp>,
    val source: String,
    val inheritedFrom: DomNode?,
    val isInline: Boolean,
) {
    val editable get() = styleSheetId != null && range != null && origin != "user-agent"
}

class BoxModel(val width: Double, val height: Double, val margin: Sides, val border: Sides, val padding: Sides)
data class Sides(val top: Double, val right: Double, val bottom: Double, val left: Double)

/** Styles of the selected element: matched rules, computed values and box model. */
class CssModel(private val session: InspectorSession) {
    private val sheets = HashMap<String, Pair<String, Int>>() // id -> (url, startLine)
    var rules: List<CssRule> = emptyList()
        private set
    var computed: List<Pair<String, String>> = emptyList()
        private set
    var box: BoxModel? = null
        private set
    val changed = Signal()
    private var node: DomNode? = null

    fun onEvent(method: String, p: JSONObject) {
        when (method) {
            "CSS.styleSheetAdded" -> p.obj("header")?.let {
                sheets[it.optString("styleSheetId")] = it.optString("sourceURL") to it.optInt("startLine")
            }
            "CSS.styleSheetRemoved" -> sheets.remove(p.optString("styleSheetId"))
        }
    }

    fun load(n: DomNode?) {
        node = n
        if (n == null || !n.isElement) { rules = emptyList(); computed = emptyList(); box = null; changed.emit(); return }
        session.send("CSS.getMatchedStylesForNode", jsonOf("nodeId" to n.id)) { r ->
            if (node !== n) return@send
            val res = r.result()
            val out = mutableListOf<CssRule>()
            res.obj("inlineStyle")?.let { out += styleRule("element.style", "inline", it, null, true) }
            res.arr("matchedCSSRules").objects().reversed().forEach { out += matchRule(it.obj("rule") ?: return@forEach, null) }
            res.obj("attributesStyle")?.let { s ->
                if (s.arr("cssProperties").length() > 0) out += styleRule(n.tag + "[attributes style]", "regular", s, null, false)
            }
            var ancestor = n.parent
            res.arr("inherited").objects().forEach { inh ->
                while (ancestor != null && ancestor?.isElement != true) ancestor = ancestor?.parent
                val from = ancestor
                inh.obj("inlineStyle")?.let { s ->
                    val inheritedProps = s.arr("cssProperties").objects().filter { isInherited(it.optString("name")) }
                    if (inheritedProps.isNotEmpty()) out += styleRule("style attribute", "inline", s, from, true)
                }
                inh.arr("matchedCSSRules").objects().reversed().forEach { m ->
                    val rule = matchRule(m.obj("rule") ?: return@forEach, from)
                    if (rule.props.any { isInherited(it.name) }) out += rule
                }
                ancestor = ancestor?.parent
            }
            markOverridden(out)
            rules = out
            changed.emit()
        }
        session.send("CSS.getComputedStyleForNode", jsonOf("nodeId" to n.id)) { r ->
            if (node !== n) return@send
            computed = r.result().arr("computedStyle").objects().map { it.optString("name") to it.optString("value") }
                .sortedBy { it.first.trimStart('-') }
            changed.emit()
        }
        session.send("DOM.getBoxModel", jsonOf("nodeId" to n.id)) { r ->
            if (node !== n) return@send
            box = r.result().obj("model")?.let { m ->
                fun q(k: String) = m.optJSONArray(k) ?: JSONArray()
                val c = q("content"); val pd = q("padding"); val b = q("border"); val mg = q("margin")
                fun sides(outer: JSONArray, inner: JSONArray) = Sides(
                    inner.optDouble(1) - outer.optDouble(1), outer.optDouble(2) - inner.optDouble(2),
                    outer.optDouble(5) - inner.optDouble(5), inner.optDouble(0) - outer.optDouble(0))
                BoxModel(m.optDouble("width"), m.optDouble("height"), sides(mg, b), sides(b, pd), sides(pd, c))
            }
            changed.emit()
        }
    }

    fun reload() = load(node)

    private fun matchRule(rule: JSONObject, inheritedFrom: DomNode?): CssRule {
        val style = rule.obj("style") ?: JSONObject()
        val selector = rule.obj("selectorList")?.optString("text") ?: ""
        return styleRule(selector, rule.optString("origin"), style, inheritedFrom, false, rule.optString("origin"))
    }

    private fun styleRule(selector: String, origin: String, style: JSONObject, inheritedFrom: DomNode?,
                          inline: Boolean, ruleOrigin: String = origin): CssRule {
        val sheetId = style.str("styleSheetId")
        val range = style.obj("range")
        // Declarations written in the source carry a range; implicit longhands don't. Editing
        // rewrites the whole block, so only show (and write back) what's really there.
        val all = style.arr("cssProperties").objects()
        val anyRanged = all.any { it.has("range") }
        val props = all
            .filter { if (anyRanged) it.has("range") else !it.optBoolean("implicit") }
            .filter { inheritedFrom == null || isInherited(it.optString("name")) }
            .map {
                CssProp(it.optString("name"), it.optString("value"), it.optBoolean("important"),
                    it.optBoolean("disabled"), it.str("text"), it.optBoolean("implicit"), it.optBoolean("parsedOk", true))
            }
        val source = when {
            inline -> ""
            ruleOrigin == "user-agent" -> "user agent stylesheet"
            sheetId != null -> sheets[sheetId]?.let { (url, start) ->
                val line = (range?.optInt("startLine") ?: 0) + 1
                (url.substringAfterLast('/').ifEmpty { "<style>" }) + ":" + line
            } ?: ""
            else -> ""
        }
        return CssRule(selector, ruleOrigin, sheetId, range, props, source, inheritedFrom, inline)
    }

    /** Strikes through declarations overridden by a more specific rule, like DevTools. */
    private fun markOverridden(rules: List<CssRule>) {
        val seen = HashMap<String, Boolean>() // name -> important seen
        for (rule in rules) {
            for (p in rule.props) {
                if (p.disabled || !p.parsedOk) continue
                val prev = seen[p.name]
                if (prev == null) seen[p.name] = p.important
                else if (p.important && !prev) seen[p.name] = true
                else p.overridden = true
            }
        }
    }

    /** Rewrites a rule's declarations; used to toggle, edit, add and delete properties. */
    fun setProps(rule: CssRule, props: List<CssProp>) {
        if (!rule.editable) return
        val text = props.joinToString(" ") { p ->
            val decl = "${p.name}: ${p.value}${if (p.important) " !important" else ""};"
            if (p.disabled) "/* $decl */" else decl
        }
        session.send("CSS.setStyleTexts", jsonOf("edits" to JSONArray().put(jsonOf(
            "styleSheetId" to rule.styleSheetId, "range" to rule.range, "text" to text)))) { r ->
            if (r.cdpError() != null) changed.emit()
            reload()
        }
    }

    fun toggle(rule: CssRule, prop: CssProp) = setProps(rule, rule.props.map { if (it === prop) it.copy(disabled = !it.disabled) else it })

    fun edit(rule: CssRule, prop: CssProp?, name: String, value: String) {
        val important = value.trim().endsWith("!important")
        val v = value.trim().removeSuffix("!important").trim()
        val list = rule.props.toMutableList()
        if (prop == null) list += CssProp(name, v, important, false, null, false, true)
        else {
            val i = list.indexOf(prop)
            if (name.isBlank()) list.removeAt(i) else list[i] = prop.copy(name = name, value = v, important = important, disabled = false)
        }
        setProps(rule, list)
    }

    companion object {
        private val INHERITED = setOf("color", "cursor", "direction", "font", "font-family", "font-size", "font-style",
            "font-variant", "font-weight", "font-stretch", "letter-spacing", "line-height", "list-style",
            "list-style-image", "list-style-position", "list-style-type", "quotes", "text-align", "text-indent",
            "text-transform", "text-shadow", "visibility", "white-space", "word-spacing", "word-break",
            "overflow-wrap", "tab-size", "hyphens", "caret-color", "color-scheme", "-webkit-font-smoothing",
            "text-rendering", "font-feature-settings", "font-variation-settings", "pointer-events", "fill",
            "stroke", "text-decoration-color", "accent-color")
        fun isInherited(name: String) = name in INHERITED || name.startsWith("--")
    }
}
