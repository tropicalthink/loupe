package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.CallFrameRef
import com.unixshells.devbrowser.inspector.ConsoleMsg
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.Level
import com.unixshells.devbrowser.inspector.MsgKind
import com.unixshells.devbrowser.inspector.jsonOf
import com.unixshells.devbrowser.ui.*
import org.json.JSONArray

private data class StackRow(val msgId: Long, val frame: CallFrameRef, val depth: Int)

class ConsolePanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private val prefs = ctx.getSharedPreferences("devbrowser_settings", Context.MODE_PRIVATE)
    private var level = 0 // All, Errors, Warnings, Logs
    private var query = ""
    private val openStacks = HashSet<Long>()
    private var tempVar = 1
    private val tree: ObjTree = ObjTree { throttle.request() }
    private val history: MutableList<String> = prefs.getString("console_history", "[]")!!.let { s ->
        JSONArray(s).let { a -> (0 until a.length()).map { a.optString(it) }.toMutableList() }
    }

    private val adapter = Rows(
        create = { _, kind -> if (kind == 0) msgView() else ctx.treeRowView() },
        bind = { v, item, _ ->
            when (item) {
                is ConsoleMsg -> bindMsg(v as LinearLayout, item)
                is TreeRow -> bindTreeRow(v as TextView, item, tree.isOpen(item.key)) { tree.toggle(item.key, item.prop?.value) }
                is StackRow -> bindStack(v as TextView, item)
            }
        },
        kind = { if (it is ConsoleMsg) 0 else 1 },
    )
    private val list = ctx.recycler(adapter).apply { hairlines() }
    private val throttle: Throttle = Throttle(list) { render() }

    private val levels = Segmented(ctx, listOf("All", "Errors", "Warnings", "Logs")) { level = it; render() }
    private val filter = ctx.field("Filter messages") { query = it.lowercase(); render() }.apply { visibility = View.GONE }
    private val suggestRow = ctx.hbox()
    private val suggestions = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        addView(suggestRow)
        visibility = View.GONE
        setPadding(dp(8), dp(4), dp(8), 0); clipToPadding = false
    }
    private var completionBase: String? = null
    private var completionNames: List<String> = emptyList()

    private val input: EditText = EditText(ctx).apply {
        hint = "Run JavaScript"
        textSize = 13f; typeface = Pal.MONO
        setTextColor(Pal.TEXT); setHintTextColor(Pal.FAINT)
        background = null
        setPadding(dp(4), dp(10), dp(4), dp(10))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setHorizontallyScrolling(false)
        maxLines = 6
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setOnEditorActionListener { _, action, ev ->
            if (action == EditorInfo.IME_ACTION_SEND || (ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_DOWN)) { run(); true } else false
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { removeCallbacks(completeTask); postDelayed(completeTask, 90) }
        })
    }
    private val completeTask = Runnable { complete() }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(ctx.hbox {
            setPadding(0, dp(4), dp(4), dp(4))
            addView(levels, lp(0, WRAP, 1f))
            addView(ctx.icon(R.drawable.ic_search, "Filter") {
                filter.visibility = if (filter.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (filter.visibility == View.VISIBLE) filter.requestFocus() else { filter.setText(""); }
            })
            addView(ctx.icon(R.drawable.ic_block, "Clear console") { session?.console?.clear(); tree.clear(); openStacks.clear() })
            addView(ctx.icon(R.drawable.ic_more, "Console options") { options() })
        })
        addView(filter, lp().apply { setMargins(dp(10), 0, dp(10), dp(6)) })
        addView(ctx.divider())
        addView(list, lp(MATCH, 0, 1f))
        addView(ctx.divider())
        addView(suggestions, lp())
        addView(ctx.hbox {
            setPadding(dp(10), 0, dp(4), 0)
            setBackgroundColor(Pal.SURFACE)
            addView(ctx.text("›", 18f, Pal.ACCENT, bold = true), lp(WRAP))
            addView(input, lp(0, WRAP, 1f))
            addView(ctx.icon(R.drawable.ic_history, "History") { showHistory() })
            addView(ctx.icon(R.drawable.ic_send, "Run", tint = Pal.ACCENT) { run() })
        })
    }

    override fun onBind() { tree.clear(); openStacks.clear(); tree.session = session; completionBase = null }
    override fun onAttach(s: InspectorSession) { listen(s.console.changed) { throttle.request() } }

    private fun levelOk(m: ConsoleMsg) = when (level) {
        1 -> m.level == Level.ERROR
        2 -> m.level == Level.WARN
        3 -> m.level != Level.ERROR && m.level != Level.WARN
        else -> true
    }

    private fun stackFirst(m: ConsoleMsg) = m.stack.isNotEmpty() && (m.kind == MsgKind.EXCEPTION || m.level == Level.ERROR)

    override fun render() {
        val s = session
        if (s == null) { adapter.submit(emptyList()); return }
        val stick = list.atBottom() || adapter.itemCount == 0
        val out = ArrayList<Any>()
        for (m in s.console.messages) {
            if (!levelOk(m)) continue
            if (query.isNotEmpty() && !m.text.lowercase().contains(query) && m.url?.lowercase()?.contains(query) != true) continue
            out += m
            if (stackFirst(m)) {
                if (m.id in openStacks) m.stack.forEach { out += StackRow(m.id, it, m.depth + 1) }
            } else tree.emit(out, "m${m.id}", m.depth + 1)
        }
        adapter.submit(out)
        val e = s.console.errorCount; val w = s.console.warningCount
        levels.setLabels(listOf("All", if (e > 0) "Errors $e" else "Errors", if (w > 0) "Warnings $w" else "Warnings", "Logs"))
        if (stick && out.isNotEmpty()) list.scrollToPosition(out.size - 1)
    }

    private fun msgView(): View = ctx.hbox(Gravity.TOP) {
        layoutParams = RecyclerView.LayoutParams(lp())
        setPadding(dp(8), dp(6), dp(10), dp(6))
        addView(ctx.text("", 12f, Pal.MUTED, bold = true, mono = true).apply {
            gravity = Gravity.CENTER_HORIZONTAL; tag = "icon"
        }, lp(dp(18), WRAP).apply { marginEnd = dp(4) })
        addView(ctx.vbox {
            addView(ctx.text("", 12f, Pal.TEXT, mono = true).apply { tag = "text"; maxLines = 40; setTextIsSelectable(false) })
            addView(ctx.text("", 11f, Pal.FAINT).apply {
                tag = "src"; gravity = Gravity.END; setPadding(0, dp(3), 0, 0)
            }, lp())
        }, lp(0, WRAP, 1f))
        addView(ctx.text("", 10.5f, Pal.BG, bold = true).apply {
            tag = "count"; gravity = Gravity.CENTER; minWidth = dp(18)
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = rounded(Pal.MUTED, dp(9).toFloat())
        }, lp(WRAP).apply { marginStart = dp(6) })
    }

    private fun bindMsg(v: LinearLayout, m: ConsoleMsg) {
        val icon = v.findViewWithTag<TextView>("icon")
        val text = v.findViewWithTag<TextView>("text")
        val src = v.findViewWithTag<TextView>("src")
        val count = v.findViewWithTag<TextView>("count")
        v.setPadding(v.dp(8 + m.depth * 14), v.dp(6), v.dp(10), v.dp(6))
        val color = when {
            m.level == Level.ERROR -> Pal.ERROR
            m.level == Level.WARN -> Pal.WARN
            m.level == Level.VERBOSE -> Pal.MUTED
            m.kind == MsgKind.RESULT -> valueColor(m.args.firstOrNull())
            else -> Pal.TEXT
        }
        v.background = ripple(android.graphics.drawable.ColorDrawable(when (m.level) {
            Level.ERROR -> Pal.ERROR_BG; Level.WARN -> Pal.WARN_BG; else -> 0 }))
        val open = if (stackFirst(m)) m.id in openStacks else tree.isOpen("m${m.id}")
        val expandable = stackFirst(m) || m.args.any { it.expandable }
        icon.text = when {
            m.kind == MsgKind.COMMAND -> "›"
            m.kind == MsgKind.RESULT && m.level != Level.ERROR -> "‹"
            expandable -> if (open) "▾" else "▸"
            m.level == Level.ERROR -> "✕"
            m.level == Level.WARN -> "!"
            m.level == Level.INFO -> "i"
            else -> ""
        }
        icon.setTextColor(when (m.kind) { MsgKind.COMMAND -> Pal.ACCENT; MsgKind.RESULT -> Pal.FAINT; else -> color })
        text.setTextColor(color)
        text.text = if (m.kind == MsgKind.COMMAND) m.text else m.text.ifEmpty { " " }
        val url = m.url
        if (url != null && url.isNotEmpty() && m.kind != MsgKind.RESULT) {
            src.visibility = View.VISIBLE
            src.text = url.substringBefore('?').substringAfterLast('/').ifEmpty { url } + ":" + (m.line + 1)
            src.setOnClickListener { host.openSource(url, m.line) }
        } else { src.visibility = View.GONE; src.setOnClickListener(null) }
        count.visibility = if (m.repeat > 1) View.VISIBLE else View.GONE
        count.text = m.repeat.toString()
        v.setOnClickListener {
            if (stackFirst(m)) { if (!openStacks.remove(m.id)) openStacks += m.id; render() }
            else m.args.firstOrNull { it.expandable }?.let { tree.toggle("m${m.id}", it) }
            if (m.kind == MsgKind.COMMAND) { input.setText(m.text); input.setSelection(input.text.length) }
        }
        v.setOnLongClickListener { msgActions(m); true }
    }

    private fun bindStack(v: TextView, r: StackRow) {
        v.setPadding(v.dp(36 + r.depth * 8), v.dp(2), v.dp(12), v.dp(2))
        val f = r.frame
        val b = SpannableStringBuilder()
            .colored("at ", Pal.FAINT).colored(f.functionName.ifEmpty { "(anonymous)" }, Pal.ERROR)
            .colored("  " + f.url.substringBefore('?').substringAfterLast('/') + ":" + (f.line + 1), Pal.ACCENT)
        v.text = b
        v.setOnClickListener { if (f.url.isNotEmpty()) host.openSource(f.url, f.line) }
    }

    private fun msgActions(m: ConsoleMsg) {
        val acts = mutableListOf(SheetAction("Copy message") { ctx.copyText(m.text, "Message copied") })
        if (m.stack.isNotEmpty()) acts += SheetAction("Copy stack trace") {
            ctx.copyText(m.text + "\n" + m.stack.joinToString("\n") { "    at ${it.functionName.ifEmpty { "(anonymous)" }} (${it.url}:${it.line + 1}:${it.column + 1})" }, "Stack copied")
        }
        m.args.firstOrNull { it.objectId != null }?.let { obj ->
            acts += SheetAction("Store as global variable") {
                val name = "temp${tempVar++}"
                session?.send("Runtime.callFunctionOn", jsonOf("objectId" to obj.objectId,
                    "functionDeclaration" to "function(n){globalThis[n]=this}", "arguments" to JSONArray().put(jsonOf("value" to name)))) {
                    session?.console?.execute(name)
                }
            }
        }
        m.url?.takeIf { it.isNotEmpty() }?.let { u -> acts += SheetAction("Open ${u.substringAfterLast('/')}:${m.line + 1}") { host.openSource(u, m.line) } }
        if (m.kind == MsgKind.COMMAND) acts += SheetAction("Run again") { session?.console?.execute(m.text) }
        ctx.actions(m.text.take(120), acts)
    }

    private fun options() {
        val s = session ?: return
        ctx.actions(null, listOf(
            SheetAction(if (s.console.preserveLog) "✓ Preserve log on navigation" else "Preserve log on navigation") {
                s.console.preserveLog = !s.console.preserveLog
            },
            SheetAction("Copy all messages") { ctx.copyText(s.console.messages.joinToString("\n") { it.text }, "Console copied") },
            SheetAction("Clear history") { history.clear(); saveHistory() },
        ))
    }

    private fun run() {
        val code = input.text.toString().trim()
        if (code.isEmpty()) return
        val s = session ?: return ctx.toast("Not connected to the page")
        history.remove(code); history.add(0, code)
        while (history.size > 50) history.removeAt(history.size - 1)
        saveHistory()
        s.console.execute(code)
        input.setText("")
        suggestions.visibility = View.GONE
        list.post { list.scrollToPosition(adapter.itemCount - 1) }
    }

    private fun saveHistory() = prefs.edit().putString("console_history", JSONArray(history).toString()).apply()

    private fun showHistory() {
        if (history.isEmpty()) return ctx.toast("No history yet")
        ctx.actions("History", history.take(20).map { h -> SheetAction(h.take(100)) { input.setText(h); input.setSelection(h.length) } })
    }

    /** Suggests property names for the expression being typed. */
    private fun complete() {
        val s = session ?: return
        val text = input.text.toString()
        val cursor = input.selectionStart.coerceIn(0, text.length)
        var start = cursor
        while (start > 0 && (text[start - 1].isLetterOrDigit() || text[start - 1] in "_$.")) start--
        val token = text.substring(start, cursor)
        val base = if (token.contains('.')) token.substringBeforeLast('.') else ""
        val partial = token.substringAfterLast('.')
        if ((base.isEmpty() && partial.isEmpty()) || token.firstOrNull()?.isDigit() == true || (base.isEmpty() && token.endsWith("."))) {
            suggestions.visibility = View.GONE; return
        }
        val show = { names: List<String> ->
            val p = partial.lowercase()
            val matches = names.asSequence().filter { it != partial && it.lowercase().startsWith(p) && !it.contains(' ') }
                .distinct().sortedWith(compareBy({ !it.startsWith(partial) }, { it.startsWith("_") }, { it.length }, { it }))
                .take(40).toList()
            suggestRow.removeAllViews()
            matches.forEach { name ->
                suggestRow.addView(ctx.text(name, 12f, Pal.TEXT, mono = true).apply {
                    setPadding(dp(10), dp(5), dp(10), dp(5))
                    background = ripple(rounded(Pal.SURFACE2, dp(12).toFloat()), dp(12).toFloat())
                    setOnClickListener {
                        val cur = input.selectionStart.coerceIn(0, input.text.length)
                        val from = (cur - partial.length).coerceAtLeast(0)
                        input.text.replace(from, cur, name)
                    }
                }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = ctx.dp(6) })
            }
            suggestions.visibility = if (matches.isEmpty()) View.GONE else View.VISIBLE
            suggestions.scrollTo(0, 0)
        }
        if (base == completionBase) show(completionNames)
        else s.completions(base) { names ->
            completionBase = base; completionNames = names
            if (input.text.toString() == text) show(names)
        }
    }
}
