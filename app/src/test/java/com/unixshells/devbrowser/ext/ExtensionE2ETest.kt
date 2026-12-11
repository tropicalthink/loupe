package com.unixshells.devbrowser.ext

import com.unixshells.devbrowser.inspector.Chrome
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A single-threaded stand-in for Android's main looper. */
class TestLoop : ExtLoop {
    val ex = Executors.newSingleThreadScheduledExecutor()
    override fun post(r: () -> Unit) { ex.execute(r) }
    override fun postDelayed(ms: Long, r: () -> Unit): () -> Unit { val f = ex.schedule(r, ms, TimeUnit.MILLISECONDS); return { f.cancel(false) } }
    fun <T> call(b: () -> T): T = ex.submit(Callable(b)).get(60, TimeUnit.SECONDS)
}

/** A minimal Chrome DevTools Protocol client for one page target. */
class Cdp(wsUrl: String) {
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
    private val seq = AtomicInteger()
    val listeners = CopyOnWriteArrayList<(String, JSONObject) -> Unit>()
    private val ws: WebSocket = client.newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val o = JSONObject(text)
            if (o.has("id")) pending.remove(o.getInt("id"))?.complete(o)
            else listeners.forEach { it(o.getString("method"), o.optJSONObject("params") ?: JSONObject()) }
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { t.printStackTrace() }
    })

    fun sendAsync(method: String, params: JSONObject = JSONObject()): CompletableFuture<JSONObject> {
        val id = seq.incrementAndGet()
        val f = CompletableFuture<JSONObject>()
        pending[id] = f
        ws.send(JSONObject().put("id", id).put("method", method).put("params", params).toString())
        return f
    }

    fun send(method: String, params: JSONObject = JSONObject()): JSONObject = sendAsync(method, params).get(30, TimeUnit.SECONDS).let {
        it.optJSONObject("error")?.let { e -> throw IllegalStateException("$method: $e") }
        it.optJSONObject("result") ?: JSONObject()
    }

    fun eval(expr: String): Any? = send("Runtime.evaluate", JSONObject().put("expression", expr).put("returnByValue", true).put("awaitPromise", true))
        .optJSONObject("result")?.opt("value")

    fun close() { ws.close(1000, null) }
}

/** Plays the part of Loupe's WebView glue for one page, over CDP. */
class CdpView(val cdp: Cdp, val targetId: String, val host: ExtensionHost, val channel: ExtChannel, val loop: TestLoop, val sites: Map<String, String>) {
    val logs = CopyOnWriteArrayList<String>()
    private val origins = ConcurrentHashMap<Int, String>()
    private val io = Executors.newFixedThreadPool(4)

    init {
        cdp.listeners += { method, p ->
            when (method) {
                "Runtime.executionContextCreated" -> p.getJSONObject("context").let { origins[it.getInt("id")] = it.optString("origin") }
                "Runtime.bindingCalled" -> {
                    val ctx = p.getInt("executionContextId")
                    val payload = p.getString("payload")
                    loop.post {
                        host.onMessage(channel, origins[ctx] ?: "", payload) { json ->
                            cdp.sendAsync("Runtime.evaluate", JSONObject().put("expression", "__loupeExtDispatch(" + JSONObject.quote(json) + ")").put("contextId", ctx))
                        }
                    }
                }
                "Fetch.requestPaused" -> io.execute { onRequest(p) }
                "Runtime.consoleAPICalled" -> logs += p.optString("type") + ": " + (p.optJSONArray("args") ?: JSONArray()).let { a -> (0 until a.length()).joinToString(" ") { a.getJSONObject(it).let { v -> v.optString("value", v.optString("description")) } } }
                "Runtime.exceptionThrown" -> logs += "EXCEPTION: " + p.getJSONObject("exceptionDetails").let { it.optJSONObject("exception")?.optString("description") ?: it.optString("text") }
            }
        }
        channel.evaluate = { code, cb ->
            cdp.sendAsync("Runtime.evaluate", JSONObject().put("expression", code)).thenAccept { r -> loop.post { cb(r.optJSONObject("result")?.optJSONObject("result")?.optString("value")) } }
        }
        cdp.send("Page.enable")
        cdp.send("Runtime.enable")
        cdp.send("Fetch.enable", JSONObject().put("patterns", JSONArray().put(JSONObject().put("urlPattern", "*"))))
        cdp.send("Runtime.addBinding", JSONObject().put("name", "__loupeExtBinding"))
    }

    private var scriptId: String? = null

    fun inject() {
        val src = "(function(){var ls=[];globalThis.__loupeExt={postMessage:function(s){__loupeExtBinding(s)},addEventListener:function(t,f){ls.push(f)}};" +
            "globalThis.__loupeExtDispatch=function(s){ls.forEach(function(f){f({data:s})})};})();\n" + loop.call { host.bootstrap() }
        scriptId?.let { cdp.send("Page.removeScriptToEvaluateOnNewDocument", JSONObject().put("identifier", it)) }
        scriptId = cdp.send("Page.addScriptToEvaluateOnNewDocument", JSONObject().put("source", src)).optString("identifier")
    }

    fun navigate(url: String) { cdp.send("Page.navigate", JSONObject().put("url", url)) }

    private fun onRequest(p: JSONObject) {
        val id = p.getString("requestId")
        val req = p.getJSONObject("request")
        val url = req.getString("url")
        val isMain = p.optString("resourceType") == "Document" && p.optString("frameId") == targetId
        val headers = req.optJSONObject("headers") ?: JSONObject()
        val accept = headers.keys().asSequence().firstOrNull { it.equals("accept", true) }?.let { headers.optString(it) }
        when (val d = host.intercept(url, req.optString("method", "GET"), isMain, accept, null, channel)) {
            is Intercept.Serve -> fulfill(id, d.status, d.mime, d.body, d.headers)
            is Intercept.Block -> cdp.sendAsync("Fetch.failRequest", JSONObject().put("requestId", id).put("errorReason", "BlockedByClient"))
            is Intercept.Pass -> {
                val site = sites[url.substringBefore('#')]
                when {
                    site != null -> fulfill(id, 200, "text/html", site.toByteArray(), emptyMap())
                    url.startsWith("http://127.0.0.1") -> cdp.sendAsync("Fetch.continueRequest", JSONObject().put("requestId", id))
                    else -> fulfill(id, 200, "text/plain", ByteArray(0), emptyMap())
                }
            }
        }
    }

    private fun fulfill(id: String, status: Int, mime: String, body: ByteArray, headers: Map<String, String>) {
        val h = JSONArray().put(JSONObject().put("name", "Content-Type").put("value", mime))
        headers.forEach { (k, v) -> h.put(JSONObject().put("name", k).put("value", v)) }
        cdp.sendAsync("Fetch.fulfillRequest", JSONObject().put("requestId", id).put("responseCode", status).put("responseHeaders", h)
            .put("body", Base64.getEncoder().encodeToString(body)))
    }
}

class ExtensionE2ETest {
    private val runtimeJs = File("src/main/assets/loupe-ext/runtime.js").readText()

    private fun newTarget(port: Int): Pair<String, String> {
        val c = URL("http://127.0.0.1:$port/json/new?about:blank").openConnection() as HttpURLConnection
        c.requestMethod = "PUT"
        val o = JSONObject(c.inputStream.bufferedReader().readText())
        return o.getString("id") to o.getString("webSocketDebuggerUrl")
    }

    private fun waitFor(ms: Long = 20000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    @Test fun ublockOriginLite() {
        val crx = System.getenv("UBOL_CRX")?.let(::File)
        assumeTrue("set UBOL_CRX to a uBO Lite .crx", crx?.isFile == true)
        val port = 9351
        val chrome = Chrome.start(port)
        assumeTrue("Chromium not installed", chrome != null)
        val root = File.createTempFile("ext", "").apply { delete(); mkdirs() }
        val loop = TestLoop()
        val testUrl = "https://www.imdb.com/test"
        var tabUrl = testUrl
        val created = CopyOnWriteArrayList<String>()
        val browser = object : ExtBrowser {
            override fun tabs() = listOf(ExtTab(1, 0, tabUrl, "IMDb test", active = true, loading = false))
            override fun createTab(url: String, active: Boolean): Int { created += url; return 2 }
            override fun updateTab(id: Int, url: String?, active: Boolean) {}
            override fun reloadTab(id: Int, bypassCache: Boolean) {}
            override fun removeTab(id: Int) {}
            override fun startBackground(extId: String, url: String) {}
            override fun stopBackground(extId: String) {}
            override fun openExtensionPage(extId: String, url: String, kind: String) {}
            override fun notify(extId: String, title: String, message: String) {}
        }
        val host = ExtensionHost(root, browser, loop, runtimeJs)
        val page = """<!doctype html><html><head><title>IMDb test</title></head><body>
            <div id="content">Real content</div>
            <div id="top_rhs">specific ad</div>
            <div class="slot_wrapper">specific ad 2</div>
            <div id="AdBillboard">generic ad</div>
            <script src="https://securepubads.g.doubleclick.net/tag/js/gpt.js" onerror="window.__gptBlocked=1" onload="window.__gptLoaded=1"></script>
            <script src="https://www.imdb.com/app.js" onload="window.__appLoaded=1"></script>
            </body></html>"""
        val sites = mapOf(testUrl to page)
        val views = ArrayList<CdpView>()
        try {
            val inst = loop.call { host.start(); host.install(crx!!.readBytes()) }
            assertEquals("ddkjiahejlhfcafbddmgiahcphecmpfh", inst.id)
            val done = CompletableFuture<Unit>()
            loop.call { host.afterRebuild { done.complete(Unit) } }
            done.get(60, TimeUnit.SECONDS)

            // Background page.
            val (bgId, bgWs) = newTarget(port)
            val bgChannel = loop.call { host.openChannel(ExtChannel.Kind.BACKGROUND, -1, inst.id) }
            val bg = CdpView(Cdp(bgWs), bgId, host, bgChannel, loop, sites).also { views += it }
            bg.inject()
            val t0 = System.currentTimeMillis()
            bg.navigate(loop.call { host.backgroundUrl(inst.id)!! })
            try {
                waitFor(30000, "uBO Lite to register its content scripts") { loop.call { host.bootstrap().contains("uBOL_cssSpecific") } }
            } finally {
                println("BG logs:\n" + bg.logs.take(40).joinToString("\n"))
            }
            val bootMs = System.currentTimeMillis() - t0
            val bootstrapKb = loop.call { host.bootstrap().length } / 1024

            // A tab on a site with specific cosmetic filters.
            val tabWs = chrome!!.pageWs
            val tabId = JSONArray(URL("http://127.0.0.1:$port/json").readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.first { it.getString("webSocketDebuggerUrl") == tabWs }.getString("id") }
            val tabChannel = loop.call { host.openChannel(ExtChannel.Kind.TAB, 1) }
            val tab = CdpView(Cdp(tabWs), tabId, host, tabChannel, loop, sites).also { views += it }
            tab.inject()
            tab.navigate(testUrl)
            waitFor(15000, "the test page") { tab.cdp.eval("document.readyState") == "complete" }
            Thread.sleep(2500)
            val state = JSONObject(tab.cdp.eval("""JSON.stringify({
                gptBlocked: !!window.__gptBlocked, gptLoaded: !!window.__gptLoaded, app: !!window.__appLoaded,
                gptSurrogate: typeof window.googletag === 'object',
                content: getComputedStyle(document.getElementById('content')).display,
                topRhs: getComputedStyle(document.getElementById('top_rhs')).display,
                slot: getComputedStyle(document.querySelector('.slot_wrapper')).display,
                generic: getComputedStyle(document.getElementById('AdBillboard')).display,
                chromeLeak: typeof window.chrome !== 'undefined' && !!(window.chrome && window.chrome.runtime && window.chrome.runtime.id),
                channelLeak: typeof window.__loupeExt !== 'undefined'
            })""") as String)
            val blocked = loop.call { host.blockedCount(1) }
            val badge = loop.call { host.actions(1).first().badge }

            // The popup, as Loupe shows it in a sheet.
            val (popId, popWs) = newTarget(port)
            val popChannel = loop.call { host.openChannel(ExtChannel.Kind.POPUP, -1, inst.id) }
            val pop = CdpView(Cdp(popWs), popId, host, popChannel, loop, sites).also { views += it }
            pop.inject()
            pop.navigate(loop.call { host.popupUrl(inst.id)!! })
            waitFor(15000, "the popup") { pop.cdp.eval("document.readyState") == "complete" }
            Thread.sleep(1500)
            val popupHost = pop.cdp.eval("document.getElementById('hostname')?.textContent || ''")
            val popupMode = pop.cdp.eval("document.getElementById('filteringModeText')?.textContent || ''")

            println("UBOL E2E boot=${bootMs}ms bootstrap=${bootstrapKb}KB state=$state blocked=$blocked badge=$badge popup=$popupHost/$popupMode")
            println("TAB logs:\n" + tab.logs.take(20).joinToString("\n"))
            println("POPUP logs:\n" + pop.logs.take(20).joinToString("\n"))
            // uBO Lite swaps gpt.js for its harmless surrogate rather than failing it.
            assertTrue("ad script should be neutralized: $state", state.getBoolean("gptBlocked") || state.getBoolean("gptSurrogate"))
            assertTrue("first-party script should load: $state", state.getBoolean("app"))
            assertEquals("block", state.getString("content"))
            assertEquals("site-specific filter", "none", state.getString("topRhs"))
            assertEquals("site-specific filter", "none", state.getString("slot"))
            // Generic cosmetic filters only run in uBO Lite's "complete" mode; the default is "optimal".
            assertTrue("extension API must not leak to the page", !state.getBoolean("chromeLeak") && !state.getBoolean("channelLeak"))
            assertTrue("blocked count", blocked >= 1)
            assertTrue("popup shows the tab's host: $popupHost", (popupHost as String).contains("imdb.com"))
        } finally {
            views.forEach { it.cdp.close() }
            chrome?.stop()
            loop.ex.shutdownNow()
            root.deleteRecursively()
        }
    }
}
