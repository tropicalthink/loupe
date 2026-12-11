package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.inspector.ClassStat
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.ui.*

private class MemHead(val title: String)
private class MemFact(val label: String, val value: String, val color: Int = Pal.TEXT)
private class MemAction(val label: String, val run: () -> Unit)
private class MemNote(val text: String, val color: Int = Pal.FAINT)
private class ClassRow(val c: ClassStat, val deltaSize: Long?, val deltaCount: Int)

/** JS heap usage and heap snapshots grouped by constructor, with growth since the last snapshot. */
class MemoryPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private var query = ""
    private var byGrowth = false

    private val adapter = Rows(
        create = { _, kind -> rowView(kind) },
        bind = { v, item, _ -> bind(v as LinearLayout, item) },
        kind = { when (it) { is MemHead -> 0; is MemFact -> 1; is MemAction -> 2; is ClassRow -> 3; else -> 4 } },
    )
    private val list = ctx.recycler(adapter)
    private val throttle = Throttle(list) { render() }
    private val filter = ctx.field("Filter classes") { query = it.lowercase(); render() }
    private val sort = Segmented(ctx, listOf("By size", "By growth")) { byGrowth = it == 1; render() }
    private val filterBar = ctx.vbox {
        addView(ctx.hbox { setPadding(dp(8), dp(4), dp(8), dp(6)); addView(filter, lp(0, WRAP, 1f)) })
        addView(sort, lp().apply { bottomMargin = dp(6) })
        visibility = View.GONE
    }
    private val tick = object : Runnable {
        override fun run() {
            session?.let { it.memory.refreshUsage(); it.performance.sample() }
            list.postDelayed(this, 2000)
        }
    }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(filterBar)
        addView(ctx.divider())
        addView(list, lp(MATCH, 0, 1f))
    }

    override fun onAttach(s: InspectorSession) {
        listen(s.memory.changed) { throttle.request() }
        listen(s.performance.changed) { throttle.request() }
        list.removeCallbacks(tick)
        tick.run()
    }

    override fun onDetach(s: InspectorSession) { list.removeCallbacks(tick) }

    override fun render() {
        val s = session ?: return adapter.submit(emptyList())
        val m = s.memory
        val items = mutableListOf<Any>()
        items += MemHead("Now")
        items += MemFact("JS heap", if (m.totalSize > 0) bytes(m.usedSize) + " of " + bytes(m.totalSize) else "reading…")
        s.performance.samples.lastOrNull()?.let {
            items += MemFact("DOM nodes", "%,.0f".format(it.nodes))
            items += MemFact("Event listeners", "%,.0f".format(it.listeners))
        }
        if (m.taking) {
            items += MemNote("Taking a heap snapshot… " + "%.0f%%".format(m.progress * 100), Pal.ACCENT)
        } else {
            items += MemAction(if (m.snapshot == null) "Take heap snapshot" else "Take another snapshot") { session?.memory?.takeSnapshot() }
            items += MemAction("Collect garbage") { session?.memory?.collectGarbage { ctx.toast("Garbage collected") } }
        }
        m.error?.let { items += MemNote(it, Pal.ERROR) }
        val snap = m.snapshot
        val prev = m.previous
        filterBar.visibility = if (snap != null) View.VISIBLE else View.GONE
        sort.visibility = if (prev != null) View.VISIBLE else View.GONE
        if (snap == null) {
            if (!m.taking) items += MemNote("A snapshot lists every object on the JS heap by constructor. Take two to see what grew in between; the page pauses while one is taken.")
        } else {
            val growth = prev?.let { snap.totalSize - it.totalSize }
            items += MemHead("Snapshot · ${bytes(snap.totalSize)} in ${"%,d".format(snap.nodeCount)} objects" +
                (growth?.let { " · " + signed(it) } ?: ""))
            if (snap.detachedNodes > 0) items += MemFact("Detached DOM nodes", "%,d".format(snap.detachedNodes), Pal.WARN)
            val before = prev?.classes?.associateBy { it.name }
            var rows = snap.classes.filter { query.isEmpty() || it.name.lowercase().contains(query) }.map { c ->
                val old = before?.get(c.name)
                ClassRow(c, before?.let { c.size - (old?.size ?: 0) }, c.count - (old?.count ?: 0))
            }
            if (byGrowth && before != null) rows = rows.sortedByDescending { it.deltaSize ?: 0 }
            items.addAll(rows.take(300))
            if (rows.isEmpty()) items += MemNote("No class matches the filter.")
        }
        adapter.submit(items)
    }

    private fun signed(n: Long) = (if (n >= 0) "+" else "-") + bytes(Math.abs(n))

    private fun rowView(kind: Int): View = when (kind) {
        0 -> ctx.hbox {
            setPadding(dp(16), dp(14), dp(16), dp(6))
            addView(ctx.text("", 11f, Pal.FAINT, bold = true).apply { tag = "title" })
        }
        1 -> ctx.hbox {
            setPadding(dp(16), dp(7), dp(16), dp(7))
            addView(ctx.text("", 13f, Pal.MUTED, lines = 1).apply { tag = "label" }, lp(0, WRAP, 1f))
            addView(ctx.text("", 13.5f, Pal.TEXT, bold = true, lines = 1).apply { tag = "value" })
        }
        2 -> ctx.hbox {
            setPadding(dp(16), dp(6), dp(16), dp(2))
            addView(ctx.text("", 13f, Pal.ACCENT, bold = true).apply {
                tag = "title"; setPadding(dp(14), dp(8), dp(14), dp(8))
                background = ripple(rounded(Pal.ACCENT_BG, dp(16).toFloat()), dp(16).toFloat())
            })
        }
        3 -> ctx.hbox {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(ctx.vbox {
                addView(ctx.text("", 13f, Pal.PROP, mono = true, lines = 1).apply { tag = "name"; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "count" }, lp().apply { topMargin = dp(2) })
            }, lp(0, WRAP, 1f))
            addView(ctx.vbox {
                gravity = Gravity.END
                addView(ctx.text("", 12.5f, Pal.TEXT, bold = true, lines = 1).apply { tag = "size"; gravity = Gravity.END }, lp(WRAP))
                addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "delta"; gravity = Gravity.END }, lp(WRAP).apply { topMargin = dp(2) })
            }, lp(WRAP).apply { marginStart = dp(10) })
        }
        else -> ctx.hbox {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(ctx.text("", 12f, Pal.FAINT).apply { tag = "title" })
        }
    }.apply { layoutParams = RecyclerView.LayoutParams(lp()) }

    private fun bind(v: LinearLayout, item: Any) {
        when (item) {
            is MemHead -> v.findViewWithTag<TextView>("title").text = item.title.uppercase()
            is MemFact -> {
                v.findViewWithTag<TextView>("label").text = item.label
                v.findViewWithTag<TextView>("value").apply { text = item.value; setTextColor(item.color) }
            }
            is MemAction -> v.findViewWithTag<TextView>("title").apply { text = item.label; setOnClickListener { item.run() } }
            is ClassRow -> {
                v.findViewWithTag<TextView>("name").text = item.c.name
                v.findViewWithTag<TextView>("count").text = "× " + "%,d".format(item.c.count) +
                    (if (item.deltaSize != null && item.deltaCount != 0) "  (" + (if (item.deltaCount > 0) "+" else "") + "%,d".format(item.deltaCount) + ")" else "")
                v.findViewWithTag<TextView>("size").text = bytes(item.c.size)
                v.findViewWithTag<TextView>("delta").apply {
                    val d = item.deltaSize
                    visibility = if (d == null) View.GONE else View.VISIBLE
                    text = when { d == null || d == 0L -> "no change"; else -> signed(d) }
                    setTextColor(when { d == null || d == 0L -> Pal.FAINT; d > 0 -> Pal.WARN; else -> Pal.OK })
                }
            }
            is MemNote -> v.findViewWithTag<TextView>("title").apply { text = item.text; setTextColor(item.color) }
        }
    }
}
