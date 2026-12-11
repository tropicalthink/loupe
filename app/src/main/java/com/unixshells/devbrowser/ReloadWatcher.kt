package com.unixshells.devbrowser

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONTokener
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Reloads a tab when its HTML, scripts or stylesheets change on the server: polls the
 * page's same-origin resources and compares content hashes. Works with any static or
 * dev server, no HMR needed.
 */
class ReloadWatcher(private val onReload: (WebView) -> Unit) {
    companion object {
        private const val TAG = "ReloadWatcher"
        private const val INTERVAL_MS = 1500L
        private const val MAX_URLS = 40
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile var target: WebView? = null
        private set
    @Volatile private var urls: List<String> = emptyList()
    private val hashes = HashMap<String, String>()
    private var thread: Thread? = null

    fun watch(webView: WebView?) {
        target = webView
        synchronized(hashes) { hashes.clear() }
        urls = emptyList()
        if (webView != null) {
            collect(webView)
            if (thread?.isAlive != true) thread = Thread(::loop, "reload-watcher").apply { isDaemon = true; start() }
        }
    }

    /** Call when a page finishes loading, to rebuild the list of files to watch. */
    fun onPageFinished(webView: WebView) {
        if (webView !== target) return
        synchronized(hashes) { hashes.clear() }
        urls = emptyList()
        main.postDelayed({ if (webView === target) collect(webView) }, 500)
    }

    private fun collect(webView: WebView) {
        val js = "JSON.stringify([location.href].concat(performance.getEntriesByType('resource')" +
            ".filter(function(e){return ['script','link','css','other'].indexOf(e.initiatorType)>=0})" +
            ".map(function(e){return e.name})))"
        webView.evaluateJavascript(js) { raw ->
            try {
                val arr = JSONArray(JSONTokener(raw).nextValue() as String)
                val page = URL(arr.getString(0))
                if (page.protocol != "http" && page.protocol != "https") return@evaluateJavascript
                urls = (0 until arr.length()).map { arr.getString(it).substringBefore('#') }
                    .filter { u -> try { URL(u).let { it.host == page.host && it.port == page.port } } catch (e: Exception) { false } }
                    .filter { !it.contains("hot-update") && !it.contains("/@vite/") && !it.contains("sockjs") }
                    .distinct().take(MAX_URLS)
            } catch (e: Exception) {
                Log.d(TAG, "collect failed: ${e.message}")
            }
        }
    }

    private fun loop() {
        while (target != null) {
            val wv = target
            for (u in urls) {
                if (target !== wv) break
                val h = hash(u) ?: continue // server restarting: keep the old baseline
                val changed = synchronized(hashes) {
                    val old = hashes.put(u, h)
                    old != null && old != h
                }
                if (changed && wv != null) {
                    Log.d(TAG, "Changed: $u")
                    urls = emptyList()
                    main.post { if (target === wv) onReload(wv) }
                    break
                }
            }
            Thread.sleep(INTERVAL_MS)
        }
    }

    private fun hash(u: String): String? = try {
        val conn = URL(u).openConnection() as HttpURLConnection
        conn.connectTimeout = 2000
        conn.readTimeout = 3000
        conn.useCaches = false
        conn.setRequestProperty("Cache-Control", "no-cache")
        CookieManager.getInstance().getCookie(u)?.let { conn.setRequestProperty("Cookie", it) }
        try {
            if (conn.responseCode >= 400) null else {
                val md = MessageDigest.getInstance("SHA-1")
                conn.inputStream.use { ins ->
                    val buf = ByteArray(16384)
                    while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }
}
