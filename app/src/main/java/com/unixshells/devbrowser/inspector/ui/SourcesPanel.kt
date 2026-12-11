package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.text.SpannableStringBuilder
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.Breakpoint
import com.unixshells.devbrowser.inspector.Frame
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.Pretty
import com.unixshells.devbrowser.inspector.PrettyPrinter
import com.unixshells.devbrowser.inspector.Scope
import com.unixshells.devbrowser.inspector.SourceFile
import com.unixshells.devbrowser.ui.*

private data class ScopeHead(val key: String, val scope: Scope)
private data class FrameRow(val index: Int, val frame: Frame)
private data class BpRow(val bp: Breakpoint)

class SourcesPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private var file: SourceFile? = null
    private var raw: String = ""
    private var pretty: Pretty? = null
    private var prettyOn = false
    private var pendingLine = -1
    private var drawerTab = 0
    private val tree: ObjTree = ObjTree { renderDrawer() }

    private val code = CodeView(ctx).apply { onGutterTap = { toggleBreakpoint(it) } }
    private val fileName = ctx.text("Open a file", 13.5f, Pal.TEXT, bold = true, lines = 1)
    private val filePath = ctx.text("", 11f, Pal.FAINT, lines = 1).apply { ellipsize = android.text.TextUtils.TruncateAt.START }
    private val prettyBtn = ctx.icon(R.drawable.ic_braces, "Pretty print") { togglePretty() }
    private val pauseBtn = ctx.icon(R.drawable.ic_pause, "Pause script execution") { session?.debugger?.pause() }
    private val empty = ctx.emptyState("Pick a script to read it, set breakpoints and step through it.", "Browse files") { pickFile() }
    private val pausedReason = ctx.text("", 12.5f, Pal.WARN, bold = true)
    private val pausedBar = ctx.hbox {
        setBackgroundColor(Pal.WARN_BG)
        setPadding(dp(12), 0, dp(4), 0)
        addView(pausedReason, lp(0, WRAP, 1f))
        addView(ctx.icon(R.drawable.ic_play, "Resume", tint = Pal.WARN) { session?.debugger?.resume() })
        addView(ctx.icon(R.drawable.ic_step_over, "Step over", tint = Pal.TEXT) { session?.debugger?.stepOver() })
        addView(ctx.icon(R.drawable.ic_step_into, "Step into", tint = Pal.TEXT) { session?.debugger?.stepInto() })
        addView(ctx.icon(R.drawable.ic_step_out, "Step out", tint = Pal.TEXT) { session?.debugger?.stepOut() })
        visibility = View.GONE
    }

    private val drawerAdapter = Rows(
        create = { _, kind -> if (kind == 1) ctx.treeRowView() else ctx.hbox {
            layoutParams = RecyclerView.LayoutParams(lp()); setPadding(dp(12), dp(7), dp(12), dp(7)); background = rowBg()
            addView(ctx.text("", 12.5f, Pal.TEXT, mono = true, lines = 1).apply { tag = "a" }, lp(0, WRAP, 1f))
            addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "b" }, lp(WRAP).apply { marginStart = dp(8) })
        } },
        bind = { v, item, _ -> bindDrawer(v, item) },
        kind = { if (it is TreeRow) 1 else 0 },
    )
    private val drawerTabs = Segmented(ctx, listOf("Scope", "Call stack", "Breakpoints")) { drawerTab = it; renderDrawer() }
    private val drawer = ctx.vbox {
        setBackgroundColor(Pal.SURFACE)
        addView(ctx.divider())
        addView(drawerTabs, lp().apply { setMargins(0, dp(6), 0, dp(4)) })
        addView(ctx.recycler(drawerAdapter), lp(MATCH, 0, 1f))
        visibility = View.GONE
    }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(ctx.hbox {
            setPadding(dp(4), dp(4), dp(2), dp(4))
            addView(ctx.hbox {
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = ripple(rounded(Pal.SURFACE2, dp(10).toFloat()), dp(10).toFloat())
                addView(ctx.vbox { addView(fileName); addView(filePath) }, lp(0, WRAP, 1f))
                addView(ctx.icon(R.drawable.ic_expand, "Browse files", size = 24))
                setOnClickListener { pickFile() }
            }, lp(0, WRAP, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
            addView(prettyBtn)
            addView(pauseBtn)
            addView(ctx.icon(R.drawable.ic_more, "Debugger options") { options() })
        })
        addView(pausedBar, lp(MATCH, dp(44)))
        addView(ctx.divider())
        addView(FrameLayout(ctx).apply {
            addView(code)
            addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
        }, lp(MATCH, 0, 1.4f))
        addView(drawer, lp(MATCH, 0, 1f))
    }

    override fun onBind() {
        file = null; raw = ""; pretty = null; tree.clear(); tree.session = session
        code.setText("", Lang.PLAIN); code.current = -1; code.markers = emptySet()
        fileName.text = "Open a file"; filePath.text = ""; empty.visibility = View.VISIBLE
    }

    override fun onAttach(s: InspectorSession) {
        s.debugger.enable()
        listen(s.debugger.changed) { refreshMarkers(); if (drawerTab == 2) renderDrawer() }
        listen(s.debugger.pauseChanged) { onPause() }
        onPause()
    }

    override fun render() { refreshMarkers(); renderDrawer() }

    /** Opens [url] at [line] (0-based), e.g. from a console or stack link. */
    fun openUrl(url: String, line: Int) {
        val dbg = session?.debugger ?: return
        dbg.enable()
        val f = dbg.files[url] ?: dbg.files.values.firstOrNull { it.url.substringBefore('?') == url.substringBefore('?') }
        if (f == null) {
            // Scripts arrive just after Debugger.enable; try once more shortly.
            view.postDelayed({
                val again = session?.debugger?.files?.get(url)
                if (again != null) open(again, line) else ctx.toast("${url.substringAfterLast('/')} isn't a loaded script")
            }, 400)
            return
        }
        open(f, line)
    }

    private fun open(f: SourceFile, line: Int = -1, column: Int = 0, current: Boolean = false) {
        val dbg = session?.debugger ?: return
        val same = file?.url == f.url
        file = f
        fileName.text = f.name
        filePath.text = f.url.substringAfter("://")
        empty.visibility = View.GONE
        val show = {
            val display = displayLine(line, column)
            code.current = if (current) display else -1
            refreshMarkers()
            if (line >= 0) code.post { code.scrollToLine(display) }
        }
        if (same && raw.isNotEmpty()) { show(); return }
        raw = ""
        code.setText("Loading…", Lang.PLAIN)
        dbg.source(f) { text ->
            if (file !== f) return@source
            raw = text ?: "// Source unavailable"
            prettyOn = PrettyPrinter.looksMinified(raw)
            applyText()
            show()
        }
    }

    private fun lang() = Highlight.langFor(file?.url ?: "").let { if (it == Lang.PLAIN) Lang.JS else it }

    private fun applyText() {
        pretty = if (prettyOn) PrettyPrinter.format(raw) else null
        code.setText(pretty?.lines?.joinToString("\n") ?: raw, lang())
        prettyBtn.tint(if (prettyOn) Pal.ACCENT else Pal.MUTED)
    }

    private fun togglePretty() {
        if (raw.isEmpty()) return
        prettyOn = !prettyOn
        applyText()
        refreshMarkers()
        onPause()
    }

    private fun displayLine(line: Int, column: Int) = pretty?.lineFor(line, column) ?: line

    private fun refreshMarkers() {
        val f = file ?: return
        val bps = session?.debugger?.breakpoints?.filter { it.file.url == f.url } ?: emptyList()
        code.markers = bps.map { displayLine(it.line, it.column ?: 0) }.toSet()
    }

    private fun toggleBreakpoint(display: Int) {
        val f = file ?: return
        val dbg = session?.debugger ?: return
        val p = pretty
        if (p != null) {
            val (l, c) = p.originOf(display)
            dbg.toggleBreakpoint(f, l, c)
        } else dbg.toggleBreakpoint(f, display)
        view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun onPause() {
        val dbg = session?.debugger ?: return
        pausedBar.visibility = if (dbg.paused) View.VISIBLE else View.GONE
        drawer.visibility = if (dbg.paused || drawerTab == 2 && dbg.breakpoints.isNotEmpty()) View.VISIBLE else View.GONE
        pauseBtn.visibility = if (dbg.paused) View.GONE else View.VISIBLE
        if (!dbg.paused) { code.current = -1; tree.clear(); renderDrawer(); return }
        pausedReason.text = when (dbg.pauseReason) {
            "exception", "promiseRejection" -> "Paused on exception"
            "other" -> "Paused"
            "debugCommand" -> "Paused"
            else -> "Paused on " + dbg.pauseReason.ifEmpty { "breakpoint" }.replace("_", " ")
        }.let { if (dbg.breakpoints.isNotEmpty() && dbg.pauseReason == "other") "Paused on breakpoint" else it }
        val frame = dbg.selectedFrame ?: return
        tree.clear()
        frame.scopes.firstOrNull()?.let { tree.toggle("f${dbg.selectedFrameIndex}s0", it.obj) }
        if (drawerTab == 2) { drawerTab = 0; drawerTabs.select(0) }
        dbg.locate(frame)?.let { (f, line, col) -> open(f, line, col, current = true) }
            ?: ctx.toast("Paused in ${frame.url.substringAfterLast('/').ifEmpty { "an anonymous script" }}")
        renderDrawer()
    }

    private fun renderDrawer() {
        val dbg = session?.debugger ?: return drawerAdapter.submit(emptyList())
        val out = ArrayList<Any>()
        when (drawerTab) {
            0 -> dbg.selectedFrame?.let { f ->
                f.scopes.forEachIndexed { i, sc ->
                    val key = "f${dbg.selectedFrameIndex}s$i"
                    out += ScopeHead(key, sc)
                    tree.emit(out, key, 1)
                }
            }
            1 -> dbg.frames.forEachIndexed { i, f -> out += FrameRow(i, f) }
            2 -> dbg.breakpoints.forEach { out += BpRow(it) }
        }
        drawerAdapter.submit(out)
    }

    private fun bindDrawer(v: View, item: Any) {
        if (item is TreeRow) { bindTreeRow(v as TextView, item, tree.isOpen(item.key)) { tree.toggle(item.key, item.prop?.value) }; return }
        val a = v.findViewWithTag<TextView>("a")
        val b = v.findViewWithTag<TextView>("b")
        v.setOnLongClickListener(null)
        when (item) {
            is ScopeHead -> {
                val open = tree.isOpen(item.key)
                a.text = SpannableStringBuilder().colored(if (open) "▾ " else "▸ ", Pal.FAINT)
                    .colored(item.scope.type.replaceFirstChar { it.uppercase() }, Pal.TEXT)
                b.text = item.scope.name ?: ""
                v.background = rowBg()
                v.setOnClickListener { tree.toggle(item.key, item.scope.obj) }
            }
            is FrameRow -> {
                val sel = item.index == session?.debugger?.selectedFrameIndex
                a.text = SpannableStringBuilder().colored(if (sel) "➜ " else "   ", Pal.WARN).colored(item.frame.functionName, Pal.TEXT)
                b.text = item.frame.url.substringBefore('?').substringAfterLast('/') + ":" + (item.frame.line + 1)
                v.background = rowBg(sel)
                v.setOnClickListener { session?.debugger?.selectFrame(item.index) }
            }
            is BpRow -> {
                a.text = SpannableStringBuilder().colored("● ", if (item.bp.resolved) Pal.ACCENT else Pal.FAINT).colored(item.bp.file.name + ":" + (item.bp.line + 1), Pal.TEXT)
                b.text = "hold to remove"
                v.background = rowBg()
                v.setOnClickListener { open(item.bp.file, item.bp.line, item.bp.column ?: 0) }
                v.setOnLongClickListener { session?.debugger?.removeBreakpoint(item.bp); true }
            }
        }
    }

    private fun pickFile() {
        val dbg = session?.debugger ?: return ctx.toast("Not connected to the page")
        dbg.enable()
        lateinit var dialog: com.google.android.material.bottomsheet.BottomSheetDialog
        val files = dbg.files.values.sortedWith(compareBy<SourceFile>({ !it.isOriginal }, { it.url.substringAfter("://").substringBefore('/') }, { it.folder }, { it.name }))
        val rows = Rows(create = { _, _ -> ctx.vbox {
            layoutParams = RecyclerView.LayoutParams(lp()); setPadding(dp(20), dp(9), dp(20), dp(9)); background = rowBg()
            addView(ctx.hbox {
                addView(ctx.text("", 14f, Pal.TEXT, lines = 1).apply { tag = "n" }, lp(0, WRAP, 1f))
                addView(ctx.text("", 10f, Pal.ACCENT, bold = true).apply { tag = "m" })
            })
            addView(ctx.text("", 11.5f, Pal.FAINT, lines = 1).apply { tag = "p"; ellipsize = android.text.TextUtils.TruncateAt.START })
        } }, bind = { v, item, _ ->
            val f = item as SourceFile
            v.findViewWithTag<TextView>("n").text = f.name
            v.findViewWithTag<TextView>("m").text = if (f.isOriginal) "SOURCE MAP" else ""
            v.findViewWithTag<TextView>("p").text = f.folder
            v.setOnClickListener { dialog.dismiss(); open(f, 0) }
        })
        rows.submit(files)
        val box = ctx.vbox {
            addView(ctx.field("Search ${files.size} files") { q ->
                val ql = q.lowercase()
                rows.submit(files.filter { ql.isEmpty() || it.url.lowercase().contains(ql) })
            }, lp().apply { setMargins(dp(16), dp(4), dp(16), dp(8)) })
            if (files.isEmpty()) addView(ctx.emptyState("No scripts yet. Reload the page if it already ran."))
            addView(ctx.recycler(rows), lp(MATCH, 0, 1f))
        }
        dialog = ctx.sheet(box, fullHeight = true)
    }

    private fun options() {
        val dbg = session?.debugger ?: return
        val pe = dbg.pauseOnExceptions
        fun mark(s: String) = if (pe == s) "✓ " else ""
        ctx.actions("Debugger", listOfNotNull(
            SheetAction("${mark("none")}Don't pause on exceptions") { dbg.setPauseOnExceptions("none") },
            SheetAction("${mark("uncaught")}Pause on uncaught exceptions") { dbg.setPauseOnExceptions("uncaught") },
            SheetAction("${mark("all")}Pause on all exceptions") { dbg.setPauseOnExceptions("all") },
            SheetAction(if (dbg.breakpointsActive) "Deactivate breakpoints" else "Activate breakpoints") { dbg.setBreakpointsActive(!dbg.breakpointsActive) },
            if (dbg.breakpoints.isNotEmpty()) SheetAction("Show breakpoints (${dbg.breakpoints.size})") {
                drawerTab = 2; drawerTabs.select(2); drawer.visibility = View.VISIBLE; renderDrawer()
            } else null,
            if (dbg.breakpoints.isNotEmpty()) SheetAction("Remove all breakpoints", destructive = true) { dbg.breakpoints.toList().forEach { dbg.removeBreakpoint(it) } } else null,
            file?.let { f -> SheetAction("Copy file URL") { ctx.copyText(f.url, "URL copied") } },
            file?.let { f -> SheetAction("Copy source") { ctx.copyText(raw, "Source copied") } },
        ))
    }
}

