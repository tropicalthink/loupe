package com.unixshells.devbrowser.inspector

import org.json.JSONObject

class NetRequest(
    val id: String,
    var url: String,
    val method: String,
    var type: String,
    val requestHeaders: MutableMap<String, String>,
    val hasPostData: Boolean,
    var postData: String?,
    val startTime: Double,
    val wallTime: Double,
    val initiator: String,
) {
    var status: Int = 0
    var statusText: String = ""
    var mimeType: String = ""
    var protocol: String = ""
    var remoteAddress: String = ""
    val responseHeaders = linkedMapOf<String, String>()
    var fromCache = false
    var fromServiceWorker = false
    var encodedSize = 0L
    var decodedSize = 0L
    var responseTime = 0.0
    var endTime = 0.0
    var finished = false
    var failed = false
    var canceled = false
    var errorText = ""
    var timing: JSONObject? = null
    var redirectedTo: String? = null
    /** The protocol's verdict for the response: secure, insecure, neutral or unknown. */
    var securityState = ""
    /** The response's TLS and certificate details, when it came over TLS. */
    var security: JSONObject? = null
    /** "blockable" or "optionally-blockable" when the request is mixed content. */
    var mixedContent = ""
    val wsFrames = mutableListOf<WsFrame>()

    val name: String get() {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val last = path.substringAfterLast('/')
        return if (last.isEmpty() || path.endsWith("//" + last)) url.substringAfter("://").substringBefore('/') else last
    }
    val host: String get() = url.substringAfter("://").substringBefore('/')
    val durationMs: Double get() = if (endTime > 0) (endTime - startTime) * 1000 else -1.0
    val pending get() = !finished && !failed

    /** Short type label used for filters and the list. */
    val category: String get() = when (type) {
        "XHR", "Fetch" -> "Fetch/XHR"
        "Document" -> "Doc"
        "Stylesheet" -> "CSS"
        "Script" -> "JS"
        "Image" -> "Img"
        "Media" -> "Media"
        "Font" -> "Font"
        "WebSocket" -> "WS"
        "Manifest" -> "Manifest"
        else -> "Other"
    }
}

data class WsFrame(val sent: Boolean, val opcode: Int, val data: String, val time: Double)

/** Requests made by one tab, as DevTools' Network panel records them. */
class NetworkModel(private val session: InspectorSession) {
    companion object { const val LIMIT = 1500 }

    val requests = mutableListOf<NetRequest>()
    private val byId = HashMap<String, NetRequest>()
    val changed = Signal()
    var preserveLog = false
    var recording = true

    fun enable() {
        session.send("Network.enable", jsonOf("maxTotalBufferSize" to 50_000_000, "maxResourceBufferSize" to 10_000_000))
    }

    fun clear() {
        requests.clear(); byId.clear(); changed.emit()
    }

    fun onNavigated() {
        if (!preserveLog) {
            // Keep the navigation's own document request, which arrives before frameNavigated.
            val doc = requests.lastOrNull { it.type == "Document" }
            requests.retainAll { it === doc }
            byId.entries.retainAll { it.value === doc }
            changed.emit()
        }
    }

    fun onEvent(method: String, p: JSONObject) {
        if (!recording && method == "Network.requestWillBeSent") return
        val id = p.optString("requestId")
        when (method) {
            "Network.requestWillBeSent" -> {
                val req = p.obj("request") ?: return
                p.obj("redirectResponse")?.let { redirect ->
                    byId[id]?.let { prev ->
                        applyResponse(prev, redirect)
                        prev.redirectedTo = req.optString("url")
                        prev.finished = true
                        prev.endTime = p.optDouble("timestamp")
                        byId.remove(id)
                        // Keep the redirect hop under a distinct id.
                        byId["$id:${prev.startTime}"] = prev
                    }
                }
                val headers = LinkedHashMap<String, String>()
                req.obj("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
                val init = p.obj("initiator")
                val initiator = when {
                    init == null -> ""
                    init.str("url") != null -> init.optString("url").substringAfterLast('/') + ":" + (init.optInt("lineNumber") + 1)
                    else -> parseStack(init.obj("stack")).firstOrNull()?.let { "${it.url.substringAfterLast('/')}:${it.line + 1}" }
                        ?: init.optString("type")
                }
                val r = NetRequest(id, req.optString("url"), req.optString("method", "GET"), p.optString("type", "Other"),
                    headers, req.optBoolean("hasPostData"), req.str("postData"), p.optDouble("timestamp"),
                    p.optDouble("wallTime"), initiator)
                r.mixedContent = req.optString("mixedContentType")
                byId[id] = r
                requests += r
                if (requests.size > LIMIT) { val gone = requests.removeAt(0); byId.remove(gone.id) }
            }
            "Network.requestWillBeSentExtraInfo" -> byId[id]?.let { r ->
                p.obj("headers")?.let { h -> h.keys().forEach { k -> r.requestHeaders[k] = h.optString(k) } }
            }
            "Network.responseReceived" -> byId[id]?.let { r ->
                r.type = p.optString("type", r.type)
                p.obj("response")?.let { applyResponse(r, it) }
                r.responseTime = p.optDouble("timestamp")
            }
            "Network.responseReceivedExtraInfo" -> byId[id]?.let { r ->
                p.obj("headers")?.let { h -> h.keys().forEach { k -> r.responseHeaders[k] = h.optString(k) } }
            }
            "Network.dataReceived" -> byId[id]?.let { r ->
                r.decodedSize += p.optLong("dataLength")
                if (p.optLong("encodedDataLength") > 0) r.encodedSize += p.optLong("encodedDataLength")
            }
            "Network.loadingFinished" -> byId[id]?.let { r ->
                r.finished = true
                r.endTime = p.optDouble("timestamp")
                r.encodedSize = maxOf(r.encodedSize, p.optLong("encodedDataLength"))
            }
            "Network.loadingFailed" -> byId[id]?.let { r ->
                r.failed = true
                r.canceled = p.optBoolean("canceled")
                r.errorText = p.optString("errorText")
                r.endTime = p.optDouble("timestamp")
                p.str("blockedReason")?.let { r.errorText = "blocked: $it" }
            }
            "Network.requestServedFromCache" -> byId[id]?.fromCache = true
            "Network.webSocketCreated" -> {
                val r = NetRequest(id, p.optString("url"), "GET", "WebSocket", LinkedHashMap(), false, null,
                    System.currentTimeMillis() / 1000.0, System.currentTimeMillis() / 1000.0, "")
                byId[id] = r; requests += r
            }
            "Network.webSocketHandshakeResponseReceived" -> byId[id]?.let { r ->
                p.obj("response")?.let { r.status = it.optInt("status"); r.statusText = it.optString("statusText") }
            }
            "Network.webSocketFrameSent", "Network.webSocketFrameReceived" -> byId[id]?.let { r ->
                val f = p.obj("response") ?: return@let
                r.wsFrames += WsFrame(method.endsWith("Sent"), f.optInt("opcode"), f.optString("payloadData"), p.optDouble("timestamp"))
                if (r.wsFrames.size > 500) r.wsFrames.removeAt(0)
            }
            "Network.webSocketClosed" -> byId[id]?.let { r -> r.finished = true; r.endTime = p.optDouble("timestamp") }
            else -> return
        }
        changed.emit()
    }

    private fun applyResponse(r: NetRequest, resp: JSONObject) {
        r.status = resp.optInt("status")
        r.statusText = resp.optString("statusText")
        r.mimeType = resp.optString("mimeType")
        r.protocol = resp.optString("protocol")
        r.remoteAddress = resp.str("remoteIPAddress")?.let { ip -> ip + (resp.optInt("remotePort").takeIf { it > 0 }?.let { ":$it" } ?: "") } ?: ""
        r.fromCache = r.fromCache || resp.optBoolean("fromDiskCache") || resp.optBoolean("fromPrefetchCache")
        r.fromServiceWorker = resp.optBoolean("fromServiceWorker")
        r.timing = resp.obj("timing")
        r.securityState = resp.optString("securityState")
        r.security = resp.obj("securityDetails")
        resp.obj("headers")?.let { h -> h.keys().forEach { k -> r.responseHeaders[k] = h.optString(k) } }
        resp.obj("requestHeaders")?.let { h -> h.keys().forEach { k -> r.requestHeaders[k] = h.optString(k) } }
    }

    /** Fetches the response body; [cb] gets (text or base64, isBase64, error). */
    fun getBody(r: NetRequest, cb: (String?, Boolean, String?) -> Unit) {
        session.send("Network.getResponseBody", jsonOf("requestId" to r.id)) { reply ->
            val err = reply.cdpError()
            if (err != null) cb(null, false, err) else {
                val res = reply.result()
                cb(res.optString("body"), res.optBoolean("base64Encoded"), null)
            }
        }
    }

    fun getPostData(r: NetRequest, cb: (String?) -> Unit) {
        if (r.postData != null || !r.hasPostData) return cb(r.postData)
        session.send("Network.getRequestPostData", jsonOf("requestId" to r.id)) { reply ->
            r.postData = reply.result().str("postData")
            cb(r.postData)
        }
    }

    /** Sends the request again from the page with the same method, headers and body. */
    fun replay(r: NetRequest, cb: (String?) -> Unit) {
        getPostData(r) { body ->
            val skip = setOf("host", "connection", "content-length", "cookie", "origin", "referer", "user-agent",
                "accept-encoding", "sec-fetch-mode", "sec-fetch-site", "sec-fetch-dest")
            val headers = JSONObject()
            r.requestHeaders.forEach { (k, v) -> if (k.lowercase() !in skip && !k.startsWith(":")) headers.put(k, v) }
            val init = jsonOf("method" to r.method, "headers" to headers, "credentials" to "include")
            if (body != null && r.method != "GET" && r.method != "HEAD") init.put("body", body)
            val js = "fetch(" + JSONObject.quote(r.url) + "," + init + ").then(function(x){return x.status+' '+x.statusText})"
            session.send("Runtime.evaluate", jsonOf("expression" to js, "awaitPromise" to true, "returnByValue" to true,
                "userGesture" to true)) { reply ->
                cb(reply.cdpError() ?: reply.result().obj("exceptionDetails")?.optString("text")
                    ?: reply.result().obj("result")?.optString("value"))
            }
        }
    }

    fun curl(r: NetRequest, postData: String?): String {
        fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
        val sb = StringBuilder("curl ").append(q(r.url))
        if (r.method != "GET") sb.append(" \\\n  -X ").append(r.method)
        r.requestHeaders.forEach { (k, v) ->
            if (!k.startsWith(":") && k.lowercase() != "content-length") sb.append(" \\\n  -H ").append(q("$k: $v"))
        }
        if (postData != null) sb.append(" \\\n  --data-raw ").append(q(postData))
        return sb.append(" \\\n  --compressed").toString()
    }

    fun fetchSnippet(r: NetRequest, postData: String?): String {
        val headers = JSONObject()
        r.requestHeaders.forEach { (k, v) -> if (!k.startsWith(":")) headers.put(k, v) }
        val init = jsonOf("method" to r.method, "headers" to headers)
        if (postData != null) init.put("body", postData)
        return "fetch(" + JSONObject.quote(r.url) + ", " + init.toString(2) + ");"
    }
}
