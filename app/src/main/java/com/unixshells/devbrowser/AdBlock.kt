package com.unixshells.devbrowser

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.text.format.DateUtils
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in ad and tracker blocking: requests to hosts on a blocklist are answered with an empty
 * response before they reach the network. The list is a hosts file downloaded to the device and
 * refreshed weekly; nothing is bundled, so the app does not redistribute it.
 */
object AdBlock {
    const val SOURCE = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
    private const val TAG = "AdBlock"
    private const val MAX_AGE_MS = 7 * DateUtils.DAY_IN_MILLIS
    private const val ALLOWED_KEY = "adblock_allowed_sites"

    @Volatile var enabled = true
    @Volatile private var hosts = HostSet.EMPTY
    @Volatile private var allowed: Set<String> = emptySet()
    private var prefs: SharedPreferences? = null
    private var file: File? = null
    private val busy = AtomicBoolean()

    private class Page(val host: String) { val blocked = AtomicInteger() }
    private val pages: MutableMap<WebView, Page> = Collections.synchronizedMap(WeakHashMap())

    /**
     * Loads the saved list and, with [update], downloads it when missing or stale. The private
     * window runs in its own process and passes false so only one process writes the file.
     */
    fun init(context: Context, update: Boolean = true) {
        val app = context.applicationContext
        val p = app.getSharedPreferences("devbrowser_settings", Context.MODE_PRIVATE)
        prefs = p
        enabled = p.getBoolean("block_ads", true)
        allowed = p.getStringSet(ALLOWED_KEY, emptySet())!!.toSet()
        if (file != null) return // already loaded in this process
        val f = File(app.filesDir, "adblock_hosts.txt")
        file = f
        if (!busy.compareAndSet(false, true)) return
        Thread({
            try {
                if (f.isFile) load(f)
                if (update && enabled && System.currentTimeMillis() - f.lastModified() > MAX_AGE_MS) download(f)
            } finally {
                busy.set(false)
            }
        }, "adblock").start()
    }

    /** Downloads the list now; [done] gets null on success or an error message, on a worker thread. */
    fun updateNow(done: (String?) -> Unit) {
        val f = file
        if (f == null || !busy.compareAndSet(false, true)) return done("Already updating")
        Thread({
            val err = try { download(f) } finally { busy.set(false) }
            done(err)
        }, "adblock").start()
    }

    private fun load(f: File) {
        try {
            hosts = f.useLines { HostSet.of(it) }
        } catch (e: Exception) {
            Log.w(TAG, "load", e)
        }
    }

    private fun download(f: File): String? = try {
        val client = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
        val tmp = File(f.path + ".tmp")
        val count = client.newCall(Request.Builder().url(SOURCE).build()).execute().use { res ->
            if (!res.isSuccessful) throw java.io.IOException("HTTP " + res.code)
            var n = 0
            tmp.bufferedWriter().use { out ->
                res.body!!.charStream().buffered().useLines { lines ->
                    HostSet.parse(lines).forEach { out.write(it); out.newLine(); n++ }
                }
            }
            n
        }
        // A truncated or replaced download must not wipe out a working list.
        if (count < 1000) { tmp.delete(); throw java.io.IOException("list has only $count hosts") }
        if (!tmp.renameTo(f)) throw java.io.IOException("could not save the list")
        load(f)
        null
    } catch (e: Exception) {
        Log.w(TAG, "download", e)
        e.message ?: "download failed"
    }

    /** One line for Settings: how big the list is and how old. */
    fun status(): String {
        val f = file
        return when {
            busy.get() && hosts.size == 0 -> "Downloading the blocklist…"
            f == null || !f.isFile -> "No blocklist yet. Tap to download."
            else -> "%,d hosts · updated %s · tap to update".format(hosts.size,
                DateUtils.getRelativeTimeSpanString(f.lastModified(), System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS))
        }
    }

    /** Call when a page commits in [view]; covers navigations that never hit [intercept] (back/forward cache). */
    fun pageStarted(view: WebView, url: String) {
        pages[view] = Page(Uri.parse(url).host?.lowercase().orEmpty())
    }

    fun blockedCount(view: WebView): Int = pages[view]?.blocked?.get() ?: 0

    fun isAllowed(host: String) = host.lowercase() in allowed

    /** Turns blocking off (or back on) for pages on [host]. */
    fun setAllowed(host: String, allow: Boolean) {
        val h = host.lowercase()
        allowed = if (allow) allowed + h else allowed - h
        prefs?.edit()?.putStringSet(ALLOWED_KEY, allowed)?.apply()
    }

    /** For WebViewClient.shouldInterceptRequest; runs on WebView's network threads. */
    fun intercept(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url
        val scheme = url.scheme
        if (scheme != "http" && scheme != "https") return null
        val host = url.host?.lowercase() ?: return null
        if (request.isForMainFrame) {
            // Never block a page the user navigated to; just note which site the tab is on.
            pages[view] = Page(host)
            return null
        }
        if (!enabled) return null
        val page = pages[view]
        if (page != null && (page.host == host || page.host in allowed)) return null
        if (host !in hosts) return null
        page?.blocked?.incrementAndGet()
        return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }
}
