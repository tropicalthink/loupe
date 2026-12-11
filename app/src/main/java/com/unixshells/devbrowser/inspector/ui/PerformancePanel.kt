package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.PageTimings
import com.unixshells.devbrowser.inspector.ProfiledFunction
import com.unixshells.devbrowser.ui.*

/** A small line chart of recent values, filled underneath. */
class Sparkline(context: Context) : View(context) {
    private var values: List<Double> = emptyList()
    private var floor = 1.0
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(1.5f).toFloat() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()

    /** [minMax] keeps a flat, tiny series from being stretched to the full height. */
    fun set(v: List<Double>, color: Int, minMax: Double) {
        values = v; floor = minMax
        line.color = color
        fill.color = (color and 0x00FFFFFF) or 0x30000000
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (values.size < 2) return
        val max = maxOf(values.max(), floor)
        val w = width.toFloat(); val h = height.toFloat() - line.strokeWidth
        val step = w / (values.size - 1)
        path.reset()
        values.forEachIndexed { i, v ->
            val y = line.strokeWidth / 2 + h - (v / max).toFloat().coerceIn(0f, 1f) * h
            if (i == 0) path.moveTo(0f, y) else path.lineTo(i * step, y)
        }
        c.drawPath(path, line)
        path.lineTo(w, height.toFloat()); path.lineTo(0f, height.toFloat()); path.close()
        c.drawPath(path, fill)
    }
}

private class Metric(val label: String, val value: String, val series: List<Double>, val color: Int, val minMax: Double)
private class PerfHead(val title: String)
private class PerfFact(val label: String, val value: String, val color: Int = Pal.TEXT, val hint: String = "")
private class PerfAction(val label: String, val color: Int = Pal.ACCENT, val run: () -> Unit)
private class PerfNote(val text: String)
private class Fn(val f: ProfiledFunction, val share: Double)

/** Live page counters, load timings and a JS CPU profiler. */
class PerformancePanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private val sections = listOf("Monitor", "Page load", "CPU profile")
    private var section = 0

    private val adapter = Rows(
        create = { _, kind -> rowView(kind) },
        bind = { v, item, _ -> bind(v as LinearLayout, item) },
        kind = { when (it) { is Metric -> 0; is PerfHead -> 1; is PerfFact -> 2; is PerfAction -> 3; is Fn -> 4; else -> 5 } },
    )
    private val list = ctx.recycler(adapter)
    private val throttle = Throttle(list) { render() }
    private val tick = object : Runnable {
        override fun run() {
            session?.performance?.sample()
            list.postDelayed(this, 1000)
        }
    }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(Segmented(ctx, sections) { section = it; if (it == 1) session?.performance?.loadTimings(); render() }, lp().apply { topMargin = dp(4); bottomMargin = dp(6) })
        addView(ctx.divider())
        addView(list, lp(MATCH, 0, 1f))
    }

    override fun onAttach(s: InspectorSession) {
        listen(s.performance.changed) { throttle.request() }
        listen(s.navigated) { list.postDelayed({ session?.performance?.loadTimings() }, 1500) }
        s.performance.loadTimings()
        list.removeCallbacks(tick)
        tick.run()
    }

    override fun onDetach(s: InspectorSession) { list.removeCallbacks(tick) }

    override fun render() {
        val p = session?.performance ?: return adapter.submit(emptyList())
        val items = mutableListOf<Any>()
        when (section) {
            0 -> {
                val all = p.samples.toList()
                val last = all.lastOrNull()
                if (last == null) items += PerfNote(p.error ?: "Reading the page's counters…") else {
                    fun pct(v: Double) = "%.0f%%".format(v * 100)
                    items += Metric("CPU", pct(last.cpu), all.map { it.cpu }, if (last.cpu > 0.8) Pal.ERROR else Pal.ACCENT, 1.0)
                    items += Metric("JavaScript", pct(last.script), all.map { it.script }, Pal.FUNC, 1.0)
                    items += Metric("JS heap", bytes(last.heapUsed.toLong()) + " of " + bytes(last.heapTotal.toLong()), all.map { it.heapUsed }, Pal.PROP, last.heapTotal)
                    items += Metric("DOM nodes", "%,.0f".format(last.nodes), all.map { it.nodes }, Pal.STRING, 100.0)
                    items += Metric("Event listeners", "%,.0f".format(last.listeners), all.map { it.listeners }, Pal.ATTR, 20.0)
                    items += Metric("Layouts / s", "%.1f".format(last.layoutsPerSec), all.map { it.layoutsPerSec }, Pal.WARN, 10.0)
                    items += Metric("Style recalcs / s", "%.1f".format(last.recalcsPerSec), all.map { it.recalcsPerSec }, Pal.NUMBER, 10.0)
                    items += PerfNote("Updated every second while this panel is open. Documents: " + "%.0f".format(last.documents))
                }
            }
            1 -> timings(p.timings, items)
            else -> {
                if (p.profiling) {
                    items += PerfAction("Stop recording", Pal.ERROR) { session?.performance?.stopProfile() }
                    items += PerfNote("Recording JavaScript. Use the page, then stop.")
                } else {
                    items += PerfAction(if (p.profile == null) "Record a CPU profile" else "Record again") { session?.performance?.startProfile() }
                    p.error?.let { items += PerfNote(it) }
                    val prof = p.profile
                    if (prof == null) items += PerfNote("Shows which functions the page spent its time in.") else {
                        items += PerfHead("${millis(prof.activeMs)} of JavaScript in ${millis(prof.durationMs)}")
                        val base = prof.activeMs.coerceAtLeast(0.001)
                        prof.functions.take(200).forEach { items += Fn(it, it.selfMs / base) }
                        if (prof.functions.isEmpty()) items += PerfNote("The page was idle for the whole recording.")
                    }
                }
            }
        }
        adapter.submit(items)
    }

    private fun timings(t: PageTimings?, items: MutableList<Any>) {
        if (t == null) { items += PerfNote("Measuring…"); return }
        fun rate(v: Double?, good: Double, poor: Double) = when { v == null -> Pal.FAINT; v <= good -> Pal.OK; v <= poor -> Pal.WARN; else -> Pal.ERROR }
        fun ms(v: Double?) = v?.let { millis(it) } ?: "not reported"
        items += PerfHead("Core web vitals")
        items += PerfFact("Largest contentful paint", ms(t.lcp), rate(t.lcp, 2500.0, 4000.0), "good under 2.5 s")
        items += PerfFact("Cumulative layout shift", t.cls?.let { "%.3f".format(it) } ?: "not reported", rate(t.cls, 0.1, 0.25), "good under 0.1")
        items += PerfHead("Loading")
        items += PerfFact("Time to first byte", ms(t.ttfb), rate(t.ttfb, 800.0, 1800.0), "good under 0.8 s")
        items += PerfFact("First contentful paint", ms(t.fcp), rate(t.fcp, 1800.0, 3000.0), "good under 1.8 s")
        items += PerfFact("DOM content loaded", ms(t.domContentLoaded))
        items += PerfFact("Load event", ms(t.load))
        t.transferSize?.let { items += PerfFact("Document size", if (it == 0L) "from cache" else bytes(it)) }
        items += PerfHead("Main thread")
        items += PerfFact("Long tasks", if (t.longTasks == 0) "none" else "${t.longTasks}, ${millis(t.longTaskMs)} in total",
            if (t.longTasks == 0) Pal.OK else Pal.WARN, "tasks over 50 ms block input")
        items += PerfAction("Measure again") { session?.performance?.loadTimings() }
        items += PerfAction("Reload and measure") { host.reloadPage() }
    }

    private fun rowView(kind: Int): View = when (kind) {
        0 -> ctx.hbox {
            setPadding(dp(16), dp(9), dp(16), dp(9))
            addView(ctx.vbox {
                addView(ctx.text("", 12f, Pal.MUTED, lines = 1).apply { tag = "label" })
                addView(ctx.text("", 15f, Pal.TEXT, bold = true, lines = 1).apply { tag = "value" }, lp().apply { topMargin = dp(1) })
            }, lp(0, WRAP, 1f))
            addView(Sparkline(ctx).apply { tag = "spark" }, lp(dp(150), dp(36)).apply { marginStart = dp(12) })
        }
        1 -> ctx.hbox {
            setPadding(dp(16), dp(14), dp(16), dp(6))
            addView(ctx.text("", 11f, Pal.FAINT, bold = true).apply { tag = "title" })
        }
        2 -> ctx.hbox {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(ctx.vbox {
                addView(ctx.text("", 13f, Pal.TEXT, lines = 1).apply { tag = "label" })
                addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "hint" }, lp().apply { topMargin = dp(1) })
            }, lp(0, WRAP, 1f))
            addView(ctx.text("", 14f, Pal.TEXT, bold = true, lines = 1).apply { tag = "value"; gravity = Gravity.END }, lp(WRAP).apply { marginStart = dp(12) })
        }
        3 -> ctx.hbox {
            setPadding(dp(16), dp(6), dp(16), dp(2))
            addView(ctx.text("", 13f, Pal.ACCENT, bold = true).apply {
                tag = "title"; setPadding(dp(14), dp(8), dp(14), dp(8))
            })
        }
        4 -> ctx.hbox {
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = rowBg()
            addView(ctx.vbox {
                addView(ctx.text("", 13f, Pal.FUNC, mono = true, lines = 1).apply { tag = "name"; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "where"; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }, lp().apply { topMargin = dp(2) })
            }, lp(0, WRAP, 1f))
            addView(ctx.vbox {
                gravity = Gravity.END
                addView(ctx.text("", 12.5f, Pal.TEXT, bold = true, lines = 1).apply { tag = "self"; gravity = Gravity.END }, lp(WRAP))
                addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "total"; gravity = Gravity.END }, lp(WRAP).apply { topMargin = dp(2) })
            }, lp(WRAP).apply { marginStart = dp(10) })
        }
        else -> ctx.hbox {
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(ctx.text("", 12f, Pal.FAINT).apply { tag = "title" })
        }
    }.apply { layoutParams = RecyclerView.LayoutParams(lp()) }

    private fun bind(v: LinearLayout, item: Any) {
        when (item) {
            is Metric -> {
                v.findViewWithTag<TextView>("label").text = item.label
                v.findViewWithTag<TextView>("value").text = item.value
                v.findViewWithTag<Sparkline>("spark").set(item.series, item.color, item.minMax)
            }
            is PerfHead -> v.findViewWithTag<TextView>("title").text = item.title.uppercase()
            is PerfFact -> {
                v.findViewWithTag<TextView>("label").text = item.label
                v.findViewWithTag<TextView>("hint").apply { text = item.hint; visibility = if (item.hint.isEmpty()) View.GONE else View.VISIBLE }
                v.findViewWithTag<TextView>("value").apply { text = item.value; setTextColor(item.color) }
            }
            is PerfAction -> v.findViewWithTag<TextView>("title").apply {
                text = item.label; setTextColor(item.color)
                background = ripple(rounded(if (item.color == Pal.ERROR) Pal.ERROR_BG else Pal.ACCENT_BG, ctx.dp(16).toFloat()), ctx.dp(16).toFloat())
                setOnClickListener { item.run() }
            }
            is Fn -> {
                val f = item.f
                v.findViewWithTag<TextView>("name").text = f.name
                v.findViewWithTag<TextView>("where").text = if (f.url.isEmpty()) "no source file" else f.url.substringAfterLast('/').substringBefore('?').ifEmpty { f.url } + ":" + (f.line + 1)
                v.findViewWithTag<TextView>("self").text = millis(f.selfMs) + "  " + "%.0f%%".format(item.share * 100)
                v.findViewWithTag<TextView>("total").text = "total " + millis(f.totalMs)
                v.setOnClickListener { if (f.url.isNotEmpty()) host.openSource(f.url, f.line) }
            }
            is PerfNote -> v.findViewWithTag<TextView>("title").text = item.text
        }
    }
}
