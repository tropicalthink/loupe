package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.AuditCategory
import com.unixshells.devbrowser.inspector.AuditCheck
import com.unixshells.devbrowser.inspector.CheckState
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.ui.*

private class AuditAction(val label: String, val run: () -> Unit)
private class AuditNote(val text: String, val color: Int = Pal.FAINT)
private class Scores(val categories: List<AuditCategory>)
private class CategoryHead(val c: AuditCategory)
private class CheckRow(val key: String, val check: AuditCheck, val open: Boolean)
private class Offender(val text: String)

/** Loupe's page audit: one tap reloads the page and scores it in four areas, listing what to fix. */
class AuditPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private val expanded = HashSet<String>()

    private val adapter = Rows(
        create = { _, kind -> rowView(kind) },
        bind = { v, item, _ -> bind(v as LinearLayout, item) },
        kind = { when (it) { is AuditAction -> 0; is Scores -> 1; is CategoryHead -> 2; is CheckRow -> 3; is Offender -> 4; else -> 5 } },
    )
    private val list = ctx.recycler(adapter)
    private val throttle = Throttle(list) { render() }
    // A page that never commits the reload (offline, about:blank) would otherwise leave the audit waiting.
    private val giveUpWaiting = Runnable { session?.audit?.collectNow() }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(list, lp(MATCH, 0, 1f))
    }

    override fun onBind() { expanded.clear() }
    override fun onAttach(s: InspectorSession) { listen(s.audit.changed) { throttle.request() } }
    override fun onDetach(s: InspectorSession) { list.removeCallbacks(giveUpWaiting) }

    private fun start() {
        val a = session?.audit ?: return
        expanded.clear()
        a.run()
        list.removeCallbacks(giveUpWaiting)
        list.postDelayed(giveUpWaiting, 15000)
    }

    override fun render() {
        val a = session?.audit ?: return adapter.submit(emptyList())
        val items = mutableListOf<Any>()
        val report = a.report
        if (a.running) {
            items += AuditNote(a.stage, Pal.ACCENT)
        } else {
            items += AuditAction(if (report == null) "Audit this page" else "Audit again") { start() }
            a.error?.let { items += AuditNote(it, Pal.ERROR) }
        }
        if (report == null) {
            if (!a.running) items += AuditNote("Reloads the page without cache, measures it on this device, and checks performance, " +
                "best practices, accessibility and SEO. This is Loupe's own audit, not Lighthouse, so the scores are not comparable.")
        } else if (!a.running) {
            items += Scores(report.categories)
            report.categories.forEach { c ->
                items += CategoryHead(c)
                // Problems first, then what passed, then what could not be checked.
                c.checks.sortedBy { when (it.state) { CheckState.FAIL -> 0; CheckState.WARN -> 1; CheckState.PASS -> 2; CheckState.INFO -> 3 } }.forEach { check ->
                    val key = c.name + "/" + check.title
                    items += CheckRow(key, check, key in expanded)
                    if (key in expanded) check.items.forEach { items += Offender(it) }
                }
            }
            items += AuditNote("Measured on this device with the cache off. Loupe's own checks, not Lighthouse.")
        }
        adapter.submit(items)
    }

    private fun scoreColor(n: Int) = when { n >= 90 -> Pal.OK; n >= 50 -> Pal.WARN; else -> Pal.ERROR }
    private fun stateColor(s: CheckState) = when (s) { CheckState.PASS -> Pal.OK; CheckState.WARN -> Pal.WARN; CheckState.FAIL -> Pal.ERROR; CheckState.INFO -> Pal.FAINT }

    private fun rowView(kind: Int): View = when (kind) {
        0 -> ctx.hbox {
            setPadding(dp(16), dp(12), dp(16), dp(2))
            addView(ctx.text("", 13f, Pal.ACCENT, bold = true).apply {
                tag = "title"; setPadding(dp(14), dp(8), dp(14), dp(8))
                background = ripple(rounded(Pal.ACCENT_BG, dp(16).toFloat()), dp(16).toFloat())
            })
        }
        1 -> ctx.hbox(Gravity.TOP) {
            setPadding(dp(8), dp(12), dp(8), dp(4))
            for (i in 0 until 4) addView(ctx.vbox {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(ctx.text("", 26f, Pal.TEXT, bold = true).apply { tag = "n$i"; gravity = Gravity.CENTER })
                addView(ctx.text("", 11f, Pal.MUTED).apply { tag = "l$i"; gravity = Gravity.CENTER }, lp().apply { topMargin = dp(2) })
            }, lp(0, WRAP, 1f))
        }
        2 -> ctx.hbox {
            setPadding(dp(16), dp(16), dp(16), dp(6))
            addView(ctx.text("", 11f, Pal.FAINT, bold = true).apply { tag = "title" }, lp(0, WRAP, 1f))
            addView(ctx.text("", 11f, Pal.FAINT, bold = true).apply { tag = "score" })
        }
        3 -> ctx.hbox(Gravity.TOP) {
            setPadding(dp(16), dp(8), dp(8), dp(8))
            background = rowBg()
            addView(View(ctx).apply { tag = "dot" }, lp(dp(8), dp(8)).apply { topMargin = dp(5) })
            addView(ctx.vbox {
                addView(ctx.text("", 13f, Pal.TEXT).apply { tag = "title" })
                addView(ctx.text("", 11.5f, Pal.FAINT).apply { tag = "detail" }, lp().apply { topMargin = dp(2) })
            }, lp(0, WRAP, 1f).apply { marginStart = dp(12) })
            addView(ctx.icon(R.drawable.ic_expand, "Details", size = 28, tint = Pal.FAINT).apply { tag = "more" })
        }
        4 -> ctx.hbox {
            setPadding(dp(36), dp(3), dp(16), dp(3))
            addView(ctx.text("", 11.5f, Pal.MUTED, mono = true).apply { tag = "title" })
        }
        else -> ctx.hbox {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(ctx.text("", 12f, Pal.FAINT).apply { tag = "title" })
        }
    }.apply { layoutParams = RecyclerView.LayoutParams(lp()) }

    private fun bind(v: LinearLayout, item: Any) {
        when (item) {
            is AuditAction -> v.findViewWithTag<TextView>("title").apply { text = item.label; setOnClickListener { item.run() } }
            is Scores -> item.categories.take(4).forEachIndexed { i, c ->
                v.findViewWithTag<TextView>("n$i").apply { text = c.score.toString(); setTextColor(scoreColor(c.score)) }
                v.findViewWithTag<TextView>("l$i").text = c.name
            }
            is CategoryHead -> {
                v.findViewWithTag<TextView>("title").text = item.c.name.uppercase()
                val problems = item.c.checks.count { it.state == CheckState.FAIL || it.state == CheckState.WARN }
                v.findViewWithTag<TextView>("score").text = if (problems == 0) "ALL PASSED" else "$problems TO FIX"
            }
            is CheckRow -> {
                v.findViewWithTag<View>("dot").background = rounded(stateColor(item.check.state), ctx.dp(4).toFloat())
                v.findViewWithTag<TextView>("title").text = item.check.title
                v.findViewWithTag<TextView>("detail").apply { text = item.check.detail; setTextColor(if (item.check.state == CheckState.PASS || item.check.state == CheckState.INFO) Pal.FAINT else Pal.MUTED) }
                val has = item.check.items.isNotEmpty()
                v.findViewWithTag<View>("more").apply { visibility = if (has) View.VISIBLE else View.INVISIBLE; rotation = if (item.open) 180f else 0f }
                v.setOnClickListener(if (!has) null else View.OnClickListener {
                    if (!expanded.add(item.key)) expanded.remove(item.key)
                    render()
                })
                v.isClickable = has
            }
            is Offender -> v.findViewWithTag<TextView>("title").text = item.text
            is AuditNote -> v.findViewWithTag<TextView>("title").apply { text = item.text; setTextColor(item.color) }
        }
    }
}
