package com.unixshells.devbrowser.inspector.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Paint
import android.text.SpannableStringBuilder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.CssProp
import com.unixshells.devbrowser.inspector.CssRule
import com.unixshells.devbrowser.inspector.DomNode
import com.unixshells.devbrowser.inspector.DomRow
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.jsonOf
import com.unixshells.devbrowser.ui.*
import org.json.JSONArray

private data class RuleHead(val rule: CssRule)
private data class PropLine(val rule: CssRule, val prop: CssProp)
private data class AddLine(val rule: CssRule)
private data class InheritHead(val label: String)

class ElementsPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private var lastSelectedId = -1
    private var searchHits: List<Int> = emptyList()
    private var searchIndex = 0
    private var styleTab = 0
    private var styleFilter = ""
    private var computedFilter = ""
    private var forced = mutableSetOf<String>()
    private var tapX = 0f

    // ── DOM tree ──
    private val treeAdapter = Rows(create = { _, _ -> domRowView() }, bind = { v, item, _ -> bindDomRow(v as TextView, item as DomRow) })
    private val tree = ctx.recycler(treeAdapter)
    private val treeThrottle = Throttle(tree) { renderTree() }
    private val searchCount = ctx.text("", 11.5f, Pal.MUTED)
    private val crumbs = ctx.hbox()
    private val crumbScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false; addView(crumbs); setPadding(dp(6), 0, dp(6), 0); clipToPadding = false
        setBackgroundColor(Pal.SURFACE)
    }

    // ── Styles ──
    private val styleAdapter = Rows(
        create = { _, kind -> when (kind) { 0 -> ruleHeadView(); 1 -> propView(); else -> ctx.text("", 12f, Pal.FAINT, mono = true).apply {
            layoutParams = RecyclerView.LayoutParams(lp()) } } },
        bind = { v, item, _ ->
            when (item) {
                is RuleHead -> bindRuleHead(v as LinearLayout, item.rule)
                is PropLine -> bindProp(v as LinearLayout, item.rule, item.prop)
                is AddLine -> (v as TextView).apply {
                    text = "+ add property"; setPadding(dp(34), dp(4), dp(12), dp(8)); background = rowBg()
                    setOnClickListener { addProperty(item.rule) }
                }
                is InheritHead -> (v as TextView).apply {
                    text = item.label; setPadding(dp(12), dp(12), dp(12), dp(4)); background = null; setOnClickListener(null)
                    setTextColor(Pal.FAINT)
                }
            }
        },
        kind = { when (it) { is RuleHead -> 0; is PropLine -> 1; else -> 2 } },
    )
    private val styles = ctx.recycler(styleAdapter)
    private val computedAdapter = Rows(create = { _, _ -> computedView() }, bind = { v, item, _ ->
        @Suppress("UNCHECKED_CAST") bindComputed(v as LinearLayout, item as Pair<String, String>) })
    private val computed = ctx.recycler(computedAdapter).apply { hairlines() }
    private val boxView = BoxModelView(ctx)
    private val layoutFacts = ctx.vbox { setPadding(0, dp(4), 0, dp(12)) }
    private val forceRow = ctx.hbox()
    private val styleThrottle = Throttle(styles) { renderStyles() }

    private val styleBody = FrameLayout(ctx)
    private val stylesTab = ctx.vbox {
        addView(ctx.hbox {
            setPadding(dp(8), dp(6), dp(8), dp(4))
            addView(ctx.field("Filter styles") { styleFilter = it.lowercase(); renderStyles() }, lp(0, WRAP, 1f))
            addView(ctx.pill(":hov") { forceRow.visibility = if (forceRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
                .apply { (layoutParams as LinearLayout.LayoutParams).marginStart = dp(6) })
        })
        addView(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false; addView(forceRow); setPadding(dp(8), 0, dp(8), dp(4)); clipToPadding = false
        }, lp())
        addView(styles, lp(MATCH, 0, 1f))
    }
    private val computedTab = ctx.vbox {
        addView(ctx.field("Filter properties") { computedFilter = it.lowercase(); renderStyles() }, lp().apply { setMargins(dp(8), dp(6), dp(8), dp(6)) })
        addView(computed, lp(MATCH, 0, 1f))
    }
    private val layoutTab = ScrollView(ctx).apply {
        addView(ctx.vbox { setPadding(0, dp(8), 0, 0); addView(boxView); addView(layoutFacts) })
    }
    private val stylePane = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(ctx.divider())
        addView(crumbScroll, lp(MATCH, dp(30)))
        addView(ctx.divider())
        addView(Segmented(ctx, listOf("Styles", "Computed", "Layout")) { styleTab = it; showStyleTab() }, lp().apply { topMargin = dp(6) })
        addView(styleBody, lp(MATCH, 0, 1f))
    }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(ctx.hbox {
            setPadding(dp(8), dp(6), dp(2), dp(6))
            addView(ctx.field("Find by text, selector or XPath").apply {
                setOnEditorActionListener { v, _, _ -> search(v.text.toString()); true }
            }, lp(0, WRAP, 1f))
            addView(searchCount, lp(WRAP).apply { marginStart = dp(6) })
            addView(ctx.icon(R.drawable.ic_expand, "Next match") { stepSearch(1) })
        })
        addView(ctx.divider())
        addView(tree, lp(MATCH, 0, 1.1f))
        addView(stylePane, lp(MATCH, 0, 1f))
    }

    init {
        listOf(":hover", ":active", ":focus", ":focus-visible", ":focus-within", ":visited").forEach { st ->
            forceRow.addView(ctx.pill(st) { toggleForced(st) }.apply { tag = st })
        }
        forceRow.visibility = View.GONE
        showStyleTab()
    }

    override fun onBind() { lastSelectedId = -1; searchHits = emptyList(); searchCount.text = ""; forced.clear() }

    override fun onAttach(s: InspectorSession) {
        s.dom.enable()
        listen(s.dom.changed) { treeThrottle.request() }
        listen(s.dom.selectionChanged) { onSelection(); treeThrottle.request() }
        listen(s.css.changed) { styleThrottle.request() }
        onSelection()
    }

    override fun onDetach(s: InspectorSession) { s.dom.highlight(null) }

    override fun render() { renderTree(); renderStyles() }

    private fun showStyleTab() {
        styleBody.removeAllViews()
        styleBody.addView(when (styleTab) { 0 -> stylesTab; 1 -> computedTab; else -> layoutTab })
        renderStyles()
    }

    private fun onSelection() {
        val s = session ?: return
        val n = s.dom.selected
        s.css.load(n)
        if (n != null) s.send("DOM.setInspectedNode", jsonOf("nodeId" to n.id))
        forced.clear(); updateForceRow()
        renderCrumbs(n)
    }

    // ── Tree ──

    private fun renderTree() {
        val s = session ?: return treeAdapter.submit(emptyList())
        val rows = s.dom.rows()
        treeAdapter.submit(rows)
        val sel = s.dom.selected
        if (sel != null && sel.id != lastSelectedId) {
            lastSelectedId = sel.id
            val idx = rows.indexOfFirst { it.node === sel && !it.closing }
            if (idx >= 0) (tree.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(idx, tree.height / 3)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun domRowView(): View = ctx.text("", 12f, Pal.TEXT, mono = true, lines = 2).apply {
        layoutParams = RecyclerView.LayoutParams(lp())
        setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_DOWN) tapX = e.x; false }
    }

    private fun bindDomRow(v: TextView, row: DomRow) {
        val n = row.node
        val indent = v.dp(8 + row.depth * 12)
        v.setPadding(indent, v.dp(4), v.dp(10), v.dp(4))
        val selected = n === session?.dom?.selected && !row.closing
        v.background = rowBg(selected)
        val b = SpannableStringBuilder()
        val canExpand = !row.closing && n.hasExpandableChildren
        b.colored(if (canExpand) (if (n.expanded) "▾ " else "▸ ") else "  ", Pal.FAINT)
        when {
            row.closing -> b.colored("</${n.tag}>", Pal.TAG)
            n.pseudoType != null -> b.colored("::${n.pseudoType}", Pal.KEYWORD)
            n.isElement -> {
                b.colored("<${n.tag}", Pal.TAG)
                n.attributes.forEach { (k, value) ->
                    b.append(' ').colored(k, Pal.ATTR)
                    if (value.isNotEmpty()) b.colored("=", Pal.FAINT).colored("\"" + value.take(160) + "\"", Pal.ATTR_VALUE)
                }
                b.colored(">", Pal.TAG)
                val inline = n.inlineText
                when {
                    inline != null -> b.colored(inline, Pal.TEXT).colored("</${n.tag}>", Pal.TAG)
                    canExpand && !n.expanded -> b.colored("…", Pal.FAINT).colored("</${n.tag}>", Pal.TAG)
                    !canExpand && n.tag !in VOID -> b.colored("</${n.tag}>", Pal.TAG)
                }
            }
            n.isText -> b.colored("\"" + n.value.trim().take(300) + "\"", Pal.TEXT)
            n.isComment -> b.colored("<!-- " + n.value.trim().take(200) + " -->", Pal.COMMENT)
            n.isDoctype -> b.colored("<!DOCTYPE ${n.name.lowercase()}>", Pal.FAINT)
            n.type == 11 -> b.colored("#shadow-root", Pal.FAINT)
            n.isDocument -> b.colored("#document", Pal.FAINT)
            else -> b.colored(n.name, Pal.FAINT)
        }
        if (selected) b.colored("  == $0", Pal.FAINT)
        v.text = b
        v.setOnClickListener {
            val dom = session?.dom ?: return@setOnClickListener
            val onArrow = tapX < indent + v.dp(18)
            if (canExpand && (onArrow || n === dom.selected)) { if (n.expanded) dom.collapse(n) else dom.expand(n) }
            if (!onArrow || !canExpand) { lastSelectedId = n.id; dom.select(n) }
        }
        v.setOnLongClickListener { lastSelectedId = n.id; session?.dom?.select(n); nodeActions(n); true }
    }

    private fun renderCrumbs(sel: DomNode?) {
        crumbs.removeAllViews()
        val path = generateSequence(sel) { it.parent }.filter { it.isElement }.toList().reversed()
        path.forEachIndexed { i, n ->
            if (i > 0) crumbs.addView(ctx.text("›", 12f, Pal.FAINT).apply { setPadding(dp(2), 0, dp(2), 0) })
            crumbs.addView(ctx.text(n.label(), 11.5f, if (n === sel) Pal.ACCENT else Pal.MUTED, mono = true).apply {
                setPadding(dp(6), dp(7), dp(6), dp(7)); background = ripple(null, dp(10).toFloat())
                setOnClickListener { lastSelectedId = -1; session?.dom?.reveal(n.id) }
            })
        }
        crumbScroll.post { crumbScroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun search(q: String) {
        val dom = session?.dom ?: return
        if (q.isBlank()) { searchHits = emptyList(); searchCount.text = ""; return }
        dom.search(q) { ids ->
            searchHits = ids; searchIndex = 0
            if (ids.isEmpty()) searchCount.text = "0" else stepSearch(0)
        }
    }

    private fun stepSearch(delta: Int) {
        if (searchHits.isEmpty()) return
        searchIndex = (searchIndex + delta + searchHits.size) % searchHits.size
        searchCount.text = "${searchIndex + 1}/${searchHits.size}"
        lastSelectedId = -1
        session?.dom?.reveal(searchHits[searchIndex])
    }

    private fun nodeActions(n: DomNode) {
        val dom = session?.dom ?: return
        val acts = mutableListOf<SheetAction>()
        if (n.isElement) {
            acts += SheetAction("Edit as HTML") {
                dom.outerHtml(n) { html -> ctx.form("Edit as HTML", listOf(Triple("HTML", html ?: "", true))) { v -> dom.setOuterHtml(n, v[0]) } }
            }
            acts += SheetAction("Add attribute") {
                ctx.form("Add attribute", listOf(Triple("Name", "", false), Triple("Value", "", false))) { v ->
                    if (v[0].isNotBlank()) dom.setAttributes(n, "${v[0].trim()}=${org.json.JSONObject.quote(v[1])}")
                }
            }
            if (n.attributes.isNotEmpty()) acts += SheetAction("Edit attributes…") {
                ctx.actions(n.label(), n.attributes.map { (k, value) ->
                    SheetAction("$k=\"${value.take(60)}\"") {
                        ctx.form("Edit attribute", listOf(Triple("Name", k, false), Triple("Value", value, false)),
                            extra = SheetAction("Remove", destructive = true) { dom.removeAttribute(n, k) }) { v ->
                            if (v[0].isBlank()) dom.removeAttribute(n, k)
                            else dom.setAttributes(n, "${v[0].trim()}=${org.json.JSONObject.quote(v[1])}", replacing = k)
                        }
                    }
                })
            }
            acts += SheetAction("Copy selector") { dom.cssSelector(n) { it?.let { s -> ctx.copyText(s, "Selector copied") } } }
            acts += SheetAction("Copy JS path") { dom.cssSelector(n) { it?.let { s -> ctx.copyText("document.querySelector(${org.json.JSONObject.quote(s)})", "JS path copied") } } }
            acts += SheetAction("Copy outerHTML") { dom.outerHtml(n) { it?.let { h -> ctx.copyText(h, "HTML copied") } } }
            acts += SheetAction("Scroll into view") { dom.scrollIntoView(n) }
            acts += SheetAction("Use in console as $0") { host.showPanel("console") }
        }
        if (n.isText) acts += SheetAction("Edit text") {
            ctx.form("Edit text", listOf(Triple("Text", n.value, true))) { v -> dom.setText(n, v[0]) }
        }
        acts += SheetAction("Delete node", destructive = true) { dom.remove(n) }
        ctx.actions(n.label(), acts)
    }

    // ── Styles ──

    private fun renderStyles() {
        val css = session?.css
        if (css == null || session?.dom?.selected?.isElement != true) {
            styleAdapter.submit(emptyList()); computedAdapter.submit(emptyList()); boxView.box = null; return
        }
        when (styleTab) {
            0 -> {
                val out = ArrayList<Any>()
                var inherited: DomNode? = null
                for (rule in css.rules) {
                    val props = rule.props.filter {
                        styleFilter.isEmpty() || it.name.lowercase().contains(styleFilter) || it.value.lowercase().contains(styleFilter)
                    }
                    if (styleFilter.isNotEmpty() && props.isEmpty() && !rule.selector.lowercase().contains(styleFilter)) continue
                    if (rule.inheritedFrom != null && rule.inheritedFrom !== inherited) {
                        inherited = rule.inheritedFrom
                        out += InheritHead("Inherited from ${rule.inheritedFrom.label()}")
                    }
                    out += RuleHead(rule)
                    props.forEach { out += PropLine(rule, it) }
                    if (rule.editable && rule.inheritedFrom == null) out += AddLine(rule)
                }
                styleAdapter.submit(out)
            }
            1 -> computedAdapter.submit(css.computed.filter {
                computedFilter.isEmpty() || it.first.contains(computedFilter) || it.second.lowercase().contains(computedFilter)
            })
            2 -> {
                boxView.box = css.box
                layoutFacts.removeAllViews()
                val want = listOf("display", "position", "box-sizing", "width", "height", "top", "left", "z-index", "float",
                    "flex-direction", "justify-content", "align-items", "gap", "grid-template-columns", "overflow",
                    "font-size", "font-family", "line-height", "color", "background-color", "opacity")
                val map = css.computed.toMap()
                want.forEach { k -> map[k]?.takeIf { it != "normal" && it != "none" && it != "auto" || k in listOf("display", "position") }?.let { v ->
                    layoutFacts.addView(computedView().also { bindComputed(it, k to v) })
                } }
            }
        }
    }

    private fun ruleHeadView(): View = ctx.hbox(Gravity.TOP) {
        layoutParams = RecyclerView.LayoutParams(lp())
        setPadding(dp(12), dp(10), dp(12), dp(3))
        addView(ctx.text("", 12f, Pal.TEXT, mono = true).apply { tag = "sel" }, lp(0, WRAP, 1f))
        addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "src"; gravity = Gravity.END }, lp(WRAP).apply { marginStart = dp(8) })
    }

    private fun bindRuleHead(v: LinearLayout, rule: CssRule) {
        v.findViewWithTag<TextView>("sel").text = SpannableStringBuilder()
            .colored(rule.selector, if (rule.origin == "user-agent") Pal.MUTED else Pal.TAG).colored(" {", Pal.FAINT)
        v.findViewWithTag<TextView>("src").text = rule.source
        v.setOnLongClickListener {
            ctx.copyText(rule.selector + " {\n" + rule.props.joinToString("\n") { "  ${it.name}: ${it.value};" } + "\n}", "Rule copied"); true
        }
    }

    private fun propView(): View = ctx.hbox(Gravity.TOP) {
        layoutParams = RecyclerView.LayoutParams(lp())
        setPadding(dp(8), dp(2), dp(12), dp(2))
        background = rowBg()
        addView(ctx.text("", 12f, Pal.ACCENT).apply { tag = "dot"; gravity = Gravity.CENTER }, lp(dp(26), dp(20)))
        addView(ctx.text("", 12f, Pal.PROP, mono = true).apply { tag = "name" }, lp(WRAP))
        addView(View(ctx).apply { tag = "swatch" }, lp(dp(11), dp(11)).apply { setMargins(dp(2), dp(4), dp(5), 0) })
        addView(ctx.text("", 12f, Pal.TEXT, mono = true).apply { tag = "value"; maxLines = 4 }, lp(0, WRAP, 1f))
    }

    private fun bindProp(v: LinearLayout, rule: CssRule, p: CssProp) {
        val dot = v.findViewWithTag<TextView>("dot")
        val name = v.findViewWithTag<TextView>("name")
        val value = v.findViewWithTag<TextView>("value")
        val swatch = v.findViewWithTag<View>("swatch")
        val dim = p.disabled || p.overridden
        dot.text = if (!rule.editable) "" else if (p.disabled) "○" else "●"
        dot.setTextColor(if (p.disabled) Pal.FAINT else Pal.ACCENT)
        dot.setOnClickListener(if (rule.editable) ({ _: View -> session?.css?.toggle(rule, p); Unit }) else null)
        name.text = p.name + ": "
        name.setTextColor(if (dim) Pal.FAINT else if (!p.parsedOk) Pal.WARN else Pal.PROP)
        value.text = p.value + (if (p.important) " !important" else "") + ";"
        value.setTextColor(if (dim) Pal.FAINT else Pal.TEXT)
        listOf(name, value).forEach {
            it.paintFlags = if (p.overridden || p.disabled) it.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                            else it.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
        }
        val color = cssColor(p.value)
        swatch.visibility = if (color != null) View.VISIBLE else View.GONE
        if (color != null) swatch.background = rounded(color, ctx.dp(2).toFloat(), 0x66FFFFFF, 1)
        v.setOnClickListener {
            if (!rule.editable) { ctx.toast("This rule can't be edited"); return@setOnClickListener }
            ctx.form("Edit ${rule.selector.take(40)}", listOf(Triple("Property", p.name, false),
                Triple("Value", p.value + if (p.important) " !important" else "", false)),
                extra = SheetAction("Delete", destructive = true) { session?.css?.edit(rule, p, "", "") }) { vals ->
                session?.css?.edit(rule, p, vals[0].trim(), vals[1])
            }
        }
    }

    private fun addProperty(rule: CssRule) {
        ctx.form("Add to ${rule.selector.take(40)}", listOf(Triple("Property", "", false), Triple("Value", "", false))) { v ->
            if (v[0].isNotBlank()) session?.css?.edit(rule, null, v[0].trim(), v[1])
        }
    }

    private fun computedView(): LinearLayout = ctx.hbox(Gravity.TOP) {
        layoutParams = RecyclerView.LayoutParams(lp())
        setPadding(dp(12), dp(4), dp(12), dp(4))
        background = rowBg()
        addView(ctx.text("", 12f, Pal.PROP, mono = true).apply { tag = "k" }, lp(0, WRAP, 1f))
        addView(View(ctx).apply { tag = "swatch" }, lp(dp(11), dp(11)).apply { setMargins(dp(6), dp(3), dp(5), 0) })
        addView(ctx.text("", 12f, Pal.TEXT, mono = true).apply { tag = "v"; maxLines = 3 }, lp(0, WRAP, 1.2f))
    }

    private fun bindComputed(v: LinearLayout, kv: Pair<String, String>) {
        v.findViewWithTag<TextView>("k").text = kv.first
        v.findViewWithTag<TextView>("v").text = kv.second
        val color = cssColor(kv.second)
        v.findViewWithTag<View>("swatch").apply {
            visibility = if (color != null) View.VISIBLE else View.INVISIBLE
            if (color != null) background = rounded(color, dp(2).toFloat(), 0x66FFFFFF, 1)
        }
        v.setOnClickListener { ctx.copyText("${kv.first}: ${kv.second};", "Copied") }
    }

    private fun toggleForced(state: String) {
        val s = session ?: return
        val n = s.dom.selected ?: return
        if (!forced.remove(state)) forced += state
        s.send("CSS.forcePseudoState", jsonOf("nodeId" to n.id, "forcedPseudoClasses" to JSONArray(forced.map { it.removePrefix(":") }))) {
            s.css.reload()
        }
        updateForceRow()
    }

    private fun updateForceRow() {
        for (i in 0 until forceRow.childCount) {
            val pill = forceRow.getChildAt(i) as TextView
            val on = pill.tag in forced
            pill.setTextColor(if (on) Pal.ACCENT else Pal.MUTED)
            pill.background = ripple(rounded(if (on) Pal.ACCENT_BG else Pal.SURFACE2, ctx.dp(14).toFloat()), ctx.dp(14).toFloat())
        }
    }

    companion object {
        private val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")
    }
}

