package com.unixshells.devbrowser.inspector

import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs the native inspector models against headless Chromium, which speaks the same
 * DevTools protocol as Android WebView. Skipped when Chromium isn't installed.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class InspectorTest {
    companion object {
        private const val CDP_PORT = 9341
        private val ui = Executors.newSingleThreadExecutor()
        private var server: MockWebServer? = null
        private var base = ""
        lateinit var session: InspectorSession

        private var browser: Chrome? = null

        @BeforeClass @JvmStatic fun setUp() {
            server = TestPages.startServer()
            base = "http://127.0.0.1:${server!!.port}"
            browser = Chrome.start(CDP_PORT)
            assumeTrue("Chromium not installed", browser != null)
            session = InspectorSession(browser!!.pageWs) { block -> ui.execute(block) }
            onUi { session.start(); session.debugger.enable() }
            onUi { session.send("Page.navigate", jsonOf("url" to "$base/")) }
            waitFor("page load") { session.pageUrl.startsWith(base) }
            Thread.sleep(800)
        }

        @AfterClass @JvmStatic fun tearDown() {
            if (::session.isInitialized) session.close()
            browser?.stop()
            server?.shutdown()
            ui.shutdown()
        }

        fun onUi(block: () -> Unit) { ui.submit(block).get(5, TimeUnit.SECONDS) }
        fun <T> fromUi(block: () -> T): T = ui.submit<T> { block() }.get(5, TimeUnit.SECONDS)
        fun waitFor(what: String, timeoutMs: Long = 8000, cond: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) { if (fromUi(cond)) return; Thread.sleep(50) }
            throw AssertionError("Timed out waiting for $what")
        }
    }

    @Test fun a_consoleCapturesLogsAndFormats() {
        waitFor("console.log") { session.console.messages.any { it.text.startsWith("hello 42") } }
        val msg = fromUi { session.console.messages.first { it.text.startsWith("hello 42") } }
        assertEquals("hello 42 {a: 1, b: \"x\"}", msg.text)
        assertTrue(fromUi { session.console.messages.any { it.level == Level.WARN && it.text == "careful" } })
        waitFor("exception") { session.console.messages.any { it.kind == MsgKind.EXCEPTION && it.text.contains("boom") } }
    }

    @Test fun b_consoleEvaluatesAndExpandsObjects() {
        onUi { session.console.execute("1 + 2") }
        waitFor("eval result") { session.console.messages.any { it.kind == MsgKind.RESULT && it.text == "3" } }
        onUi { session.console.execute("({nested: {deep: true}, list: [1, 2]})") }
        waitFor("object result") { session.console.messages.lastOrNull()?.kind == MsgKind.RESULT && session.console.messages.last().args.firstOrNull()?.objectId != null }
        val obj = fromUi { session.console.messages.last().args.first() }
        var props: List<PropertyNode>? = null
        onUi { session.getProperties(obj.objectId!!) { props = it } }
        waitFor("properties") { props != null }
        assertTrue(props!!.any { it.name == "nested" } && props!!.any { it.name == "list" })
        var names: List<String>? = null
        onUi { session.completions("document") { names = it } }
        waitFor("completions") { names != null }
        assertTrue("querySelector in completions", names!!.contains("querySelector"))
    }

    @Test fun c_networkCapturesRequestsAndBodies() {
        onUi { session.send("Runtime.evaluate", jsonOf("expression" to "fetch('/api.json').then(r => r.text())", "awaitPromise" to true)) }
        waitFor("fetch request") { session.network.requests.any { it.url.endsWith("/api.json") && it.finished } }
        val req = fromUi { session.network.requests.last { it.url.endsWith("/api.json") } }
        assertEquals(200, req.status)
        assertEquals("Fetch/XHR", req.category)
        var body: String? = null
        onUi { session.network.getBody(req) { b, _, _ -> body = b } }
        waitFor("body") { body != null }
        assertTrue(body!!.contains("\"items\""))
        assertTrue(fromUi { session.network.curl(req, null) }.startsWith("curl '"))
    }

    @Test fun d_domTreeSearchAndSelect() {
        onUi { session.dom.enable() }
        waitFor("document") { session.dom.rows().isNotEmpty() }
        var ids: List<Int>? = null
        onUi { session.dom.search("#box") { ids = it } }
        waitFor("search") { ids != null }
        // Search also matches the "#box {" text inside <style>, like DevTools.
        val boxId = fromUi { ids!!.first { session.dom.node(it)?.attr("id") == "box" } }
        onUi { session.dom.reveal(boxId) }
        waitFor("selected box") { session.dom.selected?.attr("id") == "box" }
        assertTrue(fromUi { session.dom.rows().any { it.node.attr("id") == "box" } })
        assertEquals("div#box.card", fromUi { session.dom.selected!!.label() })
    }

    @Test fun e_cssMatchedRulesToggleAndBoxModel() {
        val box = fromUi { session.dom.selected!! }
        onUi { session.css.load(box) }
        waitFor("rules") { session.css.rules.any { it.selector == "#box" } && session.css.box != null && session.css.computed.isNotEmpty() }
        val rule = fromUi { session.css.rules.first { it.selector == "#box" } }
        assertTrue(rule.editable)
        assertEquals(listOf("color", "padding"), rule.props.map { it.name })
        assertEquals(4.0, fromUi { session.css.box!!.padding.top }, 0.01)
        onUi { session.css.toggle(rule, rule.props.first { it.name == "color" }) }
        waitFor("color disabled") {
            session.css.rules.firstOrNull { it.selector == "#box" }?.props?.firstOrNull { it.name == "color" }?.disabled == true
        }
        waitFor("computed color changed") { session.css.computed.firstOrNull { it.first == "color" }?.second != "rgb(255, 0, 0)" }
        onUi { session.css.edit(session.css.rules.first { it.isInline }, null, "margin-top", "7px") }
        waitFor("inline edit") { session.css.box?.margin?.top == 7.0 }
    }

    @Test fun f_selectAtPoint() {
        var rect: JSONObject? = null
        onUi { session.send("Runtime.evaluate", jsonOf("expression" to "JSON.stringify(document.querySelector('p').getBoundingClientRect())", "returnByValue" to true)) {
            rect = JSONObject(it.result().obj("result")!!.getString("value")) } }
        waitFor("rect") { rect != null }
        var ok: Boolean? = null
        onUi { session.dom.selectAt((rect!!.getDouble("x") + 2).toInt(), (rect!!.getDouble("y") + 2).toInt()) { ok = it } }
        waitFor("select at point") { ok == true && session.dom.selected?.tag == "p" }
    }

    @Test fun g_debuggerSourceMapsBreakpointsAndScopes() {
        waitFor("original source from map") { session.debugger.files.keys.any { it.endsWith("src/app.ts") } }
        val original = fromUi { session.debugger.files.values.first { it.url.endsWith("src/app.ts") } }
        var src: String? = null
        onUi { session.debugger.source(original) { src = it } }
        waitFor("original content") { src != null }
        assertTrue(src!!.contains("const sum"))
        // Source maps are loaded by the browser, not by the page, so they stay out of the Network log.
        assertTrue(fromUi { session.network.requests.none { it.url.endsWith(".map") } })
        onUi { session.debugger.toggleBreakpoint(original, 1) }
        waitFor("breakpoint set") { session.debugger.breakpoints.firstOrNull()?.cdpId != null }
        onUi { session.send("Runtime.evaluate", jsonOf("expression" to "setTimeout(() => add(2, 3))")) }
        waitFor("paused") { session.debugger.paused }
        val loc = fromUi { session.debugger.locate(session.debugger.frames.first()) }
        assertEquals("src/app.ts", loc!!.first.url.substringAfterLast("/src/").let { "src/$it" })
        assertEquals(1, loc.second)
        assertTrue(fromUi { session.debugger.frames.first().scopes.any { it.type == "local" } })
        var value: RemoteObj? = null
        onUi { session.evaluate("a + b", forConsole = true) { v, _, _ -> value = v } }
        waitFor("eval on frame") { value != null }
        assertEquals("5", value!!.format())
        onUi { session.debugger.resume() }
        waitFor("resumed") { !session.debugger.paused }
        onUi { session.debugger.removeBreakpoint(session.debugger.breakpoints.first()) }
    }

    @Test fun h_storageLocalCookiesIndexedDb() {
        onUi { session.storage.enable() }
        waitFor("localStorage") { session.storage.local.any { it == ("k1" to "v1") } }
        waitFor("cookie") { session.storage.cookies.any { it.name == "c1" && it.value == "cookieval" } }
        waitFor("indexeddb") { session.storage.databases.any { it.name == "testdb" && it.stores.any { s -> s.name == "items" } } }
        onUi { session.storage.setItem(true, "k2", "v2") }
        waitFor("setItem") { session.storage.local.any { it == ("k2" to "v2") } }
        val db = fromUi { session.storage.databases.first { it.name == "testdb" } }
        var rows: List<Pair<RemoteObj, RemoteObj>>? = null
        onUi { session.storage.idbData(db, db.stores.first(), 0) { r, _ -> rows = r } }
        waitFor("idb rows") { rows != null }
        assertEquals(1, rows!!.size)
        assertTrue(rows!![0].second.format().contains("one"))
    }

    @Test fun i_prettyPrinterMapsLines() {
        val min = "function f(a){if(a){return 1}else{return 2}};var x={a:1,b:\"}{;\"};f(x);"
        val p = PrettyPrinter.format(min)
        assertTrue("several lines: ${p.lines}", p.lines.size >= 6)
        assertTrue(p.lines.any { it.contains("\"}{;\"") })
        val ret = p.lines.indexOfFirst { it.trim() == "return 1" }
        assertTrue(ret > 0)
        assertEquals(0, p.originOf(ret).first)
        assertEquals(min.indexOf("return 1"), p.originOf(ret).second)
    }
}
