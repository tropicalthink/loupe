package com.unixshells.devbrowser.inspector

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PerfMemoryTest {
    @Test fun derivesRatesBetweenReadings() {
        val a = mapOf("Timestamp" to 10.0, "TaskDuration" to 1.0, "ScriptDuration" to 0.5, "LayoutCount" to 4.0, "RecalcStyleCount" to 10.0)
        val b = mapOf("Timestamp" to 12.0, "TaskDuration" to 2.0, "ScriptDuration" to 0.7, "LayoutCount" to 10.0, "RecalcStyleCount" to 10.0,
            "JSHeapUsedSize" to 5e6, "Nodes" to 120.0)
        val s = PerformanceModel.derive(a, b)
        assertEquals(0.5, s.cpu, 1e-9)
        assertEquals(0.1, s.script, 1e-9)
        assertEquals(3.0, s.layoutsPerSec, 1e-9)
        assertEquals(0.0, s.recalcsPerSec, 1e-9)
        assertEquals(5e6, s.heapUsed, 0.0)
        assertEquals(120.0, s.nodes, 0.0)
        assertEquals(0.0, PerformanceModel.derive(null, b).cpu, 0.0)
    }

    @Test fun aggregatesAProfileByFunctionWithoutDoubleCountingRecursion() {
        // root -> idle ; root -> main -> fib -> fib
        val profile = JSONObject("""{"startTime":0,"endTime":10000,
          "nodes":[
            {"id":1,"callFrame":{"functionName":"(root)","url":"","lineNumber":-1},"children":[2,3]},
            {"id":2,"callFrame":{"functionName":"(idle)","url":"","lineNumber":-1}},
            {"id":3,"callFrame":{"functionName":"main","url":"http://x/app.js","lineNumber":4},"children":[4]},
            {"id":4,"callFrame":{"functionName":"fib","url":"http://x/app.js","lineNumber":9},"children":[5]},
            {"id":5,"callFrame":{"functionName":"fib","url":"http://x/app.js","lineNumber":9}}
          ],
          "samples":[2,3,4,5,5],
          "timeDeltas":[0,1000,1000,2000,3000]}""")
        val r = PerformanceModel.analyze(profile)
        assertEquals(10.0, r.durationMs, 1e-9)
        // idle 1ms, main 1ms, fib (outer) 2ms, fib (inner) 3ms, the last sample has no successor
        assertEquals(6.0, r.activeMs, 1e-9)
        assertEquals(listOf("fib", "main"), r.functions.map { it.name })
        val fib = r.functions[0]
        assertEquals(5.0, fib.selfMs, 1e-9)
        assertEquals(5.0, fib.totalMs, 1e-9)
        assertEquals(1.0, r.functions[1].selfMs, 1e-9)
        assertEquals(6.0, r.functions[1].totalMs, 1e-9)
        assertEquals(9, fib.line)
    }

    private val snapshotJson = """{"snapshot":{"meta":{"node_fields":["type","name","id","self_size","edge_count","detachedness"],
        "node_types":[["hidden","object","string","native"],"string","number","number","number","number"],
        "edge_fields":["type","name_or_index","to_node"]},"node_count":5,"edge_count":2},
        "nodes":[1,1,1,100,1,0
        ,1,1,3,50,0,0,2,2,5,24,0,0,
        0,0,7,8,1,0,3,3,9,40,0,2],
        "edges":[1,1,6,1,2,12],"trace_function_infos":[],"samples":[],
        "strings":["", "Widget","he said \"hi\" \u00e9\n","HTMLDivElement"]}"""

    @Test fun parsesASnapshotInAwkwardChunks() {
        for (size in listOf(1, 7, 64, 100_000)) {
            val p = HeapSnapshotParser()
            snapshotJson.chunked(size).forEach { p.feed(it) }
            val s = p.finish()
            assertEquals("chunk $size", 5, s.nodeCount)
            assertEquals(222L, s.totalSize)
            assertEquals(1, s.detachedNodes)
            val byName = s.classes.associateBy { it.name }
            assertEquals(2, byName["Widget"]!!.count)
            assertEquals(150L, byName["Widget"]!!.size)
            assertEquals(24L, byName["(string)"]!!.size)
            assertEquals(8L, byName["(system)"]!!.size)
            assertEquals(40L, byName["HTMLDivElement"]!!.size)
            assertEquals("Widget", s.classes.first().name)
        }
    }

    /** Against real Chromium: counters, timings, a CPU profile and a heap snapshot of a known page. */
    @Test fun measuresALivePage() {
        val chrome = Chrome.start(9347)
        assumeTrue("Chromium not installed", chrome != null)
        val server = TestPages.startServer()
        val ui = Executors.newSingleThreadExecutor()
        fun <T> on(block: () -> T): T = ui.submit<T> { block() }.get(10, TimeUnit.SECONDS)
        fun waitFor(what: String, ms: Long = 20_000, cond: () -> Boolean) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { if (on(cond)) return; Thread.sleep(100) }
            throw AssertionError("Timed out waiting for $what")
        }
        try {
            val session = InspectorSession(chrome!!.pageWs) { block -> ui.execute(block) }
            on { session.start(); session.send("Page.navigate", jsonOf("url" to "http://127.0.0.1:" + server.port + "/")) }
            waitFor("page load") { session.pageUrl.contains("127.0.0.1") }
            Thread.sleep(600)

            on { session.performance.sample() }
            Thread.sleep(400)
            on { session.performance.sample() }
            waitFor("metrics") { session.performance.samples.isNotEmpty() }
            val m = on { session.performance.samples.last() }
            println("PERF live: cpu=" + m.cpu + " heap=" + m.heapUsed + " nodes=" + m.nodes + " listeners=" + m.listeners + " docs=" + m.documents)
            assertTrue(m.heapUsed > 100_000)
            assertTrue(m.nodes > 5)

            on { session.performance.loadTimings() }
            waitFor("timings") { session.performance.timings != null }
            val t = on { session.performance.timings!! }
            println("PERF timings: ttfb=" + t.ttfb + " fcp=" + t.fcp + " lcp=" + t.lcp + " dcl=" + t.domContentLoaded + " load=" + t.load + " cls=" + t.cls + " long=" + t.longTasks)
            assertNotNull(t.ttfb)
            assertNotNull(t.domContentLoaded)

            on { session.performance.startProfile() }
            on { session.send("Runtime.evaluate", jsonOf("expression" to
                "function loupeBurn(){var x=0;var end=performance.now()+300;while(performance.now()<end){x+=Math.sqrt(x+1)}return x} loupeBurn()")) }
            Thread.sleep(600)
            on { session.performance.stopProfile() }
            waitFor("profile") { session.performance.profile != null }
            val prof = on { session.performance.profile!! }
            println("PERF profile: duration=" + prof.durationMs + " active=" + prof.activeMs + " top=" + prof.functions.take(4).map { it.name + ":" + it.selfMs.toInt() })
            val burn = prof.functions.firstOrNull { it.name == "loupeBurn" }
            assertNotNull("loupeBurn not in profile", burn)
            assertTrue("loupeBurn total " + burn!!.totalMs, burn.totalMs > 100)

            on { session.send("Runtime.evaluate", jsonOf("expression" to
                "class LoupeLeak { constructor(i){ this.i = i; this.pad = 'x'.repeat(10) + i } } window.__leaks = Array.from({length: 700}, (_, i) => new LoupeLeak(i)); 1")) }
            on { session.memory.takeSnapshot() }
            waitFor("snapshot", 60_000) { !session.memory.taking }
            val snap = on { session.memory.snapshot }
            assertNotNull("snapshot failed: " + on { session.memory.error }, snap)
            println("MEM snapshot: nodes=" + snap!!.nodeCount + " total=" + snap.totalSize + " detached=" + snap.detachedNodes + " top=" + snap.classes.take(6).map { it.name + ":" + it.count })
            val leak = snap.classes.firstOrNull { it.name == "LoupeLeak" }
            assertNotNull("LoupeLeak not in snapshot", leak)
            assertEquals(700, leak!!.count)
            assertTrue(snap.totalSize > 100_000)
            waitFor("heap usage") { session.memory.usedSize > 0 }
            session.close()
        } finally {
            chrome?.stop()
            server.shutdown()
            ui.shutdown()
        }
    }
}
