package com.unixshells.devbrowser.inspector

import com.unixshells.devbrowser.CdpClient
import org.json.JSONObject

/**
 * The app's own DevTools-protocol connection to one tab, with native models for each
 * panel. Every event and reply is handed to [post] (the UI thread in the app), so the
 * models are only ever touched from one thread.
 */
class InspectorSession(wsUrl: String, private val post: (() -> Unit) -> Unit) {
    private val eventHooks = mutableListOf<(String, JSONObject) -> Unit>()
    var mainFrameId: String? = null
        private set
    var pageUrl: String = ""
        private set
    var closed = false
        private set
    val navigated = Signal()
    val closedSignal = Signal()

    private val client = CdpClient(
        wsUrl,
        onEvent = { m, p -> post { dispatch(m, p) } },
        onClosed = { post { closed = true; closedSignal.emit() } },
    )

    val console = ConsoleModel(this)
    val network = NetworkModel(this)
    val dom = DomModel(this)
    val css = CssModel(this)
    val debugger = DebuggerModel(this)
    val storage = StorageModel(this)
    val security = SecurityModel(this)
    val performance = PerformanceModel(this)
    val memory = MemoryModel(this)
    val audit = AuditModel(this)

    /** Lets other components (emulation, request overrides) see raw events. */
    fun onEvent(hook: (String, JSONObject) -> Unit) { eventHooks += hook }

    fun send(method: String, params: JSONObject = JSONObject(), cb: ((JSONObject) -> Unit)? = null) {
        if (cb == null) client.send(method, params) else client.send(method, params) { r -> post { cb(r) } }
    }

    fun start() {
        send("Page.enable")
        send("Page.getFrameTree") { r ->
            val frame = r.result().obj("frameTree")?.obj("frame")
            mainFrameId = frame?.str("id")
            pageUrl = frame?.optString("url") ?: pageUrl
        }
        console.enable()
        network.enable()
    }

    fun close() { client.close(); memory.close() }

    /** Runs [block] on the thread that owns the models. */
    fun runOnUi(block: () -> Unit) = post(block)

    private fun dispatch(method: String, params: JSONObject) {
        if (method == "Page.frameNavigated") {
            val frame = params.obj("frame")
            if (frame != null && frame.str("parentId") == null) {
                mainFrameId = frame.str("id")
                pageUrl = frame.optString("url")
                console.onNavigated()
                network.onNavigated()
                dom.onNavigated()
                storage.onNavigated()
                security.onNavigated()
                performance.onNavigated()
                navigated.emit()
            }
        }
        when (method.substringBefore('.')) {
            "Runtime", "Log" -> console.onEvent(method, params)
            "Network" -> network.onEvent(method, params)
            "DOM" -> dom.onEvent(method, params)
            "Overlay" -> dom.onEvent(method, params)
            "CSS" -> css.onEvent(method, params)
            "Debugger" -> debugger.onEvent(method, params)
            "DOMStorage", "ServiceWorker" -> storage.onEvent(method, params)
            "Security" -> security.onEvent(method, params)
            "HeapProfiler" -> memory.onEvent(method, params)
        }
        eventHooks.forEach { it(method, params) }
    }

    // ── Shared Runtime helpers ──

    /** Evaluates in the page (or the selected paused frame) for the console and watches. */
    fun evaluate(expression: String, forConsole: Boolean, cb: (RemoteObj?, String?, JSONObject?) -> Unit) {
        val frame = debugger.selectedFrame
        val handle = { r: JSONObject ->
            val err = r.cdpError()
            if (err != null) cb(null, err, null) else {
                val res = r.result()
                cb(RemoteObj.parse(res.obj("result")), null, res.obj("exceptionDetails"))
            }
        }
        if (frame != null) {
            send("Debugger.evaluateOnCallFrame", jsonOf(
                "callFrameId" to frame.id, "expression" to expression, "objectGroup" to "console",
                "includeCommandLineAPI" to true, "generatePreview" to true), handle)
        } else {
            send("Runtime.evaluate", jsonOf(
                "expression" to expression, "objectGroup" to "console", "includeCommandLineAPI" to true,
                "generatePreview" to true, "replMode" to forConsole, "userGesture" to true,
                "awaitPromise" to !forConsole), handle)
        }
    }

    /** Own and internal properties of an object, for expanding it in a tree. */
    fun getProperties(objectId: String, cb: (List<PropertyNode>) -> Unit) {
        send("Runtime.getProperties", jsonOf("objectId" to objectId, "ownProperties" to true,
            "generatePreview" to true)) { r ->
            val res = r.result()
            val props = res.arr("result").objects().map {
                val getter = it.has("get") && !it.has("value")
                PropertyNode(it.optString("name"), it.obj("value")?.let(RemoteObj::parse), getter,
                    it.optBoolean("enumerable", true), false)
            }.sortedWith(compareBy<PropertyNode>({ !it.enumerable }, { it.name.toIntOrNull() ?: Int.MAX_VALUE }, { it.name }))
            val internal = res.arr("internalProperties").objects().map {
                PropertyNode(it.optString("name"), RemoteObj.parse(it.obj("value")), false, true, true)
            }
            val private = res.arr("privateProperties").objects().map {
                PropertyNode(it.optString("name"), it.obj("value")?.let(RemoteObj::parse), false, true, false)
            }
            cb(props + private + internal)
        }
    }

    /** Names for console autocomplete after [prefixExpr] (e.g. "document." or ""). */
    fun completions(prefixExpr: String, cb: (List<String>) -> Unit) {
        val target = prefixExpr.ifBlank { "globalThis" }
        val js = "(function(){try{var o=(" + target + ");var s=new Set();" +
            "for(var p=o;p!=null&&s.size<3000;p=Object.getPrototypeOf(p))Object.getOwnPropertyNames(p).forEach(function(n){s.add(n)});" +
            "return Array.from(s)}catch(e){return []}})()"
        send("Runtime.evaluate", jsonOf("expression" to js, "returnByValue" to true, "throwOnSideEffect" to true,
            "silent" to true, "timeout" to 500)) { r ->
            val names = r.result().obj("result")?.optJSONArray("value")?.strings() ?: emptyList()
            if (prefixExpr.isNotBlank()) cb(names) else {
                send("Runtime.globalLexicalScopeNames") { g -> cb(g.result().arr("names").strings() + names) }
            }
        }
    }
}
