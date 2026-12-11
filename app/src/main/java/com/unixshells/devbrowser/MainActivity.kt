package com.unixshells.devbrowser

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.json.JSONArray
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.SheetAction
import com.unixshells.devbrowser.ui.actions
import com.unixshells.devbrowser.ui.divider
import com.unixshells.devbrowser.ui.hbox
import com.unixshells.devbrowser.ui.lp
import com.unixshells.devbrowser.ui.ripple
import com.unixshells.devbrowser.ui.rounded
import com.unixshells.devbrowser.ui.rowBg
import com.unixshells.devbrowser.ui.sheet
import com.unixshells.devbrowser.ui.text
import com.unixshells.devbrowser.ui.tint
import com.unixshells.devbrowser.ui.vbox
import com.unixshells.devbrowser.ui.WRAP
import com.unixshells.devbrowser.inspector.ui.InspectorHost
import com.unixshells.devbrowser.inspector.ui.InspectorView
import org.json.JSONObject
import java.net.InetAddress
import kotlin.math.abs

class MainActivity : AppCompatActivity(), TabListener {

    companion object {
        private const val TAG = "DevBrowser"
        private const val CDP_HTTP_PORT = 9222
        private const val CDP_WS_PORT = 9223
        private const val DEVTOOLS_PORT = 9224
        private const val ACCENT = "#5AB0FF"
        private const val ICON = "#9AA0A6"
    }

    // Views
    private lateinit var browserContainer: FrameLayout
    private lateinit var devtoolsWebView: WebView
    private lateinit var inspector: InspectorView
    private lateinit var urlBar: TextView
    private lateinit var urlPill: View
    private lateinit var securityIcon: ImageView
    private lateinit var contentLayout: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var btnRefresh: ImageButton
    private lateinit var btnBack: ImageButton
    private lateinit var btnDevTools: ImageButton
    private lateinit var consoleBadge: TextView
    private lateinit var tabCount: TextView
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView

    // State
    private lateinit var prefs: SharedPreferences
    private lateinit var store: Store
    private lateinit var tabManager: TabManager
    private lateinit var devSession: DevSession
    private lateinit var watcher: ReloadWatcher
    private lateinit var extensions: com.unixshells.devbrowser.ext.Extensions
    private val pickExtension = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        toast("Installing…")
        extensions.installFromUri(uri) { inst, err -> toast(inst?.let { "Added " + it.pkg.name } ?: ("Couldn't install: " + err)) }
    }
    private var cdpBridge: CDPBridge? = null
    private var devToolsServer: DevToolsServer? = null
    private var isDevToolsVisible = false
    private var isDevToolsMaximized = false
    private var remoteDevToolsUrl: String? = null
    private var dockMode = DockMode.BOTTOM
    private var currentSplit = 0.5f
    private val closedTabs = ArrayDeque<String>()
    private var watchedTabId: Int? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var pendingPermission: PermissionRequest? = null
    private var pendingGeolocation: Pair<String, GeolocationPermissions.Callback>? = null
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    // Native inspector: one protocol session per tab, created on demand.
    private val sessions = HashMap<Int, InspectorSession>()
    private var connectingTab: Int? = null
    private val sessionCallbacks = mutableListOf<(InspectorSession) -> Unit>()
    private var webPanel = false
    private var currentPanel = "elements"
    private val thumbs = HashMap<Int, Bitmap>()

    enum class DockMode { BOTTOM, RIGHT }

    private var welcome: WelcomeSheet? = null
    private val defaultBrowserLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (DefaultBrowser.isDefault(this)) toast("Loupe is now your default browser")
        welcome?.render()
    }

    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCallback = null
    }

    private val webPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val permission = pendingPermission
        val geo = pendingGeolocation
        pendingPermission = null
        pendingGeolocation = null
        if (permission != null) {
            try {
                if (result.values.all { it }) permission.grant(permission.resources) else permission.deny()
            } catch (e: Exception) {
                Log.w(TAG, "Permission request was already handled: ${e.message}")
            }
        } else if (geo != null) {
            geo.second.invoke(geo.first, result.values.any { it }, false)
        }
    }

    private val exportBookmarksLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        uri ?: return@registerForActivityResult
        val data = store.exportBookmarks()
        Thread {
            val ok = try {
                contentResolver.openOutputStream(uri)?.use { it.write(data.toByteArray()) }
                true
            } catch (e: Exception) {
                false
            }
            runOnUiThread { toast(if (ok) "Bookmarks exported" else "Export failed") }
        }.start()
    }

    private val importBookmarksLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        Thread {
            val text = try {
                contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                val added = try {
                    if (text == null) -1 else store.importBookmarks(text)
                } catch (e: Exception) {
                    -1
                }
                toast(if (added >= 0) "Imported $added bookmarks" else "Import failed")
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("devbrowser_settings", Context.MODE_PRIVATE)
        store = Store.get(this)

        findViews()
        setupWindowInsets()
        tabManager = TabManager(this, this)
        tabManager.updateDesktopMode(prefs.getBoolean("desktop_mode_default", true), reload = false)
        setupExtensions()
        setupDevToolsWebView()
        setupToolbar()
        setupFindInPage()
        setupDividerDrag()
        setupBack()

        WebView.setWebContentsDebuggingEnabled(true)
        startServers()

        devSession = DevSession(prefs, { cdpPort() }, DEVTOOLS_PORT) {
            (browserContainer.width / resources.displayMetrics.density).toInt()
        }
        watcher = ReloadWatcher { wv -> wv.reload(); toast("Files changed, reloaded") }
        updateDevControlsIcon()

        AdBlock.init(this)
        applySettings()
        restoreSession()
        urlFromIntent(intent)?.let { tabManager.createTab(it) }
        if (tabManager.tabCount == 0) {
            tabManager.createTab("about:blank")
            urlBar.post { if (!showWelcomeOnce()) openPalette() }
        }
    }

    private fun cdpPort() = prefs.getInt("cdp_http_port", CDP_HTTP_PORT)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun setupWindowInsets() {
        val rootLayout = findViewById<LinearLayout>(R.id.rootLayout)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun findViews() {
        browserContainer = findViewById(R.id.browserContainer)
        devtoolsWebView = findViewById(R.id.devtoolsWebView)
        urlBar = findViewById(R.id.urlBar)
        urlPill = findViewById(R.id.urlPill)
        securityIcon = findViewById(R.id.securityIcon)
        contentLayout = findViewById(R.id.contentLayout)
        progressBar = findViewById(R.id.progressBar)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnBack = findViewById(R.id.btnBack)
        btnDevTools = findViewById(R.id.btnDevTools)
        consoleBadge = findViewById(R.id.consoleBadge)
        tabCount = findViewById(R.id.tabCount)
        findBar = findViewById(R.id.findBar)
        findInput = findViewById(R.id.findInput)
        findCount = findViewById(R.id.findCount)
    }

    // ─── Tab events ──────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    override fun onTabChanged(tab: Tab) {
        // Keep a preview of the tab we're leaving for the tab grid.
        (browserContainer.getChildAt(0) as? WebView)?.let { prev ->
            tabManager.allTabs.firstOrNull { it.webView === prev && it !== tab }?.let { captureThumb(it) }
        }
        browserContainer.removeAllViews()
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        browserContainer.addView(tab.webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setupDownloadListener(tab.webView)
        tab.webView.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { lastTouchX = e.x; lastTouchY = e.y }
            false
        }
        tab.webView.setFindListener { active, total, _ ->
            findCount.text = if (total > 0) "${active + 1}/$total" else "0/0"
        }
        renderUrl(tab.url)
        renderProgress(tab)
        updateNavButtons()
        refreshConsoleBadge()
        updateTabCount()
        watcher.watch(if (watchedTabId == tab.id) tab.webView else null)
        extEvent { tabActivated(tab.id) }
        devSession.attach(tab.webView.url ?: tab.url)
        inspector.bind(sessions[tab.id]?.takeIf { !it.closed })
        if (isDevToolsVisible && remoteDevToolsUrl == null) {
            ensureSession()
            if (webPanel) attachDevTools()
        }
    }

    override fun onTabListChanged() = updateTabCount()

    override fun onPageStarted(tab: Tab) {
        extEvent { tabUpdated(tab.id, JSONObject().put("status", "loading").put("url", tab.url)) }
        if (tab == tabManager.activeTab) {
            renderUrl(tab.url); renderProgress(tab); refreshConsoleBadge(); updateNavButtons()
        }
    }

    override fun onPageFinished(tab: Tab) {
        store.recordVisit(tab.url, tab.title)
        extEvent { tabUpdated(tab.id, JSONObject().put("status", "complete")) }
        if (tab == tabManager.activeTab) {
            renderUrl(tab.url); renderProgress(tab); updateNavButtons()
            preloadDevTools()
        }
        watcher.onPageFinished(tab.webView)
    }

    override fun onProgress(tab: Tab) {
        if (tab == tabManager.activeTab) renderProgress(tab)
    }

    override fun onTitle(tab: Tab) {
        extEvent { tabUpdated(tab.id, JSONObject().put("title", tab.title)) }
        store.recordVisit(tab.url, tab.title)
        if (tab == tabManager.activeTab) { renderUrl(tab.url); updateNavButtons() }
    }

    override fun onConsole(tab: Tab) {
        if (tab == tabManager.activeTab) refreshConsoleBadge()
    }

    override fun onTabClosed(tab: Tab) {
        if (isRestorable(tab.url)) {
            closedTabs.addLast(tab.url)
            if (closedTabs.size > 20) closedTabs.removeFirst()
        }
        if (watchedTabId == tab.id) { watchedTabId = null; watcher.watch(null) }
        sessions.remove(tab.id)?.close()
        thumbs.remove(tab.id)
        extensions.tabClosed(tab.id, tab.webView)
    }

    override fun onLongPress(tab: Tab, hit: WebView.HitTestResult): Boolean {
        // With DevTools open, long-press is "inspect this".
        if (isDevToolsVisible && remoteDevToolsUrl == null) {
            inspectAt(tab, lastTouchX, lastTouchY)
            return true
        }
        val x = lastTouchX
        val y = lastTouchY
        val link = hit.extra ?: return false
        val isImage = hit.type == WebView.HitTestResult.IMAGE_TYPE ||
            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        val isLink = hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
            hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
        if (!isImage && !isLink) return false
        tab.webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val options = mutableListOf<Pair<String, () -> Unit>>()
        options += "Open in new tab" to { tabManager.createTab(link); Unit }
        options += "Open in background tab" to {
            tabManager.createTab(link, load = false, activate = false); toast("Opened in background"); Unit
        }
        options += "Open in private tab" to { PrivateActivity.launch(this, link); Unit }
        options += "Open in another browser" to { openExternal(link); Unit }
        options += "Copy link" to { copy(link, "Link copied") }
        if (isImage) options += "Open image" to { tab.webView.loadUrl(link) }
        options += "Share link" to { share(link) }
        options += "Inspect element" to { inspectAt(tab, x, y) }
        AlertDialog.Builder(this)
            .setTitle(link.take(120))
            .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
            .show()
        return true
    }

    override fun onFileChooser(callback: ValueCallback<Array<Uri>>,
                               params: WebChromeClient.FileChooserParams): Boolean {
        fileCallback?.onReceiveValue(null)
        fileCallback = callback
        return try {
            fileChooser.launch(params.createIntent())
            true
        } catch (e: Exception) {
            fileCallback = null
            false
        }
    }

    override fun onPermissionRequest(request: PermissionRequest) {
        val host = request.origin?.host ?: "This site"
        val wanted = LinkedHashMap<String, String>()
        for (resource in request.resources) {
            when (resource) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> wanted[Manifest.permission.CAMERA] = "camera"
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> wanted[Manifest.permission.RECORD_AUDIO] = "microphone"
            }
        }
        val missing = wanted.keys.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        val label = if (wanted.isEmpty()) "a protected media feature"
            else wanted.values.joinToString(" and ")
        AlertDialog.Builder(this)
            .setTitle("Permission request")
            .setMessage("$host wants to use your $label.")
            .setPositiveButton("Allow") { _, _ ->
                if (missing.isEmpty()) request.grant(request.resources) else {
                    pendingPermission = request
                    webPermissionLauncher.launch(missing.toTypedArray())
                }
            }
            .setNegativeButton("Block") { _, _ -> request.deny() }
            .setOnCancelListener { request.deny() }
            .show()
    }

    override fun onGeolocationPrompt(origin: String, callback: GeolocationPermissions.Callback) {
        val host = Uri.parse(origin).host ?: origin
        AlertDialog.Builder(this)
            .setTitle("Location request")
            .setMessage("$host wants to know your location.")
            .setPositiveButton("Allow") { _, _ ->
                val perms = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                val missing = perms.filter {
                    checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) callback.invoke(origin, true, false) else {
                    pendingGeolocation = origin to callback
                    webPermissionLauncher.launch(missing.toTypedArray())
                }
            }
            .setNegativeButton("Block") { _, _ -> callback.invoke(origin, false, false) }
            .setOnCancelListener { callback.invoke(origin, false, false) }
            .show()
    }

    override fun onShowFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreenView != null) { callback.onCustomViewHidden(); return }
        fullscreenView = view
        fullscreenCallback = callback
        (view.parent as? ViewGroup)?.removeView(view)
        findViewById<ViewGroup>(android.R.id.content).addView(
            view, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        findViewById<View>(R.id.rootLayout).visibility = View.GONE
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onHideFullscreen() {
        val view = fullscreenView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        fullscreenView = null
        fullscreenCallback = null
        findViewById<View>(R.id.rootLayout).visibility = View.VISIBLE
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onHttpAuthRequest(handler: HttpAuthHandler, host: String, realm: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val user = EditText(this).apply { hint = "Username"; isSingleLine = true }
        val password = EditText(this).apply {
            hint = "Password"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(user)
        box.addView(password)
        AlertDialog.Builder(this)
            .setTitle(host)
            .setMessage(realm.ifBlank { "This site requires a username and password." })
            .setView(box)
            .setPositiveButton("Sign in") { _, _ ->
                handler.proceed(user.text.toString(), password.text.toString())
            }
            .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
            .setOnCancelListener { handler.cancel() }
            .show()
    }

    override fun onSslError(handler: SslErrorHandler, error: SslError) {
        val host = Uri.parse(error.url ?: "").host ?: error.url ?: "This site"
        val reason = when (error.primaryError) {
            SslError.SSL_EXPIRED -> "expired certificate"
            SslError.SSL_IDMISMATCH -> "certificate name mismatch"
            SslError.SSL_UNTRUSTED -> "untrusted certificate authority"
            SslError.SSL_NOTYETVALID -> "certificate not yet valid"
            else -> "invalid certificate"
        }
        AlertDialog.Builder(this)
            .setTitle("Certificate problem")
            .setMessage("$host presented an $reason.\n\nOnly continue if you trust this server, for example a local development server.")
            .setPositiveButton("Continue anyway") { _, _ -> handler.proceed() }
            .setNegativeButton("Cancel") { _, _ -> handler.cancel() }
            .setOnCancelListener { handler.cancel() }
            .show()
    }

    // ─── Keyboard ────────────────────────────────────────

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && handleShortcut(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun devToolsFocused(): Boolean =
        isDevToolsVisible && (devtoolsWebView.hasFocus() || inspector.hasFocus())

    private fun stepTab(delta: Int) {
        val n = tabManager.tabCount
        if (n < 2) return
        tabManager.switchToTab((tabManager.activeIndex + delta + n) % n)
    }

    private fun changeTextZoom(delta: Int) {
        val zoom = if (delta == 0) 100
            else (prefs.getInt("text_zoom", 100) + delta).coerceIn(50, 200)
        prefs.edit().putInt("text_zoom", zoom).apply()
        tabManager.textZoom = zoom
        tabManager.allTabs.forEach { it.webView.settings.textZoom = zoom }
        toast("Text zoom $zoom%")
    }

    private fun handleShortcut(event: KeyEvent): Boolean {
        val ctrl = event.isCtrlPressed
        val shift = event.isShiftPressed
        val alt = event.isAltPressed
        val webView = tabManager.activeTab?.webView
        fun reload(hard: Boolean) {
            val wv = webView ?: return
            if (hard) wv.clearCache(true)
            wv.reload()
        }
        if (ctrl) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_T -> {
                    if (shift) closedTabs.removeLastOrNull()?.let { tabManager.createTab(it) }
                    else { tabManager.createTab("about:blank"); urlBar.post { openPalette() } }
                    return true
                }
                KeyEvent.KEYCODE_N -> {
                    if (shift) PrivateActivity.launch(this@MainActivity, "about:blank")
                    else { tabManager.createTab("about:blank"); urlBar.post { openPalette() } }
                    return true
                }
                KeyEvent.KEYCODE_W -> { tabManager.closeCurrentTab(); return true }
                KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_K -> { openPalette(); return true }
                KeyEvent.KEYCODE_R -> { reload(shift); return true }
                KeyEvent.KEYCODE_H -> {
                    Library(this@MainActivity, store, 0) { loadInActiveTab(it) }.show()
                    return true
                }
                KeyEvent.KEYCODE_J -> { DownloadsSheet(this@MainActivity).show(); return true }
                KeyEvent.KEYCODE_O -> if (shift) {
                    Library(this@MainActivity, store, 1) { loadInActiveTab(it) }.show()
                    return true
                }
                KeyEvent.KEYCODE_D -> {
                    val url = currentUrl()
                    if (isRestorable(url)) {
                        toast(if (store.toggleBookmark(url, tabManager.activeTab?.title.orEmpty()))
                            "Bookmarked" else "Bookmark removed")
                    }
                    return true
                }
                KeyEvent.KEYCODE_F -> if (!devToolsFocused()) { showFindBar(); return true }
                KeyEvent.KEYCODE_I -> if (shift) { toggleDevTools(); return true }
                KeyEvent.KEYCODE_C -> if (shift) { startElementPicker(); return true }
                KeyEvent.KEYCODE_P -> if (shift) { openPalette(">"); return true }
                KeyEvent.KEYCODE_TAB -> { stepTab(if (shift) -1 else 1); return true }
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { changeTextZoom(10); return true }
                KeyEvent.KEYCODE_MINUS -> { changeTextZoom(-10); return true }
                KeyEvent.KEYCODE_0 -> { changeTextZoom(0); return true }
                in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> {
                    tabManager.switchToTab(event.keyCode - KeyEvent.KEYCODE_1)
                    return true
                }
            }
        }
        if (alt) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (webView?.canGoBack() == true) webView.goBack()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (webView?.canGoForward() == true) webView.goForward()
                    return true
                }
            }
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_F5 -> { reload(shift); return true }
            KeyEvent.KEYCODE_F12 -> { toggleDevTools(); return true }
            KeyEvent.KEYCODE_ESCAPE -> if (findBar.visibility == View.VISIBLE) {
                hideFindBar(); return true
            }
        }
        return false
    }

    // ─── Toolbar ─────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun setupToolbar() {
        btnBack.setOnClickListener { tabManager.activeTab?.webView?.let { if (it.canGoBack()) it.goBack() } }
        btnRefresh.setOnClickListener {
            val tab = tabManager.activeTab ?: return@setOnClickListener
            if (tab.loading) tab.webView.stopLoading() else tab.webView.reload()
        }
        btnRefresh.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            tabManager.activeTab?.webView?.apply { clearCache(true); reload() }
            toast("Hard reload"); true
        }
        btnDevTools.setOnClickListener { toggleDevTools() }
        btnDevTools.setOnLongClickListener { startElementPicker(); true }
        // The error badge on the DevTools button jumps straight to the Console.
        consoleBadge.setOnClickListener { openPanel("console") }
        findViewById<View>(R.id.btnTabs).setOnClickListener { openTabSwitcher() }
        findViewById<View>(R.id.btnTabs).setOnLongClickListener {
            tabManager.createTab("about:blank"); urlBar.post { openPalette() }; true
        }
        findViewById<View>(R.id.btnMenu).setOnClickListener { openMenu() }
        findViewById<View>(R.id.btnMenu).setOnLongClickListener { openPalette(">"); true }

        // URL pill: tap opens the omnibox, long-press copies the URL, swipe switches tabs.
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean { openPalette(); return true }
            override fun onLongPress(e: MotionEvent) {
                urlPill.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                copy(currentUrl(), "URL copied")
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null || abs(vx) < abs(vy) * 1.5f || abs(e2.x - e1.x) < dp(40)) return false
                val n = tabManager.tabCount
                if (n < 2) return false
                val next = (tabManager.activeIndex + (if (vx < 0) 1 else -1) + n) % n
                tabManager.switchToTab(next)
                return true
            }
        })
        urlPill.setOnTouchListener { _, e -> gestures.onTouchEvent(e) }
        securityIcon.setOnClickListener { showSiteInfo() }
    }

    private fun showSiteInfo() {
        val url = currentUrl()
        if (!isRestorable(url)) {
            toast("No site information for this page")
            return
        }
        SiteInfo(
            ctx = this,
            store = store,
            url = url,
            title = tabManager.activeTab?.title.orEmpty(),
            blockedAds = tabManager.activeTab?.webView?.let { AdBlock.blockedCount(it) } ?: 0,
            onReload = { tabManager.activeTab?.webView?.reload() },
            onClearData = { clearSiteData(url) },
            onViewSource = { viewPageSource() },
        ).show()
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = tabManager.activeTab?.webView
                when {
                    fullscreenView != null -> {
                        val callback = fullscreenCallback
                        if (callback != null) callback.onCustomViewHidden() else onHideFullscreen()
                    }
                    findBar.visibility == View.VISIBLE -> hideFindBar()
                    isDevToolsVisible && !webPanel && inspector.back() -> {}
                    isDevToolsMaximized -> setDevToolsMaximized(false)
                    isDevToolsVisible -> hideDevTools()
                    wv?.canGoBack() == true -> wv.goBack()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
    }

    private fun renderUrl(url: String) {
        val uri = Uri.parse(url)
        val host = uri.host
        if (url == "about:blank" || host.isNullOrEmpty()) {
            urlBar.text = if (url == "about:blank") "" else url
            securityIcon.setImageResource(R.drawable.ic_info)
            securityIcon.setColorFilter(Color.parseColor("#6B7078"))
            return
        }
        val sb = SpannableStringBuilder()
        if (uri.scheme == "http") {
            sb.append("http://")
            sb.setSpan(ForegroundColorSpan(Color.parseColor("#8A9099")), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val hostStart = sb.length
        sb.append(host)
        if (uri.port != -1) sb.append(":").append(uri.port.toString())
        sb.setSpan(StyleSpan(Typeface.BOLD), hostStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val rest = (uri.encodedPath ?: "").let { if (it == "/") "" else it } +
            (uri.encodedQuery?.let { "?$it" } ?: "")
        if (rest.isNotEmpty()) {
            val s = sb.length
            sb.append(rest)
            sb.setSpan(ForegroundColorSpan(Color.parseColor("#8A9099")), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        urlBar.text = sb
        val secure = uri.scheme == "https"
        val local = UrlInput.isLocalHost(host)
        securityIcon.setImageResource(if (secure) R.drawable.ic_lock else R.drawable.ic_info)
        securityIcon.setColorFilter(Color.parseColor(when {
            secure -> "#4ADE80"
            local -> "#8A9099"
            else -> "#FFB547"
        }))
    }

    private fun renderProgress(tab: Tab) {
        if (tab.loading && tab.progress < 100) {
            progressBar.visibility = View.VISIBLE
            progressBar.setProgress(tab.progress, true)
            btnRefresh.setImageResource(R.drawable.ic_close)
        } else {
            progressBar.visibility = View.INVISIBLE
            btnRefresh.setImageResource(R.drawable.ic_refresh)
        }
    }

    private fun updateNavButtons() {
        val wv = tabManager.activeTab?.webView
        btnBack.alpha = if (wv?.canGoBack() == true) 1f else 0.35f
    }

    private fun updateTabCount() {
        val n = tabManager.tabCount
        tabCount.text = if (n > 99) ":D" else n.toString()
    }

    fun refreshConsoleBadge() {
        val log = tabManager.activeTab?.console ?: emptyList()
        val errors = log.count { it.level == ConsoleMessage.MessageLevel.ERROR }
        val warnings = log.count { it.level == ConsoleMessage.MessageLevel.WARNING }
        val n = if (errors > 0) errors else warnings
        if (n == 0) {
            consoleBadge.visibility = View.GONE
        } else {
            consoleBadge.visibility = View.VISIBLE
            consoleBadge.text = if (n > 99) "99+" else n.toString()
            consoleBadge.background.mutate().setTint(Color.parseColor(if (errors > 0) "#FF6B6B" else "#FFB547"))
        }
    }

    private fun updateDevControlsIcon() {
        findViewById<View>(R.id.menuDot).visibility = if (devSession.state.isActive) View.VISIBLE else View.GONE
    }

    // ─── Tab switcher ────────────────────────────────────

    private fun openTabSwitcher() {
        captureThumb(tabManager.activeTab)
        TabGrid(this, tabManager, thumbs) { tabManager.createTab("about:blank"); urlBar.post { openPalette() } }.show()
    }

    /** Draws a small top-of-page preview of [tab] for the tab grid. */
    private fun captureThumb(tab: Tab?) {
        val wv = tab?.webView ?: return
        if (wv.width == 0 || wv.height == 0 || !wv.isAttachedToWindow) return
        try {
            val scale = 0.4f
            val w = (wv.width * scale).toInt()
            val h = minOf((wv.height * scale).toInt(), (w * 1.35f).toInt())
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
            wv.draw(canvas)
            thumbs[tab.id] = bmp
        } catch (e: Exception) { Log.w(TAG, "Thumbnail failed: ${e.message}") }
    }

    /** The main menu: quick actions on top, then page and developer tools. */
    private fun openMenu() {
        val tab = tabManager.activeTab
        val wv = tab?.webView
        val url = currentUrl()
        val web = isRestorable(url)
        val watching = tab != null && watchedTabId == tab.id
        val bookmarked = web && store.isBookmarked(url)
        lateinit var dialog: com.google.android.material.bottomsheet.BottomSheetDialog
        fun quick(icon: Int, label: String, on: Boolean = false, enabled: Boolean = true, run: () -> Unit) = vbox {
            gravity = Gravity.CENTER_HORIZONTAL
            alpha = if (enabled) 1f else 0.35f
            addView(ImageView(this@MainActivity).apply {
                setImageResource(icon)
                tint(if (on) Pal.ACCENT else Pal.TEXT)
                scaleType = ImageView.ScaleType.CENTER
                background = ripple(rounded(if (on) Pal.ACCENT_BG else Pal.SURFACE2, dp(26).toFloat()), dp(26).toFloat())
                contentDescription = label
                setOnClickListener { if (enabled) { dialog.dismiss(); run() } }
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(text(label, 11.5f, Pal.MUTED, lines = 1).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) })
        }
        fun item(icon: Int, title: String, sub: String? = null, toggled: Boolean? = null, run: () -> Unit) = hbox {
            setPadding(dp(22), dp(11), dp(18), dp(11))
            background = rowBg()
            addView(ImageView(this@MainActivity).apply { setImageResource(icon); tint(if (toggled == true) Pal.ACCENT else Pal.MUTED) },
                LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(vbox {
                addView(text(title, 15f, Pal.TEXT))
                if (sub != null) addView(text(sub, 12f, Pal.FAINT, lines = 1).apply { setPadding(0, dp(2), 0, 0) })
            }, lp(0, WRAP, 1f).apply { marginStart = dp(20) })
            if (toggled != null) addView(text(if (toggled) "On" else "Off", 12f, if (toggled) Pal.ACCENT else Pal.FAINT, bold = true).apply {
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = rounded(if (toggled) Pal.ACCENT_BG else Pal.SURFACE2, dp(12).toFloat())
            })
            setOnClickListener { dialog.dismiss(); run() }
        }
        val box = vbox {
            setPadding(0, 0, 0, dp(10))
            addView(vbox {
                setPadding(dp(22), 0, dp(22), dp(14))
                addView(text(tab?.title?.ifBlank { null } ?: "New tab", 15f, Pal.TEXT, bold = true, lines = 1))
                if (web) addView(text(url, 12f, Pal.FAINT, lines = 1).apply { setPadding(0, dp(2), 0, 0) })
            })
            addView(hbox(Gravity.TOP) {
                setPadding(dp(8), 0, dp(8), dp(14))
                listOf(
                    quick(R.drawable.ic_forward, "Forward", enabled = wv?.canGoForward() == true) { wv?.goForward() },
                    quick(R.drawable.ic_refresh, "Hard reload", enabled = web) { wv?.clearCache(true); wv?.reload(); toast("Hard reload") },
                    quick(R.drawable.ic_search, "Find", enabled = web) { showFindBar() },
                    quick(if (bookmarked) R.drawable.ic_star else R.drawable.ic_star_border, if (bookmarked) "Saved" else "Bookmark",
                        on = bookmarked, enabled = web) {
                        toast(if (store.toggleBookmark(url, tab?.title.orEmpty())) "Bookmarked" else "Bookmark removed")
                    },
                    quick(R.drawable.ic_share, "Share", enabled = web) { share(url) },
                ).forEach { addView(it, lp(0, WRAP, 1f)) }
            })
            val acts = if (extensions.supported && tab != null) extensions.host.actions(tab.id) else emptyList()
            if (acts.isNotEmpty()) addView(HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                addView(hbox(Gravity.TOP) {
                    setPadding(dp(12), 0, dp(12), dp(14))
                    acts.forEach { a ->
                        addView(vbox {
                            gravity = Gravity.CENTER_HORIZONTAL
                            alpha = if (a.enabled) 1f else 0.4f
                            addView(FrameLayout(this@MainActivity).apply {
                                addView(ImageView(this@MainActivity).apply {
                                    extensions.setIcon(this, a.icon)
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                    setPadding(dp(13), dp(13), dp(13), dp(13))
                                    background = ripple(rounded(Pal.SURFACE2, dp(26).toFloat()), dp(26).toFloat())
                                    contentDescription = a.title
                                    setOnClickListener { dialog.dismiss(); extensions.openAction(a.extId, tab!!.id) }
                                }, FrameLayout.LayoutParams(dp(52), dp(52)))
                                if (a.badge.isNotEmpty()) addView(text(a.badge, 10f, Color.WHITE, bold = true).apply {
                                    gravity = Gravity.CENTER; minWidth = dp(18); setPadding(dp(5), 0, dp(5), 0)
                                    background = rounded(Color.parseColor(a.badgeColor.takeIf { it.startsWith("#") } ?: "#5AB0FF"), dp(9).toFloat())
                                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, dp(18), Gravity.TOP or Gravity.END))
                            }, LinearLayout.LayoutParams(dp(60), dp(56)))
                            addView(text(a.name, 11.5f, Pal.MUTED, lines = 1).apply {
                                gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0); maxWidth = dp(76)
                                ellipsize = TextUtils.TruncateAt.END
                            })
                        }, LinearLayout.LayoutParams(dp(76), WRAP))
                    }
                })
            })
            addView(divider())
            if (extensions.supported && extensions.isStorePage(url)) addView(item(R.drawable.ic_extension, "Add to Loupe",
                "Install this extension from the Chrome Web Store", toggled = null) { openExtensions() })
            addView(item(R.drawable.ic_pick, "Inspect element", "Tap anything on the page") { startElementPicker() })
            addView(item(R.drawable.ic_tune, "Device & network",
                if (devSession.state.isActive) "Emulation is on" else "Viewport, throttling, dark mode, overrides",
                toggled = if (devSession.state.isActive) true else null) { openDevControls() })
            addView(item(R.drawable.ic_console, "Quick console", "Run JavaScript without opening DevTools") { openConsole() })
            addView(item(R.drawable.ic_camera, "Screenshot", "Visible area or full page") {
                actions("Screenshot", listOf(SheetAction("Visible area") { screenshot(false) }, SheetAction("Full page") { screenshot(true) }))
            })
            addView(item(R.drawable.ic_history, "History", "Pages you've visited") {
                Library(this@MainActivity, store, 0) { loadInActiveTab(it) }.show()
            })
            addView(item(R.drawable.ic_star, "Bookmarks", "Saved pages") {
                Library(this@MainActivity, store, 1) { loadInActiveTab(it) }.show()
            })
            addView(item(R.drawable.ic_file, "Downloads", "Files downloaded from the web") {
                DownloadsSheet(this@MainActivity).show()
            })
            if (web) addView(item(R.drawable.ic_file, "Print / Save as PDF",
                "Print this page or export a PDF") { printPage() })
            if (web) addView(item(R.drawable.ic_lock, "Site information",
                "Security, cookies and site data") { showSiteInfo() })
            if (web) addView(item(R.drawable.ic_delete, "Clear site data",
                "Cookies, storage and caches for this site") { clearSiteData(url) })
            addView(item(R.drawable.ic_desktop, "Desktop site", toggled = tabManager.isDesktopMode) {
                tabManager.updateDesktopMode(!tabManager.isDesktopMode)
                prefs.edit().putBoolean("desktop_mode_default", tabManager.isDesktopMode).apply()
            })
            addView(item(R.drawable.ic_replay, "Auto-reload", "Reload when the page's files change", toggled = watching) {
                if (tab == null) return@item
                if (watching) { watchedTabId = null; watcher.watch(null); toast("Auto-reload off") }
                else { watchedTabId = tab.id; watcher.watch(tab.webView); toast("Watching this page's files") }
            })
            addView(item(R.drawable.ic_extension, "Extensions", extensionsSubtitle()) { openExtensions() })
            addView(divider())
            addView(item(R.drawable.ic_add, "New tab") { tabManager.createTab("about:blank"); urlBar.post { openPalette() } })
            addView(item(R.drawable.ic_lock, "New private tab", "Isolated cookies and storage") {
                PrivateActivity.launch(this@MainActivity, "about:blank")
            })
            if (web) addView(item(R.drawable.ic_lock, "Open in private tab", url) {
                PrivateActivity.launch(this@MainActivity, url)
            })
            addView(item(R.drawable.ic_terminal, "All commands", "Everything, searchable") { openPalette(">") })
            addView(item(R.drawable.ic_settings, "Settings") { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) })
        }
        dialog = sheet(android.widget.ScrollView(this).apply { addView(box) })
    }

    // ─── Extensions ──────────────────────────────────────

    private fun setupExtensions() {
        extensions = com.unixshells.devbrowser.ext.Extensions(this, object : com.unixshells.devbrowser.ext.Extensions.TabAccess {
            override fun all() = tabManager.allTabs.mapIndexed { i, t ->
                com.unixshells.devbrowser.ext.ExtTab(t.id, i, t.url, t.title, t === tabManager.activeTab, t.loading)
            }
            override fun create(url: String, active: Boolean) = tabManager.createTab(url, activate = active).id
            override fun update(id: Int, url: String?, active: Boolean) {
                val i = tabManager.allTabs.indexOfFirst { it.id == id }
                if (i < 0) return
                url?.let { tabManager.allTabs[i].webView.loadUrl(it) }
                if (active) tabManager.switchToTab(i)
            }
            override fun reload(id: Int, bypassCache: Boolean) {
                tabManager.allTabs.firstOrNull { it.id == id }?.webView?.let { if (bypassCache) it.clearCache(false); it.reload() }
            }
            override fun remove(id: Int) {
                val i = tabManager.allTabs.indexOfFirst { it.id == id }
                if (i >= 0) tabManager.closeTab(i)
            }
        })
        tabManager.onWebViewCreated = { tab ->
            extensions.attachTab(tab.id, tab.webView)
            tab.webView.post {
                val i = tabManager.allTabs.indexOf(tab)
                if (i >= 0) extEvent { tabCreated(com.unixshells.devbrowser.ext.ExtTab(tab.id, i, tab.url, tab.title, tab === tabManager.activeTab, tab.loading)) }
            }
        }
        tabManager.interceptor = { view, request -> extensions.intercept(view, request) }
        extensions.start()
    }

    private fun extEvent(block: com.unixshells.devbrowser.ext.ExtensionHost.() -> Unit) {
        if (::extensions.isInitialized && extensions.supported) extensions.host.block()
    }

    private fun extensionsSubtitle(): String {
        if (!extensions.supported) return "Needs a newer Android System WebView"
        val on = extensions.host.installed().filter { it.enabled }
        return when {
            on.isEmpty() -> "Run Chrome extensions"
            on.size == 1 -> on[0].pkg.name
            else -> on.size.toString() + " on: " + on.joinToString(", ") { it.pkg.shortName }
        }
    }

    private fun requestDefaultBrowser() {
        try {
            defaultBrowserLauncher.launch(DefaultBrowser.intent(this))
        } catch (e: Exception) {
            toast("Change the default browser in Android settings, under Default apps")
        }
    }

    /** Offers the default-browser role the first time Loupe opens with no tabs. */
    private fun showWelcomeOnce(): Boolean {
        if (prefs.getBoolean("welcome_shown", false)) return false
        prefs.edit().putBoolean("welcome_shown", true).apply()
        return WelcomeSheet(this) { requestDefaultBrowser() }.also { welcome = it }.show()
    }

    private fun openExtensions() {
        val tabId = tabManager.activeTab?.id ?: -1
        ExtensionsSheet(this, extensions, currentUrl(), tabId) { pickExtension.launch(arrayOf("*/*")) }.apply {
            browse = { tabManager.createTab("https://chromewebstore.google.com/category/extensions") }
        }.show()
    }

    // ─── Downloads ───────────────────────────────────────

    private fun setupDownloadListener(webView: WebView) {
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val request = DownloadManager.Request(Uri.parse(url))
                request.setMimeType(mimeType)
                request.addRequestHeader("User-Agent", userAgent)
                CookieManager.getInstance().getCookie(url)?.let { request.addRequestHeader("Cookie", it) }
                val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
                request.setTitle(filename)
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                toast("Downloading: $filename")
            } catch (e: Exception) {
                Log.e(TAG, "Download failed: ${e.message}")
                toast("Download failed")
            }
        }
    }

    // ─── DevTools sheet ──────────────────────────────────

    private val panels = listOf(
        "elements" to "Elements", "console" to "Console", "network" to "Network",
        "sources" to "Sources", "application" to "Application", "timeline" to "Performance",
        "heap-profiler" to "Memory", "audit" to "Audit", "security" to "Security",
    )
    private val panelChipViews = mutableMapOf<String, TextView>()
    private var devtoolsLoadedPageId: String? = null
    private var devtoolsReady = false
    private val pendingDevtoolsJs = mutableListOf<String>()
    private var splitAnimator: android.animation.ValueAnimator? = null

    /** Callbacks from devbrowser_bridge.js running inside the DevTools frontend. */
    private inner class DevToolsHost {
        @JavascriptInterface fun onReady() = runOnUiThread {
            devtoolsReady = true
            pendingDevtoolsJs.forEach { devtoolsWebView.evaluateJavascript(it, null) }
            pendingDevtoolsJs.clear()
        }
        @JavascriptInterface fun onPanel(id: String) = runOnUiThread { if (webPanel) highlightPanel(id) }
        @JavascriptInterface fun onError(msg: String) = runOnUiThread {
            if (msg.contains("no element")) toast("Nothing to inspect there") else Log.w(TAG, "DevTools bridge: $msg")
        }
    }

    /** Runs bridge JS now, or as soon as the DevTools frontend has started. */
    private fun devtoolsCall(js: String) {
        if (devtoolsReady) devtoolsWebView.evaluateJavascript(js, null) else pendingDevtoolsJs += js
    }

    private fun loadDevTools(url: String, pageId: String?) {
        devtoolsReady = false
        devtoolsLoadedPageId = pageId
        devtoolsWebView.loadUrl(url)
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun setupDevToolsWebView() {
        devtoolsWebView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = false
            setSupportZoom(false)
            textZoom = 100
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        // The frontend only ever loads from our own localhost server.
        devtoolsWebView.addJavascriptInterface(DevToolsHost(), "DevBrowserHost")
        devtoolsWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Links clicked inside DevTools (docs, resources) open as browser tabs.
                val u = request.url.toString()
                if (u.startsWith("http://localhost:$DEVTOOLS_PORT/")) return false
                tabManager.createTab(u)
                return true
            }
        }
        devtoolsWebView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean = true
        }

        inspector = InspectorView(this, object : InspectorHost {
            override fun showPanel(id: String) = openPanel(id)
            override fun openSource(url: String, line: Int) {
                openPanel("sources")
                inspector.sources().openUrl(url, line)
            }
            override fun reloadPage() { tabManager.activeTab?.webView?.reload() }
            override fun openInNewTab(url: String) { tabManager.createTab(url) }
        })
        findViewById<FrameLayout>(R.id.inspectorHost).addView(inspector,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val chips = findViewById<LinearLayout>(R.id.panelChips)
        panels.forEach { (id, label) ->
            if (id == "timeline") chips.addView(View(this).apply { setBackgroundColor(Color.parseColor("#2A2E36")) },
                LinearLayout.LayoutParams(dp(1), dp(18)).apply { marginStart = dp(6); marginEnd = dp(6) })
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(Color.parseColor("#9AA0A6"))
                setBackgroundResource(R.drawable.chip_bg)
                gravity = Gravity.CENTER
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { openPanel(id) }
            }
            panelChipViews[id] = chip
            chips.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)))
        }
        findViewById<View>(R.id.btnPick).setOnClickListener { startElementPicker() }
        findViewById<View>(R.id.btnDtMax).setOnClickListener { setDevToolsMaximized(!isDevToolsMaximized) }
        findViewById<View>(R.id.btnDtClose).setOnClickListener { hideDevTools() }
    }

    private fun highlightPanel(id: String) {
        panelChipViews.forEach { (pid, chip) ->
            val on = pid == id
            chip.isSelected = on
            chip.setTextColor(Color.parseColor(if (on) ACCENT else "#9AA0A6"))
            chip.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            if (on) findViewById<HorizontalScrollView>(R.id.panelScroll)
                .post { findViewById<HorizontalScrollView>(R.id.panelScroll).requestChildFocus(chip, chip) }
        }
    }

    private fun openPanel(rawId: String) {
        val id = when (rawId) { "resources" -> "application"; "lighthouse" -> "audit"; else -> rawId }
        currentPanel = id
        if (!isDevToolsVisible) { showDevTools(); return }
        highlightPanel(id)
        if (id in InspectorView.PANELS && remoteDevToolsUrl == null) {
            webPanel = false
            devtoolsWebView.visibility = View.GONE
            inspector.visibility = View.VISIBLE
            inspector.show(id)
            inspector.setActive(true)
            ensureSession()
        } else {
            showWebPanel()
            if (remoteDevToolsUrl == null) attachDevTools()
            devtoolsCall("devbrowser.showPanel(" + JSONObject.quote(if (id == "application") "resources" else id) + ")")
        }
    }

    private fun showWebPanel() {
        webPanel = true
        inspector.setActive(false)
        inspector.visibility = View.GONE
        devtoolsWebView.visibility = View.VISIBLE
    }

    /** Connects the native inspector to the active tab (once per tab), then runs [cb]. */
    private fun ensureSession(cb: ((InspectorSession) -> Unit)? = null) {
        val tab = tabManager.activeTab ?: return
        sessions[tab.id]?.takeIf { !it.closed }?.let { s -> inspector.bind(s); cb?.invoke(s); return }
        if (cb != null) sessionCallbacks += cb
        if (connectingTab == tab.id) return
        connectingTab = tab.id
        val port = cdpPort()
        val tabUrl = tab.webView.url ?: tab.url
        Thread {
            var pageId: String? = null
            for (attempt in 0 until 8) {
                pageId = try { Cdp.findActivePage(port, tabUrl, DEVTOOLS_PORT) } catch (e: Exception) { null }
                if (pageId != null) break
                Thread.sleep(250)
            }
            runOnUiThread {
                connectingTab = null
                val cbs = sessionCallbacks.toList()
                sessionCallbacks.clear()
                if (pageId == null || tabManager.activeTab?.id != tab.id) {
                    if (pageId == null) Log.w(TAG, "No inspectable page for ${tab.url}")
                    return@runOnUiThread
                }
                val s = InspectorSession("ws://127.0.0.1:$port/devtools/page/$pageId") { block -> runOnUiThread { block() } }
                s.closedSignal.add {
                    if (sessions[tab.id] === s) {
                        sessions.remove(tab.id)
                        if (tabManager.activeTab?.id == tab.id) inspector.bind(null)
                    }
                }
                s.start()
                sessions[tab.id] = s
                inspector.bind(s)
                cbs.forEach { it(s) }
            }
        }.start()
    }

    private fun startElementPicker() {
        if (remoteDevToolsUrl != null) { devtoolsCall("devbrowser.pick()"); return }
        openPanel("elements")
        if (isDevToolsMaximized) setDevToolsMaximized(false)
        ensureSession { it.dom.startPicker() }
        toast("Tap an element on the page")
    }

    /** Selects the element under (x, y) in the page in the Elements panel. */
    private fun inspectAt(tab: Tab, x: Float, y: Float) {
        val w = tab.webView.width.coerceAtLeast(1)
        val h = tab.webView.height.coerceAtLeast(1)
        tab.webView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        val js = "(function(){var v=window.visualViewport||{offsetLeft:0,offsetTop:0,width:innerWidth,height:innerHeight};" +
            "var el=document.elementFromPoint(v.offsetLeft+$x*v.width/$w,v.offsetTop+$y*v.height/$h);" +
            "window.__devbrowserInspect=el;return !!el})()"
        tab.webView.evaluateJavascript(js) { found ->
            if (found != "true") { toast("Nothing to inspect there"); return@evaluateJavascript }
            openPanel("elements")
            ensureSession { it.dom.revealExpression("window.__devbrowserInspect") }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDividerDrag() {
        val header = findViewById<View>(R.id.devtoolsHeader)
        val doubleTap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                setDevToolsMaximized(!isDevToolsMaximized); return true
            }
        })
        var downRaw = 0f
        header.setOnTouchListener { _, event ->
            doubleTap.onTouchEvent(event)
            val pos = if (dockMode == DockMode.BOTTOM) event.rawY else event.rawX
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downRaw = pos; splitAnimator?.cancel() }
                MotionEvent.ACTION_MOVE -> {
                    if (isDevToolsMaximized && abs(pos - downRaw) > dp(24)) setDevToolsMaximized(false)
                    if (!isDevToolsMaximized && abs(pos - downRaw) > dp(4)) {
                        val loc = IntArray(2)
                        contentLayout.getLocationOnScreen(loc)
                        val frac = if (dockMode == DockMode.BOTTOM) (pos - loc[1]) / contentLayout.height
                                   else (pos - loc[0]) / contentLayout.width
                        applySplit(frac.coerceIn(0.02f, 0.98f))
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> when {
                    isDevToolsMaximized || abs(pos - downRaw) <= dp(4) -> {}
                    currentSplit < 0.12f -> {
                        applySplit(prefs.getFloat(splitPrefKey(), 0.5f)); setDevToolsMaximized(true)
                    }
                    currentSplit > 0.88f -> hideDevTools()
                    else -> {
                        val snapped = currentSplit.coerceIn(0.2f, 0.8f)
                        animateSplit(currentSplit, snapped)
                        prefs.edit().putFloat(splitPrefKey(), snapped).apply()
                    }
                }
            }
            true
        }
    }

    private fun splitPrefKey() = if (dockMode == DockMode.BOTTOM) "split_bottom" else "split_right"

    /** Gives the page [frac] of the space and DevTools the rest. */
    private fun applySplit(frac: Float) {
        currentSplit = frac
        val pane = findViewById<View>(R.id.devtoolsPane)
        val bottom = dockMode == DockMode.BOTTOM
        listOf(browserContainer to frac, pane to 1f - frac).forEach { (v, w) ->
            (v.layoutParams as LinearLayout.LayoutParams).apply {
                weight = w
                if (bottom) { height = 0; width = ViewGroup.LayoutParams.MATCH_PARENT }
                else { width = 0; height = ViewGroup.LayoutParams.MATCH_PARENT }
                v.layoutParams = this
            }
        }
    }

    private fun animateSplit(from: Float, to: Float, onEnd: (() -> Unit)? = null) {
        splitAnimator?.cancel()
        splitAnimator = android.animation.ValueAnimator.ofFloat(from, to).apply {
            duration = 220
            interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener { applySplit(it.animatedValue as Float) }
            if (onEnd != null) addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = onEnd()
            })
            start()
        }
    }

    private fun setDevToolsMaximized(max: Boolean) {
        if (!isDevToolsVisible && max) return
        isDevToolsMaximized = max
        browserContainer.visibility = if (max) View.GONE else View.VISIBLE
        findViewById<ImageButton>(R.id.btnDtMax)
            .setImageResource(if (max) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
    }

    private fun startServers() {
        val remote = if (prefs.getBoolean("remote_debugging", false)) CDPBridge.tailscaleAddress() else null
        cdpBridge = CDPBridge(cdpPort(), prefs.getInt("cdp_ws_port", CDP_WS_PORT), remote).apply { start(Process.myPid()) }
        devToolsServer = DevToolsServer(this, DEVTOOLS_PORT).apply {
            try { start() } catch (e: Exception) { Log.e(TAG, "DevTools server failed: ${e.message}") }
        }
        if (prefs.getBoolean("remote_debugging", false) && remote == null) {
            toast("Remote debugging: Tailscale isn't connected")
        }
    }

    private fun toggleDevTools() {
        if (isDevToolsVisible) hideDevTools() else showDevTools()
    }

    private fun showDevTools() {
        if (isDevToolsVisible) return
        val pane = findViewById<View>(R.id.devtoolsPane)
        contentLayout.orientation = if (dockMode == DockMode.BOTTOM) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        applySplit(1f)
        pane.visibility = View.VISIBLE
        isDevToolsVisible = true
        btnDevTools.setColorFilter(Color.parseColor(ACCENT))
        animateSplit(1f, prefs.getFloat(splitPrefKey(), 0.5f))
        val remote = remoteDevToolsUrl
        if (remote != null) {
            showWebPanel()
            if (devtoolsLoadedPageId != "remote:$remote") loadDevTools(remote, "remote:$remote")
        } else {
            openPanel(currentPanel)
        }
    }

    private fun devtoolsBase() =
        "http://localhost:$DEVTOOLS_PORT${devToolsServer?.versionPrefix ?: ""}"

    /**
     * Points the DevTools frontend at the active tab. Keeps the loaded frontend (and its
     * console, network log and selection) when it is already attached to that page.
     */
    private fun attachDevTools(force: Boolean = false) {
        val port = cdpPort()
        val tabUrl = tabManager.activeTab?.webView?.url ?: currentUrl()
        val uiScale = prefs.getFloat("devtools_ui_scale", 1f)
        Thread {
            var pageId: String? = null
            for (attempt in 0 until 6) {
                pageId = try { Cdp.findActivePage(port, tabUrl, DEVTOOLS_PORT) } catch (e: Exception) { null }
                if (pageId != null) break
                Thread.sleep(250)
            }
            val ws = if (pageId != null) "127.0.0.1:$port/devtools/page/$pageId" else "127.0.0.1:$port"
            val url = "${devtoolsBase()}/devtools_app.html?ws=$ws&ui_scale=$uiScale"
            runOnUiThread {
                if (remoteDevToolsUrl != null) return@runOnUiThread
                if (force || pageId == null || pageId != devtoolsLoadedPageId) loadDevTools(url, pageId)
            }
        }.start()
    }

    /** Loads DevTools in the background so the first open is instant. */
    /** Connects the native inspector early so console and network history are there on first open. */
    private fun preloadDevTools() {
        if (remoteDevToolsUrl == null) ensureSession()
    }

    private fun hideDevTools() {
        if (!isDevToolsVisible) return
        val pane = findViewById<View>(R.id.devtoolsPane)
        setDevToolsMaximized(false)
        inspector.setActive(false)
        isDevToolsVisible = false
        btnDevTools.setColorFilter(Color.parseColor(ICON))
        animateSplit(currentSplit, 1f) {
            if (isDevToolsVisible) return@animateSplit
            pane.visibility = View.GONE
            applySplit(1f)
            contentLayout.orientation = LinearLayout.VERTICAL
            if (remoteDevToolsUrl != null) {
                // A remote session isn't tied to a tab; drop it so the next open shows the page.
                remoteDevToolsUrl = null
                devtoolsLoadedPageId = null
                devtoolsWebView.loadUrl("about:blank")
            }
        }
    }

    private fun sendInspectCommand() = startElementPicker()

    // ─── Remote debugging ────────────────────────────────

    /** Lists the targets at host:port (Node --inspect, Chrome) and opens DevTools on one. */
    private fun inspectRemote() {
        val input = EditText(this).apply {
            setText(prefs.getString("remote_target", "") ?: "")
            hint = "ira:9229"
            isSingleLine = true
        }
        AlertDialog.Builder(this)
            .setTitle("Inspect remote target")
            .setMessage("host:port of node --inspect=0.0.0.0:9229, or Chrome started with " +
                "--remote-debugging-port and --remote-allow-origins=*")
            .setView(FrameLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(input) })
            .setPositiveButton("Connect") { _, _ ->
                val target = input.text.toString().trim().removePrefix("http://").trimEnd('/')
                prefs.edit().putString("remote_target", target).apply()
                fetchRemoteTargets(target)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun fetchRemoteTargets(target: String) {
        val host = target.substringBefore(':')
        val port = target.substringAfter(':', "9229")
        Thread {
            try {
                // Debuggers reject Host headers that aren't IPs, so resolve names first.
                val ip = InetAddress.getByName(host).hostAddress
                val list = JSONArray(Cdp.getJson("http://$ip:$port/json/list"))
                val targets = (0 until list.length()).map { list.getJSONObject(it) }
                    .filter { it.has("webSocketDebuggerUrl") }
                runOnUiThread {
                    if (targets.isEmpty()) { toast("No debuggable targets at $target"); return@runOnUiThread }
                    AlertDialog.Builder(this)
                        .setTitle("Targets on $target")
                        .setItems(targets.map { t ->
                            "[${t.optString("type")}] ${t.optString("title").ifBlank { t.optString("url") }}"
                        }.toTypedArray()) { _, i ->
                            val t = targets[i]
                            val path = Uri.parse(t.getString("webSocketDebuggerUrl")).path ?: ""
                            val app = if (t.optString("type") == "node") "js_app.html" else "devtools_app.html"
                            openRemoteDevTools("${devtoolsBase()}/$app?ws=$ip:$port$path")
                        }
                        .show()
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Can't reach $target: ${e.message}") }
            }
        }.start()
    }

    private fun openRemoteDevTools(url: String) {
        remoteDevToolsUrl = url
        if (isDevToolsVisible) loadDevTools(url, "remote:$url") else showDevTools()
        setDevToolsMaximized(true)
    }

    private fun showRemoteDebugAddress() {
        if (!prefs.getBoolean("remote_debugging", false)) {
            AlertDialog.Builder(this)
                .setTitle("Remote debugging is off")
                .setMessage("Turn on \"Remote debugging over Tailscale\" in Settings and restart the app. " +
                    "Then any device on your tailnet can debug this browser's tabs, so leave it off when you don't need it.")
                .setPositiveButton("Open settings") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
                .setNegativeButton("Cancel", null).show()
            return
        }
        val addr = CDPBridge.tailscaleAddress()?.hostAddress
        if (addr == null) { toast("Tailscale isn't connected"); return }
        val target = "$addr:${cdpPort()}"
        AlertDialog.Builder(this)
            .setTitle("Debug this phone from another device")
            .setMessage("In desktop Chrome open chrome://inspect, click Configure, and add:\n\n$target")
            .setPositiveButton("Copy") { _, _ -> copy(target, "Copied $target") }
            .setNegativeButton("Close", null).show()
    }

    // ─── Panels ──────────────────────────────────────────

    private fun openDevControls() {
        DevControlsSheet(this, devSession, onChanged = { updateDevControlsIcon() },
            isDesktopMode = { tabManager.isDesktopMode },
            onDesktopToggle = { tabManager.updateDesktopMode(!tabManager.isDesktopMode) }).show()
    }

    private fun openConsole() {
        val tab = tabManager.activeTab ?: return
        ConsoleView(this, tab, tab.webView) { refreshConsoleBadge() }.show()
    }

    // ─── Session ─────────────────────────────────────────

    private fun isRestorable(url: String) =
        url.startsWith("http://") || url.startsWith("https://") || url.startsWith("file://")

    private fun saveSession() {
        val active = tabManager.activeTab
        val arr = JSONArray()
        var activeIndex = 0
        // Navigation state holds form data and page history, so "clear on exit" keeps URLs only.
        val keepState = !prefs.getBoolean("clear_on_exit", false)
        val states = mutableListOf<SessionState.Entry>()
        tabManager.allTabs.filter { isRestorable(it.pendingUrl ?: it.url) }.forEachIndexed { i, t ->
            if (t == active) activeIndex = i
            val url = t.pendingUrl ?: t.url
            arr.put(JSONObject().put("url", url).put("title", t.title))
            if (keepState) states += SessionState.Entry(url, tabManager.saveState(t))
        }
        prefs.edit().putString("session_tabs", arr.toString()).putInt("session_active", activeIndex).apply()
        if (keepState) SessionState.write(sessionStateFile(), Build.FINGERPRINT, states) else sessionStateFile().delete()
    }

    private fun sessionStateFile() = java.io.File(filesDir, "session_state.bin")

    /** Recreates saved tabs; only the active one loads now, the rest load when opened. */
    private fun restoreSession() {
        val arr = try { JSONArray(prefs.getString("session_tabs", "[]")) } catch (e: Exception) { return }
        if (arr.length() == 0) return
        val active = prefs.getInt("session_active", 0).coerceIn(0, arr.length() - 1)
        // The state file is written separately from the tab list; use it only if they line up.
        val states = SessionState.read(sessionStateFile(), Build.FINGERPRINT).takeIf { it.size == arr.length() }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val url = o.getString("url")
            val state = states?.get(i)?.takeIf { it.url == url }?.state
            tabManager.createTab(url, load = false, activate = false, state = state).title =
                o.optString("title", "New Tab")
        }
        tabManager.switchToTab(active)
    }

    // ─── Command palette ─────────────────────────────────

    private fun currentUrl() = tabManager.activeTab?.url ?: "about:blank"

    private fun openPalette(initial: String? = null) {
        CommandPalette(
            context = this,
            store = store,
            currentUrl = currentUrl(),
            initialText = initial,
            tabs = tabManager.allTabs,
            actions = paletteActions(),
            onNavigate = { url -> loadInActiveTab(url) },
            onSwitchTab = { i -> tabManager.switchToTab(i) },
            onShell = { cmd -> Termux.run(this, prefs, cmd) },
        ).show()
    }

    private fun loadInActiveTab(url: String) {
        val tab = tabManager.activeTab ?: tabManager.createTab("about:blank")
        tab.webView.loadUrl(url)
    }

    private fun copy(text: String, msg: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("text", text))
        toast(msg)
    }

    private fun share(text: String) {
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }

    private fun printPage() {
        val tab = tabManager.activeTab ?: return
        try {
            val manager = getSystemService(Context.PRINT_SERVICE) as android.print.PrintManager
            val name = tab.title.ifBlank { "Page" }
            manager.print(name, tab.webView.createPrintDocumentAdapter(name),
                android.print.PrintAttributes.Builder().build())
            toast("Choose \"Save as PDF\" in the print dialog")
        } catch (e: Exception) {
            toast("Printing isn't available")
        }
    }

    private fun exportBookmarksNow() = exportBookmarksLauncher.launch("loupe-bookmarks.json")

    private fun importBookmarksNow() =
        importBookmarksLauncher.launch(arrayOf("application/json", "text/plain"))

    private fun openExternal(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            val others = packageManager.queryIntentActivities(intent, 0)
                .any { it.activityInfo.packageName != packageName }
            if (!others) {
                toast("No other browser installed")
                return
            }
            val chooser = Intent.createChooser(intent, "Open with")
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(android.content.ComponentName(this, MainActivity::class.java)))
            startActivity(chooser)
        } catch (e: Exception) {
            toast("No other browser installed")
        }
    }

    private fun paletteActions(): List<PaletteAction> {
        val tab = tabManager.activeTab
        val wv = tab?.webView
        val url = currentUrl()
        val title = tab?.title.orEmpty()
        val web = isRestorable(url)
        val watching = tab != null && watchedTabId == tab.id
        return buildList {
            add(PaletteAction("New tab", "open") { tabManager.createTab("about:blank"); urlBar.post { openPalette() } })
            add(PaletteAction("New private tab", "incognito isolated") {
                PrivateActivity.launch(this@MainActivity, "about:blank")
            })
            if (web) add(PaletteAction("Open in private tab", "incognito isolated") {
                PrivateActivity.launch(this@MainActivity, url)
            })
            add(PaletteAction("Close tab") { tabManager.closeCurrentTab() })
            add(PaletteAction("Tabs", "switch list") { openTabSwitcher() })
            if (closedTabs.isNotEmpty()) {
                add(PaletteAction("Reopen closed tab", "undo restore") { tabManager.createTab(closedTabs.removeLast()) })
            }
            add(PaletteAction("Toggle DevTools", "inspect elements network sources") { toggleDevTools() })
            add(PaletteAction("Inspect element", "picker select") { sendInspectCommand() })
            add(PaletteAction("Device, network & CPU controls", "emulate throttle dark mode offline viewport responsive") { openDevControls() })
            add(PaletteAction("Console", "log errors javascript eval") { openConsole() })
            add(PaletteAction("Find in page", "search") { showFindBar() })
            add(PaletteAction("View page source", "html") { viewPageSource() })
            add(PaletteAction("Hard reload", "clear cache refresh") { wv?.clearCache(true); wv?.reload() })
            add(PaletteAction(if (watching) "Stop auto-reload" else "Auto-reload when files change", "watch live reload hot") {
                if (tab == null) return@PaletteAction
                if (watching) {
                    watchedTabId = null; watcher.watch(null); toast("Auto-reload off")
                } else {
                    watchedTabId = tab.id; watcher.watch(tab.webView); toast("Watching this page's files")
                }
            })
            if (web) {
                add(PaletteAction("Screenshot (visible area)", "capture image png") { screenshot(false) })
                add(PaletteAction("Screenshot (full page)", "capture image png long") { screenshot(true) })
                add(PaletteAction("Clear site data", "cookies storage localstorage reset") { clearSiteData(url) })
                val bm = store.isBookmarked(url)
                add(PaletteAction(if (bm) "Remove bookmark" else "Bookmark this page", "star save") {
                    toast(if (store.toggleBookmark(url, title)) "Bookmarked" else "Bookmark removed")
                })
                val origin = Uri.parse(url).let { "${it.scheme}://${it.authority}" }
                if (store.devServers.none { it.url.trimEnd('/') == origin }) {
                    add(PaletteAction("Save site as dev server", "localhost pin") {
                        store.addDevServer(origin, title); toast("Saved $origin")
                    })
                }
                add(PaletteAction("Copy URL", "clipboard link") { copy(url, "Copied") })
                add(PaletteAction("Copy as cURL", "curl command request") { copyAsCurl(url) })
                add(PaletteAction("Share URL", "send") { share(url) })
                add(PaletteAction("Open in another browser", "external chrome") { openExternal(url) })
                add(PaletteAction("Print / Save as PDF", "print pdf document") { printPage() })
            }
            add(PaletteAction("History", "library visited pages") {
                Library(this@MainActivity, store, 0) { loadInActiveTab(it) }.show()
            })
            add(PaletteAction("Bookmarks", "library saved pages") {
                Library(this@MainActivity, store, 1) { loadInActiveTab(it) }.show()
            })
            add(PaletteAction("Export bookmarks", "backup json file") { exportBookmarksNow() })
            add(PaletteAction("Import bookmarks", "restore json file") { importBookmarksNow() })
            add(PaletteAction("Downloads", "files downloaded") { DownloadsSheet(this@MainActivity).show() })
            add(PaletteAction("Site information", "security cookies clear data lock") { showSiteInfo() })
            add(PaletteAction("Inspect remote target", "node inspect debug laptop chrome tailscale 9229") { inspectRemote() })
            add(PaletteAction("Remote debugging address", "chrome inspect tailscale laptop debug this phone") { showRemoteDebugAddress() })
            add(PaletteAction("Open Termux", "terminal shell") { Termux.open(this@MainActivity) })
            Termux.recent(prefs).forEach { cmd ->
                add(PaletteAction("Termux: $cmd", "run shell terminal") { Termux.run(this@MainActivity, prefs, cmd) })
            }
            add(PaletteAction(
                if (tabManager.isDesktopMode) "Switch to mobile mode" else "Switch to desktop mode", "user agent ua"
            ) {
                tabManager.updateDesktopMode(!tabManager.isDesktopMode)
                prefs.edit().putBoolean("desktop_mode_default", tabManager.isDesktopMode).apply()
            })
            add(PaletteAction("Maximize DevTools", "fullscreen expand") {
                if (!isDevToolsVisible) showDevTools()
                setDevToolsMaximized(!isDevToolsMaximized)
            })
            for ((label, scale) in listOf("normal" to 1f, "large" to 1.15f, "extra large" to 1.3f)) {
                add(PaletteAction("DevTools size: $label", "zoom scale ui text bigger smaller") {
                    prefs.edit().putFloat("devtools_ui_scale", scale).apply()
                    if (!isDevToolsVisible) showDevTools()
                    if (remoteDevToolsUrl == null) attachDevTools(force = true)
                })
            }
            add(PaletteAction("Dock DevTools to bottom") { setDock(DockMode.BOTTOM) })
            add(PaletteAction("Dock DevTools to right") { setDock(DockMode.RIGHT) })
            add(PaletteAction("Reconnect DevTools", "restart frontend reload reconnect") {
                tabManager.activeTab?.let { sessions.remove(it.id)?.close() }
                inspector.bind(null)
                if (!isDevToolsVisible) showDevTools() else ensureSession()
                if (webPanel && remoteDevToolsUrl == null) attachDevTools(force = true)
            })
            for ((id, label) in panels) {
                add(PaletteAction("DevTools: $label", "panel open show $id") { openPanel(id) })
            }
            add(PaletteAction("Clear history", "delete") {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage("Clear all browsing history?")
                    .setPositiveButton("Clear") { _, _ -> store.clearHistory(); toast("History cleared") }
                    .setNegativeButton("Cancel", null).show()
            })
            add(PaletteAction("Extensions", "add-ons ublock adblock chrome web store") { openExtensions() })
        if (!DefaultBrowser.isDefault(this@MainActivity)) {
            add(PaletteAction("Set as default browser", "open links role") { requestDefaultBrowser() })
        }
        add(PaletteAction("Settings", "preferences") { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) })
        }
    }

    private fun copyAsCurl(url: String) {
        fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"
        val sb = StringBuilder("curl ").append(q(url))
        tabManager.activeTab?.webView?.settings?.userAgentString?.let { sb.append(" \\\n  -H ").append(q("User-Agent: $it")) }
        CookieManager.getInstance().getCookie(url)?.let { sb.append(" \\\n  -H ").append(q("Cookie: $it")) }
        sb.append(" \\\n  --compressed")
        copy(sb.toString(), "cURL command copied")
    }

    private fun screenshot(fullPage: Boolean) {
        toast("Capturing…")
        devSession.screenshot(fullPage) { png, err ->
            runOnUiThread {
                if (png == null) { toast("Screenshot failed: $err"); return@runOnUiThread }
                val name = "devbrowser_${System.currentTimeMillis()}.png"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DevBrowser")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri == null) { toast("Couldn't save screenshot"); return@runOnUiThread }
                contentResolver.openOutputStream(uri)?.use { it.write(png) }
                AlertDialog.Builder(this)
                    .setMessage("Saved to Pictures/DevBrowser/$name")
                    .setPositiveButton("Share") { _, _ ->
                        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND)
                            .setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
                    }
                    .setNegativeButton("OK", null).show()
            }
        }
    }

    private fun clearSiteData(url: String) {
        val uri = Uri.parse(url)
        val origin = "${uri.scheme}://${uri.authority}"
        WebStorage.getInstance().deleteOrigin(origin)
        val cm = CookieManager.getInstance()
        cm.getCookie(url)?.split(";")?.map { it.substringBefore('=').trim() }?.filter { it.isNotEmpty() }
            ?.forEach { name ->
                cm.setCookie(url, "$name=; Max-Age=0; Path=/")
                cm.setCookie(url, "$name=; Max-Age=0; Path=/; Domain=${uri.host}")
            }
        cm.flush()
        tabManager.activeTab?.webView?.apply { clearCache(true); reload() }
        toast("Cleared data for $origin")
    }

    // ─── Find in page ────────────────────────────────────

    private fun setupFindInPage() {
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString() ?: ""
                val wv = tabManager.activeTab?.webView
                if (query.isNotEmpty()) wv?.findAllAsync(query) else { wv?.clearMatches(); findCount.text = "" }
            }
        })
        findInput.setOnEditorActionListener { _, _, _ -> tabManager.activeTab?.webView?.findNext(true); true }
        findViewById<ImageButton>(R.id.findNext).setOnClickListener { tabManager.activeTab?.webView?.findNext(true) }
        findViewById<ImageButton>(R.id.findPrev).setOnClickListener { tabManager.activeTab?.webView?.findNext(false) }
        findViewById<ImageButton>(R.id.findClose).setOnClickListener { hideFindBar() }
    }

    private fun showFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.text.clear()
        findInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .showSoftInput(findInput, 0)
    }

    private fun hideFindBar() {
        findBar.visibility = View.GONE
        tabManager.activeTab?.webView?.clearMatches()
        findInput.text.clear()
        findCount.text = ""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(findInput.windowToken, 0)
    }

    private fun viewPageSource() {
        val webView = tabManager.activeTab?.webView ?: return
        val pageUrl = webView.url ?: ""
        webView.evaluateJavascript("document.documentElement.outerHTML") { json ->
            val html = try { org.json.JSONTokener(json).nextValue() as? String } catch (e: Exception) { null } ?: return@evaluateJavascript
            val b64 = android.util.Base64.encodeToString(html.toByteArray(), android.util.Base64.NO_WRAP)
            val page = "<html><head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
                "<style>body{background:#17191E;color:#E8EAED;font:12px/1.5 monospace;padding:8px;" +
                "white-space:pre-wrap;word-wrap:break-word;margin:0}</style></head><body></body>" +
                "<script>document.body.textContent=new TextDecoder().decode(Uint8Array.from(atob('$b64'),c=>c.charCodeAt(0)))</script></html>"
            val tab = tabManager.createTab("about:blank", load = false)
            tab.webView.loadDataWithBaseURL(null, page, "text/html", "UTF-8", null)
            tab.title = "Source: $pageUrl"
        }
    }

    // ─── Lifecycle ───────────────────────────────────────

    override fun onPause() {
        super.onPause()
        saveSession()
        tabManager.pauseAll()
        CookieManager.getInstance().flush()
    }

    override fun onResume() {
        super.onResume()
        applySettings()
        tabManager.resumeActive()
    }

    private fun applySettings() {
        val jsEnabled = prefs.getBoolean("javascript_enabled", true)
        val blockImages = prefs.getBoolean("block_images", false)
        val blockThirdParty = prefs.getBoolean("block_third_party_cookies", false)
        val zoom = prefs.getInt("text_zoom", 100).coerceIn(50, 200)
        tabManager.javascriptEnabled = jsEnabled
        tabManager.blockImages = blockImages
        tabManager.blockThirdPartyCookies = blockThirdParty
        tabManager.textZoom = zoom
        tabManager.customUserAgent = prefs.getString("custom_user_agent", "") ?: ""
        tabManager.applyUserAgent()
        AdBlock.enabled = prefs.getBoolean("block_ads", true)
        UrlInput.configure(
            prefs.getString("search_engine", "google") ?: "google",
            prefs.getString("search_engine_custom", "") ?: "",
        )
        tabManager.allTabs.forEach { tab ->
            tab.webView.settings.javaScriptEnabled = jsEnabled
            tab.webView.settings.blockNetworkImage = blockImages
            tab.webView.settings.textZoom = zoom
            CookieManager.getInstance().setAcceptThirdPartyCookies(tab.webView, !blockThirdParty)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 42) {
            toast(if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
                "Termux access granted, run the command again" else "Termux access denied")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        watcher.watch(null)
        devSession.close()
        sessions.values.forEach { it.close() }
        cdpBridge?.stop()
        devToolsServer?.stop()
        devtoolsWebView.destroy()
        tabManager.destroyAll()
        if (prefs.getBoolean("clear_on_exit", false)) {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            WebViewDatabase.getInstance(this).clearFormData()
            WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setDock(if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) DockMode.RIGHT else DockMode.BOTTOM)
    }

    /** Moves the DevTools sheet without reloading it. */
    private fun setDock(mode: DockMode) {
        dockMode = mode
        if (!isDevToolsVisible) return
        contentLayout.orientation = if (mode == DockMode.BOTTOM) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        applySplit(prefs.getFloat(splitPrefKey(), 0.5f))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        urlFromIntent(intent)?.let { tabManager.createTab(it) }
    }

    private fun urlFromIntent(intent: Intent?): String? {
        val i = intent ?: return null
        return when (i.action) {
            Intent.ACTION_SEND -> {
                val text = i.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                if (text.isEmpty()) null
                else Regex("https?://\\S+").find(text)?.value ?: UrlInput.resolve(text)
            }
            Intent.ACTION_WEB_SEARCH -> {
                val query = i.getStringExtra(SearchManager.QUERY)
                    ?: i.getStringExtra("query")
                query?.takeIf { it.isNotBlank() }?.let { UrlInput.search(it) }
            }
            else -> i.dataString
        }
    }
}
