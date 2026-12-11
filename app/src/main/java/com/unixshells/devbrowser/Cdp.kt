package com.unixshells.devbrowser

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Minimal Chrome DevTools Protocol client over a WebSocket. */
class CdpClient(
    wsUrl: String,
    private val onEvent: (method: String, params: JSONObject) -> Unit,
    private val onClosed: () -> Unit = {},
) {
    companion object {
        private const val TAG = "CdpClient"
        val http: OkHttpClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, (JSONObject) -> Unit>()
    @Volatile var isOpen = false
        private set

    // OkHttp queues sends made before the socket opens.
    private val ws: WebSocket = http.newWebSocket(Request.Builder().url(wsUrl).build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isOpen = true
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = try { JSONObject(text) } catch (e: Exception) { return }
                if (msg.has("id")) {
                    pending.remove(msg.getInt("id"))?.invoke(msg)
                } else if (msg.has("method")) {
                    try {
                        onEvent(msg.getString("method"), msg.optJSONObject("params") ?: JSONObject())
                    } catch (e: Exception) {
                        Log.e(TAG, "Event handler failed: ${e.message}")
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "CDP socket failed: ${t.message}")
                finish()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish()
        })

    private fun finish() {
        if (!isOpen && pending.isEmpty()) { onClosed(); return }
        isOpen = false
        val err = JSONObject().put("error", JSONObject().put("message", "connection closed"))
        pending.values.forEach { it(err) }
        pending.clear()
        onClosed()
    }

    /** Sends [method]; [cb] receives the whole reply, which has "result" or "error". */
    fun send(method: String, params: JSONObject = JSONObject(), cb: ((JSONObject) -> Unit)? = null) {
        val id = nextId.getAndIncrement()
        if (cb != null) pending[id] = cb
        val ok = ws.send(JSONObject().put("id", id).put("method", method).put("params", params).toString())
        if (!ok) pending.remove(id)?.invoke(
            JSONObject().put("error", JSONObject().put("message", "send failed"))
        )
    }

    fun close() {
        ws.close(1000, null)
    }
}

/** Helpers for finding CDP targets. */
object Cdp {
    private const val TAG = "Cdp"

    fun getJson(url: String): String {
        val req = Request.Builder().url(url).build()
        CdpClient.http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code}")
            return resp.body?.string() ?: ""
        }
    }

    /**
     * Picks the page target for the active tab: the visible WebView that isn't the
     * DevTools frontend, preferring one whose URL matches [tabUrl].
     */
    fun findActivePage(cdpPort: Int, tabUrl: String, devtoolsPort: Int): String? {
        val pages = JSONArray(getJson("http://127.0.0.1:$cdpPort/json"))
        val all = (0 until pages.length()).map { pages.getJSONObject(it) }
            .filter { it.optString("type") == "page" }
            .filter { !it.optString("url").contains(":$devtoolsPort/") }
        fun visible(o: JSONObject) = try {
            JSONObject(o.optString("description")).optBoolean("visible")
        } catch (e: Exception) { false }
        val vis = all.filter { visible(it) }
        val pick = vis.firstOrNull { it.optString("url") == tabUrl }
            ?: vis.firstOrNull { it.optString("url") != "about:blank" || tabUrl == "about:blank" }
            ?: all.firstOrNull { it.optString("url") == tabUrl }
            ?: all.firstOrNull()
        Log.d(TAG, "Active page for $tabUrl: ${pick?.optString("id")}")
        return pick?.optString("id")
    }
}
