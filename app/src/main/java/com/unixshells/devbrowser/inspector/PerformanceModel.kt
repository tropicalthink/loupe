package com.unixshells.devbrowser.inspector

import org.json.JSONObject

/** One reading of the page's live counters; rates cover the time since the previous reading. */
class MetricSample(
    val cpu: Double,          // share of one core spent running page tasks, 0..1
    val script: Double,       // share spent in JavaScript, 0..1
    val heapUsed: Double,     // bytes
    val heapTotal: Double,    // bytes
    val nodes: Double,
    val listeners: Double,
    val documents: Double,
    val layoutsPerSec: Double,
    val recalcsPerSec: Double,
)

/** Load milestones in milliseconds since navigation start; null when the page has not reported one. */
class PageTimings(
    val ttfb: Double?,
    val fcp: Double?,
    val lcp: Double?,
    val domContentLoaded: Double?,
    val load: Double?,
    val cls: Double?,
    val longTasks: Int,
    val longTaskMs: Double,
    val transferSize: Long?,
)

class ProfiledFunction(val name: String, val url: String, val line: Int, val selfMs: Double, val totalMs: Double)

/** A JS CPU profile boiled down to per-function times. [activeMs] excludes idle time. */
class CpuProfileResult(val durationMs: Double, val activeMs: Double, val functions: List<ProfiledFunction>)

/** Live counters, page-load timings and JS CPU profiling for the native Performance panel. */
class PerformanceModel(private val session: InspectorSession) {
    companion object {
        const val HISTORY = 90

        /** Turns two consecutive Performance.getMetrics readings into rates. */
        fun derive(prev: Map<String, Double>?, cur: Map<String, Double>): MetricSample {
            fun v(k: String) = cur[k] ?: 0.0
            fun d(k: String) = if (prev == null) 0.0 else (v(k) - (prev[k] ?: v(k))).coerceAtLeast(0.0)
            val dt = d("Timestamp")
            fun rate(k: String) = if (dt > 0) d(k) / dt else 0.0
            return MetricSample(
                cpu = rate("TaskDuration").coerceAtMost(1.0), script = rate("ScriptDuration").coerceAtMost(1.0),
                heapUsed = v("JSHeapUsedSize"), heapTotal = v("JSHeapTotalSize"), nodes = v("Nodes"),
                listeners = v("JSEventListeners"), documents = v("Documents"),
                layoutsPerSec = rate("LayoutCount"), recalcsPerSec = rate("RecalcStyleCount"))
        }

        /** Aggregates a protocol Profiler.Profile by function. */
        fun analyze(profile: JSONObject): CpuProfileResult {
            val nodes = profile.arr("nodes").objects()
            val index = HashMap<Int, Int>()
            nodes.forEachIndexed { i, n -> index[n.optInt("id")] = i }
            val self = DoubleArray(nodes.size)
            val samples = profile.arr("samples")
            val deltas = profile.arr("timeDeltas")
            // A sample's cost is the time until the next sample was taken.
            for (i in 0 until samples.length()) {
                val at = index[samples.optInt(i)] ?: continue
                self[at] += if (i + 1 < deltas.length()) deltas.optDouble(i + 1, 0.0) else 0.0
            }
            val children = nodes.map { n -> n.arr("children").let { c -> (0 until c.length()).mapNotNull { index[c.optInt(it)] } } }
            val total = self.copyOf()
            val isChild = BooleanArray(nodes.size)
            children.forEach { it.forEach { c -> isChild[c] = true } }
            val roots = nodes.indices.filter { !isChild[it] }

            class Agg(val name: String, val url: String, val line: Int) { var self = 0.0; var total = 0.0 }
            val byKey = LinkedHashMap<String, Agg>()
            val onStack = HashMap<String, Int>()
            fun key(i: Int): String { val f = nodes[i].obj("callFrame") ?: JSONObject(); return f.optString("functionName") + "|" + f.optString("url") + "|" + f.optInt("lineNumber") }

            // Iterative post-order walk: children's totals roll up, and a recursive function's
            // total is only counted at its outermost call.
            val stack = ArrayDeque<IntArray>() // [node, next child position]
            for (root in roots) {
                stack.addLast(intArrayOf(root, 0))
                onStack.merge(key(root), 1, Int::plus)
                while (stack.isNotEmpty()) {
                    val top = stack.last()
                    val kids = children[top[0]]
                    if (top[1] < kids.size) {
                        val c = kids[top[1]++]
                        stack.addLast(intArrayOf(c, 0))
                        onStack.merge(key(c), 1, Int::plus)
                    } else {
                        stack.removeLast()
                        val i = top[0]
                        val k = key(i)
                        val depth = onStack.merge(k, -1, Int::plus) ?: 0
                        stack.lastOrNull()?.let { total[it[0]] += total[i] }
                        val f = nodes[i].obj("callFrame") ?: JSONObject()
                        val a = byKey.getOrPut(k) { Agg(f.optString("functionName").ifEmpty { "(anonymous)" }, f.optString("url"), f.optInt("lineNumber")) }
                        a.self += self[i]
                        if (depth == 0) a.total += total[i]
                    }
                }
            }
            val duration = (profile.optDouble("endTime", 0.0) - profile.optDouble("startTime", 0.0)) / 1000
            val idle = byKey.values.filter { it.name == "(idle)" }.sumOf { it.self } / 1000
            val functions = byKey.values.filter { it.name != "(root)" && it.name != "(idle)" && it.total >= 100 } // under 0.1 ms is noise
                .map { ProfiledFunction(it.name, it.url, it.line, it.self / 1000, it.total / 1000) }
                .sortedByDescending { it.selfMs }
            return CpuProfileResult(duration, (self.sum() / 1000 - idle).coerceAtLeast(0.0), functions)
        }

        private val TIMINGS_JS = """
            (function () {
              function buffered(type, ms) {
                return new Promise(function (resolve) {
                  var entries = [];
                  try {
                    var po = new PerformanceObserver(function (list) { entries = entries.concat(list.getEntries()); });
                    po.observe({ type: type, buffered: true });
                    setTimeout(function () { entries = entries.concat(po.takeRecords()); po.disconnect(); resolve(entries); }, ms);
                  } catch (e) { resolve(entries); }
                });
              }
              return Promise.all([buffered('largest-contentful-paint', 60), buffered('layout-shift', 60), buffered('longtask', 60)]).then(function (r) {
                var nav = performance.getEntriesByType('navigation')[0];
                var fcp = performance.getEntriesByName('first-contentful-paint')[0];
                var lcp = r[0][r[0].length - 1];
                var cls = 0; r[1].forEach(function (e) { if (!e.hadRecentInput) cls += e.value; });
                var long = 0; r[2].forEach(function (e) { long += e.duration; });
                return JSON.stringify({
                  ttfb: nav ? nav.responseStart : null, fcp: fcp ? fcp.startTime : null, lcp: lcp ? lcp.startTime : null,
                  dcl: nav && nav.domContentLoadedEventEnd ? nav.domContentLoadedEventEnd : null,
                  load: nav && nav.loadEventEnd ? nav.loadEventEnd : null,
                  cls: cls, longTasks: r[2].length, longTaskMs: long, transfer: nav ? nav.transferSize : null
                });
              });
            })()
        """.trimIndent()
    }

    val changed = Signal()
    val samples = ArrayDeque<MetricSample>()
    var timings: PageTimings? = null
        private set
    var profiling = false
        private set
    var profile: CpuProfileResult? = null
        private set
    var error: String? = null
        private set
    private var last: Map<String, Double>? = null
    private var enabled = false

    fun onNavigated() { timings = null; changed.emit() }

    /** Takes one reading of the live counters. Call about once a second while the panel is open. */
    fun sample() {
        if (!enabled) { enabled = true; session.send("Performance.enable") }
        session.send("Performance.getMetrics") { r ->
            r.cdpError()?.let { error = it; changed.emit(); return@send }
            val cur = HashMap<String, Double>()
            r.result().arr("metrics").objects().forEach { cur[it.optString("name")] = it.optDouble("value", 0.0) }
            if (cur.isEmpty()) return@send
            val prev = last
            last = cur
            // The first reading has nothing to compare with, so it only seeds the rates.
            if (prev != null) {
                samples.addLast(derive(prev, cur))
                while (samples.size > HISTORY) samples.removeFirst()
                changed.emit()
            }
        }
    }

    /** Reads the load milestones from the page; [done] runs whether or not it reported any. */
    fun loadTimings(done: (() -> Unit)? = null) {
        session.send("Runtime.evaluate", jsonOf("expression" to TIMINGS_JS, "awaitPromise" to true, "returnByValue" to true)) { r ->
            val json = r.result().obj("result")?.str("value")
            val o = try { JSONObject(json ?: "") } catch (e: Exception) { done?.invoke(); return@send }
            fun num(k: String) = if (o.isNull(k)) null else o.optDouble(k).takeIf { !it.isNaN() }
            timings = PageTimings(num("ttfb"), num("fcp"), num("lcp"), num("dcl"), num("load"), num("cls"),
                o.optInt("longTasks"), o.optDouble("longTaskMs", 0.0), num("transfer")?.toLong())
            changed.emit()
            done?.invoke()
        }
    }

    fun startProfile() {
        if (profiling) return
        profiling = true
        error = null
        session.send("Profiler.enable")
        session.send("Profiler.setSamplingInterval", jsonOf("interval" to 500))
        session.send("Profiler.start") { r -> r.cdpError()?.let { error = it; profiling = false; changed.emit() } }
        changed.emit()
    }

    fun stopProfile() {
        if (!profiling) return
        session.send("Profiler.stop") { r ->
            profiling = false
            val p = r.result().obj("profile")
            if (p == null) error = r.cdpError() ?: "No profile returned" else profile = analyze(p)
            changed.emit()
        }
    }
}
