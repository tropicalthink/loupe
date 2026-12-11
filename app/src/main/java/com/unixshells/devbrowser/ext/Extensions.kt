package com.unixshells.devbrowser.ext

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.dp
import com.unixshells.devbrowser.ui.hbox
import com.unixshells.devbrowser.ui.lp
import com.unixshells.devbrowser.ui.ripple
import com.unixshells.devbrowser.ui.sheet
import com.unixshells.devbrowser.ui.text
import com.unixshells.devbrowser.ui.tint
import com.unixshells.devbrowser.ui.toast
import com.unixshells.devbrowser.ui.vbox
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Connects [ExtensionHost] to Android WebViews: a message channel and a document-start
 * script on every view, request interception, hidden WebViews for background pages and
 * bottom sheets for popups and options pages.
 */
class Extensions(private val activity: Activity, private val tabs: TabAccess) {
    interface TabAccess {
        fun all(): List<ExtTab>
        fun create(url: String, active: Boolean): Int
        fun update(id: Int, url: String?, active: Boolean)
        fun reload(id: Int, bypassCache: Boolean)
        fun remove(id: Int)
    }

    private val main = Handler(Looper.getMainLooper())
    private val channels = ConcurrentHashMap<WebView, ExtChannel>()
    private val scripts = HashMap<WebView, ScriptHandler>()
    private val backgrounds = HashMap<String, WebView>()
    private val bgHost = FrameLayout(activity)
    private val io = Executors.newSingleThreadExecutor()
    private val http by lazy { OkHttpClient.Builder().callTimeout(90, TimeUnit.SECONDS).build() }

    /** Document-start scripts and message listeners need a recent Android System WebView. */
    val supported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)

    val host: ExtensionHost

    init {
        val loop = object : ExtLoop {
            override fun post(r: () -> Unit) { main.post(r) }
            override fun postDelayed(ms: Long, r: () -> Unit): () -> Unit {
                val run = Runnable(r)
                main.postDelayed(run, ms)
                return { main.removeCallbacks(run) }
            }
        }
        val runtime = activity.assets.open("loupe-ext/runtime.js").bufferedReader().use { it.readText() }
        host = ExtensionHost(File(activity.filesDir, "extensions"), browser(), loop, runtime)
        host.lang = Locale.getDefault().toLanguageTag()
        host.onBootstrapChanged = { channels.keys.forEach { installScript(it) } }
        bgHost.alpha = 0f
        activity.addContentView(bgHost, FrameLayout.LayoutParams(1, 1))
    }

    fun start() { if (supported) host.start() }

    private fun browser() = object : ExtBrowser {
        override fun tabs() = tabs.all()
        override fun createTab(url: String, active: Boolean) = tabs.create(url, active)
        override fun updateTab(id: Int, url: String?, active: Boolean) = tabs.update(id, url, active)
        override fun reloadTab(id: Int, bypassCache: Boolean) = tabs.reload(id, bypassCache)
        override fun removeTab(id: Int) = tabs.remove(id)
        override fun startBackground(extId: String, url: String) = startBg(extId, url)
        override fun stopBackground(extId: String) = stopBg(extId)
        override fun openExtensionPage(extId: String, url: String, kind: String) { main.post { openPage(extId, url, kind) } }
        override fun notify(extId: String, title: String, message: String) {
            activity.toast(listOf(title, message).filter { it.isNotBlank() }.joinToString(": "))
        }
    }

    // ---------------------------------------------------------------- views

    /** Wires a tab's WebView; call before it loads anything. */
    fun attachTab(tabId: Int, view: WebView) {
        if (!supported) return
        attach(view, host.openChannel(ExtChannel.Kind.TAB, tabId))
    }

    fun tabClosed(tabId: Int, view: WebView) {
        detach(view)
        if (supported) host.tabRemoved(tabId)
    }

    private fun attach(view: WebView, ch: ExtChannel) {
        channels[view] = ch
        WebViewCompat.addWebMessageListener(view, "__loupeExt", setOf("*")) { _, message, sourceOrigin, _, reply ->
            val data = message.data ?: return@addWebMessageListener
            host.onMessage(ch, sourceOrigin.toString(), data) { json -> try { reply.postMessage(json) } catch (e: Exception) { } }
        }
        ch.evaluate = { code, cb -> view.evaluateJavascript(code) { cb(it) } }
        installScript(view)
    }

    private fun detach(view: WebView) {
        scripts.remove(view)?.remove()
        channels.remove(view)?.let { host.closeChannel(it) }
    }

    private fun installScript(view: WebView) {
        scripts.remove(view)?.remove()
        if (!host.hasEnabled) return
        try { scripts[view] = WebViewCompat.addDocumentStartJavaScript(view, host.bootstrap(), setOf("*")) } catch (e: Exception) { Log.w(TAG, "document-start script", e) }
    }

    /** For WebViewClient.shouldInterceptRequest; safe on WebView's network threads. */
    fun intercept(view: WebView?, req: WebResourceRequest): WebResourceResponse? {
        if (!supported) return null
        val ch = view?.let { channels[it] }
        val h = req.requestHeaders ?: emptyMap()
        fun header(name: String) = h[name] ?: h.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        return when (val d = host.intercept(req.url.toString(), req.method ?: "GET", req.isForMainFrame, header("Accept"), header("Sec-Fetch-Dest"), ch)) {
            is Intercept.Pass -> null
            is Intercept.Block -> WebResourceResponse("text/plain", "utf-8", 403, "Blocked by an extension", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            is Intercept.Serve -> {
                val text = d.mime.startsWith("text/") || d.mime.contains("json") || d.mime.contains("javascript") || d.mime.contains("xml")
                val reason = when (d.status) { 200 -> "OK"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Status" }
                WebResourceResponse(d.mime, if (text) "utf-8" else null, d.status, reason, d.headers, ByteArrayInputStream(d.body))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun extensionView(kind: ExtChannel.Kind, extId: String, onClose: () -> Unit = {}): WebView = WebView(activity).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.mediaPlaybackRequiresUserGesture = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        setBackgroundColor(0)
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = intercept(view, request)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                if (ExtensionHost.extensionOf(url) == extId) return false
                if (!request.isForMainFrame) return false
                tabs.create(url, true)
                onClose()
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean { Log.d(TAG, "[$extId] ${m.message()} (${m.sourceId()}:${m.lineNumber()})"); return true }
            override fun onCloseWindow(window: WebView) = onClose()
        }
        attach(this, host.openChannel(kind, -1, extId))
    }

    private fun startBg(extId: String, url: String) {
        if (!supported) return
        stopBg(extId)
        val wv = extensionView(ExtChannel.Kind.BACKGROUND, extId)
        bgHost.addView(wv, FrameLayout.LayoutParams(1, 1))
        backgrounds[extId] = wv
        wv.loadUrl(url)
    }

    private fun stopBg(extId: String) {
        val wv = backgrounds.remove(extId) ?: return
        detach(wv)
        bgHost.removeView(wv)
        wv.destroy()
    }

    // ---------------------------------------------------------------- UI

    fun iconOf(icon: Any?): Bitmap? = try {
        when (icon) {
            is File -> BitmapFactory.decodeFile(icon.path)
            is String -> Base64.decode(icon.substringAfter(','), Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            else -> null
        }
    } catch (e: Exception) { null }

    fun setIcon(view: ImageView, icon: Any?) {
        val bmp = iconOf(icon)
        if (bmp != null) { view.setImageBitmap(bmp); view.imageTintList = null }
        else { view.setImageResource(R.drawable.ic_extension); view.tint(Pal.MUTED) }
    }

    /** The toolbar action: its popup in a sheet, or onClicked when it has none. */
    fun openAction(extId: String, tabId: Int) {
        val url = host.popupUrl(extId)
        if (url != null) openPage(extId, url, "popup") else host.actionClicked(extId, tabId)
    }

    fun openPage(extId: String, url: String, kind: String = "options") {
        if (!supported) return
        val inst = host.installed().firstOrNull { it.id == extId } ?: return
        lateinit var dialog: BottomSheetDialog
        val popup = kind == "popup"
        val wv = extensionView(if (popup) ExtChannel.Kind.POPUP else ExtChannel.Kind.PAGE, extId) { if (dialog.isShowing) dialog.dismiss() }
        val screen = activity.resources.displayMetrics.heightPixels
        val box = activity.vbox {
            addView(activity.hbox {
                setPadding(dp(20), 0, dp(10), dp(8))
                addView(ImageView(activity).also { setIcon(it, inst.pkg.iconFile()) }, lp(dp(22), dp(22)))
                addView(activity.text(inst.pkg.shortName, 15f, Pal.TEXT, bold = true, lines = 1).apply { setPadding(dp(12), 0, 0, 0) }, lp(0, com.unixshells.devbrowser.ui.WRAP, 1f))
                host.optionsUrl(extId)?.takeIf { popup }?.let { opts ->
                    addView(activity.text("Settings", 13f, Pal.ACCENT, bold = true).apply {
                        setPadding(dp(12), dp(8), dp(12), dp(8)); background = ripple(null, dp(16).toFloat())
                        setOnClickListener { dialog.dismiss(); openPage(extId, opts, "options") }
                    })
                }
            })
            addView(wv, lp(com.unixshells.devbrowser.ui.MATCH, if (popup) minOf(dp(560), (screen * 0.7).toInt()) else (screen * 0.86).toInt()))
        }
        dialog = activity.sheet(box, fullHeight = !popup)
        dialog.behavior.isDraggable = false
        dialog.setOnDismissListener { detach(wv); (wv.parent as? ViewGroup)?.removeView(wv); wv.destroy() }
        wv.loadUrl(url)
    }

    // ---------------------------------------------------------------- installing

    /** Chrome Web Store id from a store URL (or a bare id). */
    fun storeId(s: String): String? = Regex("(?:^|/)([a-p]{32})(?:[/?#]|$)").find(s.trim())?.groupValues?.get(1)

    fun isStorePage(url: String) = (url.contains("chromewebstore.google.com/detail/") || url.contains("chrome.google.com/webstore/detail/")) && storeId(url) != null

    private fun chromeMajor(): String = WebViewCompat.getCurrentWebViewPackage(activity)?.versionName?.substringBefore('.') ?: "131"

    fun installFromStore(id: String, done: (ExtensionRegistry.Installed?, String?) -> Unit) {
        val url = "https://clients2.google.com/service/update2/crx?response=redirect&prodversion=" + chromeMajor() +
            ".0&acceptformat=crx2,crx3&x=id%3D" + id + "%26installsource%3Dondemand%26uc"
        io.execute {
            try {
                val bytes = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("The store answered " + r.code)
                    r.body?.bytes() ?: throw IllegalStateException("Empty download")
                }
                if (bytes.size < 100) throw IllegalStateException("That extension isn't available for download")
                installBytes(bytes, done)
            } catch (e: Exception) {
                main.post { done(null, e.message ?: "Download failed") }
            }
        }
    }

    fun installFromUri(uri: Uri, done: (ExtensionRegistry.Installed?, String?) -> Unit) {
        io.execute {
            try {
                val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException("Couldn't read the file")
                installBytes(bytes, done)
            } catch (e: Exception) {
                main.post { done(null, e.message ?: "Couldn't install") }
            }
        }
    }

    private fun installBytes(bytes: ByteArray, done: (ExtensionRegistry.Installed?, String?) -> Unit) {
        val inst = host.registry.install(bytes)
        val mv = inst.pkg.manifestVersion
        main.post {
            host.adopt(inst)
            done(inst, if (mv < 2) "Unsupported manifest version" else null)
        }
    }

    companion object {
        private const val TAG = "LoupeExt"
        const val UBO_LITE = "ddkjiahejlhfcafbddmgiahcphecmpfh"
    }
}
