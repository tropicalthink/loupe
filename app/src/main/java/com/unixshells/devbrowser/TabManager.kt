package com.unixshells.devbrowser

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.os.Message
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError

data class Tab(
    val id: Int,
    val webView: WebView,
    var title: String = "New Tab",
    var url: String = "about:blank",
    var favicon: Bitmap? = null,
    /** Set for restored tabs; loaded the first time the tab is shown. */
    var pendingUrl: String? = null,
    /** Saved navigation state for a restored tab; applied instead of [pendingUrl] when usable. */
    var pendingState: android.os.Bundle? = null,
    var progress: Int = 100,
    var loading: Boolean = false,
    val console: MutableList<ConsoleEntry> = mutableListOf(),
)

interface TabListener {
    fun onTabChanged(tab: Tab)
    fun onTabListChanged()
    fun onPageStarted(tab: Tab)
    fun onPageFinished(tab: Tab)
    fun onProgress(tab: Tab)
    fun onTitle(tab: Tab)
    fun onConsole(tab: Tab)
    fun onTabClosed(tab: Tab)
    fun onLongPress(tab: Tab, hit: WebView.HitTestResult): Boolean
    fun onFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean
    fun onPermissionRequest(request: PermissionRequest)
    fun onGeolocationPrompt(origin: String, callback: GeolocationPermissions.Callback)
    fun onShowFullscreen(view: View, callback: WebChromeClient.CustomViewCallback)
    fun onHideFullscreen()
    fun onHttpAuthRequest(handler: HttpAuthHandler, host: String, realm: String)
    fun onSslError(handler: SslErrorHandler, error: SslError)
}

class TabManager(private val context: Context, private val listener: TabListener) {
    companion object {
        private const val TAG = "TabManager"
        private const val CONSOLE_LIMIT = 500
        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    private val tabs = mutableListOf<Tab>()
    private var activeTabIndex = -1
    private var nextId = 0
    var isDesktopMode = true
        private set
    var customUserAgent: String = ""
    var javascriptEnabled: Boolean = true
    var blockImages: Boolean = false
    var blockThirdPartyCookies: Boolean = false
    var textZoom: Int = 100
    /** Called for each new tab before it loads anything (extensions attach here). */
    var onWebViewCreated: ((Tab) -> Unit)? = null
    /** Request interception (extensions); runs on WebView's network threads. */
    var interceptor: ((WebView, WebResourceRequest) -> android.webkit.WebResourceResponse?)? = null

    val activeTab: Tab? get() = tabs.getOrNull(activeTabIndex)
    val activeIndex: Int get() = activeTabIndex
    val tabCount: Int get() = tabs.size
    val allTabs: List<Tab> get() = tabs.toList()

    /**
     * Opens a tab. With [load] false the URL is only remembered and loads when the tab is
     * first shown, so restoring many tabs stays fast. [state] is a bundle from [saveState];
     * it brings back the tab's back/forward history and is only used with [load] false.
     */
    fun createTab(url: String = "about:blank", load: Boolean = true, activate: Boolean = true,
                  index: Int = tabs.size, state: android.os.Bundle? = null): Tab {
        // Page WebViews follow the system light/dark setting; the app chrome is always dark.
        val webView = WebView(android.view.ContextThemeWrapper(context, R.style.Theme_DevBrowser_Page))
        configureWebView(webView)
        val tab = Tab(id = nextId++, webView = webView, url = url)
        val at = index.coerceIn(0, tabs.size)
        tabs.add(at, tab)
        if (activeTabIndex >= at && activeTabIndex >= 0) activeTabIndex++
        onWebViewCreated?.invoke(tab)
        if (load) webView.loadUrl(url) else { tab.pendingUrl = url; tab.pendingState = state }
        if (activate) switchToTab(at) else webView.onPause()
        listener.onTabListChanged()
        return tab
    }

    /** Creates a tab for a window.open()/target=_blank popup without loading anything into it. */
    fun createPopupTab(activate: Boolean = true): Tab {
        val webView = WebView(android.view.ContextThemeWrapper(context, R.style.Theme_DevBrowser_Page))
        configureWebView(webView)
        val tab = Tab(id = nextId++, webView = webView, url = "about:blank")
        onWebViewCreated?.invoke(tab)
        tabs.add(tab)
        if (activate) switchToTab(tabs.size - 1) else webView.onPause()
        listener.onTabListChanged()
        return tab
    }

    fun closeTab(index: Int) {
        if (index < 0 || index >= tabs.size) return
        val wasActive = index == activeTabIndex
        val tab = tabs.removeAt(index)
        listener.onTabClosed(tab)
        tab.webView.destroy()

        if (tabs.isEmpty()) {
            activeTabIndex = -1
            createTab()
        } else if (wasActive) {
            activeTabIndex = -1
            switchToTab(minOf(index, tabs.size - 1))
        } else if (index < activeTabIndex) {
            activeTabIndex--
        }
        listener.onTabListChanged()
    }

    fun closeCurrentTab() {
        if (activeTabIndex >= 0) closeTab(activeTabIndex)
    }

    fun moveTab(from: Int, to: Int) {
        if (from == to || from !in tabs.indices || to !in tabs.indices) return
        val active = activeTab
        val tab = tabs.removeAt(from)
        tabs.add(to, tab)
        if (active != null) activeTabIndex = tabs.indexOf(active)
        listener.onTabListChanged()
    }

    fun switchToTab(index: Int) {
        if (index < 0 || index >= tabs.size) return
        val previous = activeTab
        activeTabIndex = index
        val tab = tabs[index]
        if (previous != null && previous !== tab) previous.webView.onPause()
        tab.webView.onResume()
        tab.pendingUrl?.let { url ->
            val state = tab.pendingState
            tab.pendingUrl = null
            tab.pendingState = null
            // restoreState returns null when the bundle is unusable (e.g. after a WebView update).
            if (state == null || tab.webView.restoreState(state) == null) tab.webView.loadUrl(url)
        }
        listener.onTabChanged(tab)
    }

    /** The tab's navigation state for [createTab], or null if it has none worth keeping. */
    fun saveState(tab: Tab): android.os.Bundle? {
        if (tab.pendingUrl != null) return tab.pendingState
        val bundle = android.os.Bundle()
        return bundle.takeIf { tab.webView.saveState(it) != null }
    }

    fun pauseAll() = tabs.forEach { it.webView.onPause() }

    fun resumeActive() = activeTab?.webView?.onResume()

    private fun userAgentFor(): String? = when {
        customUserAgent.isNotBlank() -> customUserAgent
        isDesktopMode -> DESKTOP_USER_AGENT
        else -> null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = javascriptEnabled
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(true)
            blockNetworkImage = blockImages
            textZoom = this@TabManager.textZoom
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            userAgentString = userAgentFor()
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, !blockThirdPartyCookies)
        // Background tabs give up renderer priority so the OS can reclaim them first.
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)

        webView.setOnLongClickListener { v ->
            val tab = findTabByWebView(v as WebView) ?: return@setOnLongClickListener false
            listener.onLongPress(tab, v.hitTestResult)
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                findTabByWebView(view)?.let { tab ->
                    tab.url = url
                    tab.loading = true
                    tab.console.clear()
                    AdBlock.pageStarted(view, url)
                    listener.onPageStarted(tab)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                findTabByWebView(view)?.let { tab ->
                    tab.url = url
                    tab.loading = false
                    listener.onPageFinished(tab)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // Catches pushState navigations in single-page apps.
                findTabByWebView(view)?.let { tab ->
                    if (tab.url != url) {
                        tab.url = url
                        listener.onTitle(tab)
                    }
                }
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) =
                AdBlock.intercept(view, request) ?: interceptor?.invoke(view, request)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame == false) return
                val url = request.url?.toString() ?: return
                if (!url.startsWith("http://") && !url.startsWith("https://")) return
                view.loadDataWithBaseURL(url, ErrorPage.html(url, error.errorCode, error.description),
                    "text/html", "utf-8", url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return false
                if (scheme in listOf("http", "https", "about", "data", "javascript", "file", "content", "blob")) return false
                // intent:, mailto:, tel: and app links go to other apps.
                return try {
                    val intent = if (scheme == "intent") {
                        android.content.Intent.parseUri(request.url.toString(), android.content.Intent.URI_INTENT_SCHEME)
                    } else {
                        android.content.Intent(android.content.Intent.ACTION_VIEW, request.url)
                    }
                    intent.addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                    intent.component = null
                    intent.selector = null
                    context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                } catch (e: Exception) {
                    true
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // Without this, a crashed or killed page renderer takes the whole app down.
                val index = tabs.indexOfFirst { it.webView === view }
                if (index < 0) return true
                val tab = tabs[index]
                Log.w(TAG, "Renderer gone for ${tab.url} (crash=${detail.didCrash()})")
                val wasActive = index == activeTabIndex
                tabs.removeAt(index)
                if (activeTabIndex > index) activeTabIndex--
                view.destroy()
                activeTabIndex = if (wasActive) -1 else activeTabIndex
                createTab(tab.url, load = wasActive, activate = wasActive, index = index)
                return true
            }

            override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler,
                                                   host: String, realm: String) {
                listener.onHttpAuthRequest(handler, host, realm)
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                listener.onSslError(handler, error)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                findTabByWebView(view)?.let { tab ->
                    tab.title = title?.takeIf { it.isNotBlank() } ?: tab.url
                    listener.onTitle(tab)
                }
            }

            override fun onReceivedIcon(view: WebView, icon: Bitmap?) {
                findTabByWebView(view)?.let { tab -> tab.favicon = icon }
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                findTabByWebView(view)?.let { tab ->
                    tab.progress = newProgress
                    listener.onProgress(tab)
                }
            }

            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                val tab = findTabByWebView(webView) ?: return false
                val src = msg.sourceId()?.takeIf { it.isNotBlank() }
                    ?.let { "${it.substringAfterLast('/')}:${msg.lineNumber()}" } ?: ""
                tab.console.add(ConsoleEntry(msg.messageLevel(), msg.message(), src))
                if (tab.console.size > CONSOLE_LIMIT) tab.console.removeAt(0)
                listener.onConsole(tab)
                return false
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>,
                                           params: FileChooserParams): Boolean =
                listener.onFileChooser(callback, params)

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean,
                                        resultMsg: Message): Boolean {
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val tab = createPopupTab(activate = isUserGesture || isDialog)
                transport.webView = tab.webView
                resultMsg.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                listener.onPermissionRequest(request)
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String, callback: GeolocationPermissions.Callback
            ) {
                listener.onGeolocationPrompt(origin, callback)
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                listener.onShowFullscreen(view, callback)
            }

            override fun onHideCustomView() {
                listener.onHideFullscreen()
            }
        }
    }

    private fun findTabByWebView(webView: WebView): Tab? = tabs.find { it.webView === webView }

    fun updateDesktopMode(enabled: Boolean, reload: Boolean = true) {
        isDesktopMode = enabled
        applyUserAgent()
        if (reload) activeTab?.webView?.reload()
    }

    fun applyUserAgent() {
        val ua = userAgentFor()
        tabs.forEach { it.webView.settings.userAgentString = ua }
    }

    fun destroyAll() {
        tabs.forEach { it.webView.destroy() }
        tabs.clear()
        activeTabIndex = -1
    }
}
