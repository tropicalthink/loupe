package com.unixshells.devbrowser

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.unixshells.devbrowser.ui.SheetAction
import com.unixshells.devbrowser.ui.actions
import com.unixshells.devbrowser.ui.copyText
import com.unixshells.devbrowser.ui.toast

/**
 * An isolated browser window. It runs in its own process and WebView data directory,
 * so cookies, storage and caches never touch normal tabs, and everything is cleared
 * when the activity goes away.
 */
class PrivateActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PrivateActivity"
        private const val EXTRA_URL = "url"
        @Volatile private var dataDirConfigured = false

        fun launch(context: Context, url: String) {
            context.startActivity(Intent(context, PrivateActivity::class.java).putExtra(EXTRA_URL, url))
        }
    }

    private lateinit var webView: WebView
    private lateinit var titleView: TextView
    private lateinit var urlView: TextView
    private lateinit var address: TextView
    private lateinit var progress: ProgressBar
    private lateinit var reload: ImageButton
    private lateinit var back: ImageButton
    private lateinit var findBar: View
    private lateinit var findInput: EditText
    private lateinit var findCount: TextView

    private var loading = false
    private var lastHost = ""
    private var pendingPermission: PermissionRequest? = null
    private var pendingGeolocation: Pair<String, GeolocationPermissions.Callback>? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val permissionLauncher = registerForActivityResult(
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

    private val fileChooser = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        fileCallback?.onReceiveValue(
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
        fileCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val firstLaunch = !dataDirConfigured
        if (firstLaunch) {
            WebView.setDataDirectorySuffix("private")
            dataDirConfigured = true
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(R.layout.activity_private)

        setupInsets()
        findViews()
        setupWebView()
        setupToolbar()
        setupFind()
        setupBack()

        if (firstLaunch) {
            CookieManager.getInstance().removeAllCookies {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    CookieManager.getInstance().flush()
                    WebStorage.getInstance().deleteAllData()
                    WebViewDatabase.getInstance(this).clearFormData()
                    WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
                    webView.clearCache(true)
                    startLoad()
                }
            }
        } else {
            startLoad()
        }
    }

    private fun startLoad() {
        val start = intent?.getStringExtra(EXTRA_URL)
        if (start.isNullOrBlank() || start == "about:blank") {
            webView.loadUrl("about:blank")
            address.post { promptAddress() }
        } else {
            webView.loadUrl(UrlInput.resolve(start))
        }
    }

    private fun setupInsets() {
        val root = findViewById<View>(R.id.privateRoot)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun findViews() {
        webView = findViewById(R.id.privateWebView)
        titleView = findViewById(R.id.privateTitle)
        urlView = findViewById(R.id.privateUrl)
        address = findViewById(R.id.privateAddress)
        progress = findViewById(R.id.privateProgress)
        reload = findViewById(R.id.privateRefresh)
        back = findViewById(R.id.privateBack)
        findBar = findViewById(R.id.privateFindBar)
        findInput = findViewById(R.id.privateFindInput)
        findCount = findViewById(R.id.privateFindCount)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun setupWebView() {
        val prefs = getSharedPreferences("devbrowser_settings", Context.MODE_PRIVATE)
        UrlInput.configure(
            prefs.getString("search_engine", "google") ?: "google",
            prefs.getString("search_engine_custom", "") ?: "",
        )
        webView.settings.apply {
            javaScriptEnabled = prefs.getBoolean("javascript_enabled", true)
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            setSupportMultipleWindows(false)
            setGeolocationEnabled(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false
            saveFormData = false
            blockNetworkImage = prefs.getBoolean("block_images", false)
            textZoom = prefs.getInt("text_zoom", 100).coerceIn(50, 200)
            if (prefs.getBoolean("desktop_mode_default", true)) {
                userAgentString = TabManager.DESKTOP_USER_AGENT
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)

        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val request = DownloadManager.Request(Uri.parse(url))
                request.setMimeType(mimeType)
                request.addRequestHeader("User-Agent", userAgent)
                CookieManager.getInstance().getCookie(url)?.let {
                    request.addRequestHeader("Cookie", it)
                }
                val filename = URLUtil.guessFileName(url, contentDisposition, mimeType)
                request.setTitle(filename)
                request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                toast("Downloading: $filename")
            } catch (e: Exception) {
                Log.e(TAG, "Download failed: ${e.message}")
                toast("Download failed")
            }
        })

        AdBlock.init(this, update = false)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: android.webkit.WebResourceRequest) =
                AdBlock.intercept(view, request)

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                AdBlock.pageStarted(view, url)
                loading = true
                render(url)
                updateProgress(0)
            }

            override fun onPageFinished(view: WebView, url: String) {
                loading = false
                render(url)
                updateProgress(100)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                render(url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme ?: return false
                if (scheme in listOf("http", "https", "about", "data", "javascript", "file", "content", "blob")) return false
                return openExternal(request.url)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame == false) return
                val url = request.url?.toString() ?: return
                if (!url.startsWith("http://") && !url.startsWith("https://")) return
                view.loadDataWithBaseURL(url, ErrorPage.html(url, error.errorCode, error.description),
                    "text/html", "utf-8", url)
            }

            override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler,
                                                   host: String, realm: String) {
                showAuth(handler, host, realm)
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                showSslError(handler, error)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                titleView.text = title?.takeIf { it.isNotBlank() } ?: "Private tab"
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                updateProgress(newProgress)
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                showPermission(request)
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String, callback: GeolocationPermissions.Callback
            ) {
                showGeolocation(origin, callback)
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                showFullscreen(view, callback)
            }

            override fun onHideCustomView() {
                hideFullscreen()
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>,
                                           params: FileChooserParams): Boolean {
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

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean,
                                        resultMsg: android.os.Message): Boolean = false
        }
    }

    private fun setupToolbar() {
        findViewById<ImageButton>(R.id.privateClose).setOnClickListener { finish() }
        back.setOnClickListener { if (webView.canGoBack()) webView.goBack() else finish() }
        reload.setOnClickListener { if (loading) webView.stopLoading() else webView.reload() }
        address.setOnClickListener { promptAddress() }
        address.setOnLongClickListener {
            val url = currentUrl()
            if (url.isNotEmpty()) copyText(url, "URL copied")
            true
        }
        findViewById<ImageButton>(R.id.privateMenu).setOnClickListener { showMenu() }
    }

    private fun setupFind() {
        findInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val query = s?.toString() ?: ""
                if (query.isNotEmpty()) webView.findAllAsync(query) else {
                    webView.clearMatches()
                    findCount.text = ""
                }
            }
        })
        findInput.setOnEditorActionListener { _, _, _ -> webView.findNext(true); true }
        findViewById<ImageButton>(R.id.privateFindNext).setOnClickListener { webView.findNext(true) }
        findViewById<ImageButton>(R.id.privateFindPrev).setOnClickListener { webView.findNext(false) }
        findViewById<ImageButton>(R.id.privateFindClose).setOnClickListener { hideFindBar() }
        webView.setFindListener { active, total, _ ->
            findCount.text = if (total > 0) "${active + 1}/$total" else "0/0"
        }
    }

    private fun showFindBar() {
        findBar.visibility = View.VISIBLE
        findInput.text.clear()
        findInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .showSoftInput(findInput, 0)
    }

    private fun hideFindBar() {
        webView.clearMatches()
        findBar.visibility = View.GONE
        findCount.text = ""
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(findInput.windowToken, 0)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.isCtrlPressed) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_K -> { promptAddress(); return true }
                    KeyEvent.KEYCODE_F -> { showFindBar(); return true }
                    KeyEvent.KEYCODE_R -> { webView.reload(); return true }
                    KeyEvent.KEYCODE_W -> { finish(); return true }
                    KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS -> { zoom(10); return true }
                    KeyEvent.KEYCODE_MINUS -> { zoom(-10); return true }
                    KeyEvent.KEYCODE_0 -> { setZoom(100); return true }
                }
            }
            if (event.isAltPressed) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (webView.canGoBack()) webView.goBack()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (webView.canGoForward()) webView.goForward()
                        return true
                    }
                }
            }
            when (event.keyCode) {
                KeyEvent.KEYCODE_F5 -> { webView.reload(); return true }
                KeyEvent.KEYCODE_F3 -> { webView.findNext(!event.isShiftPressed); return true }
                KeyEvent.KEYCODE_ESCAPE -> if (findBar.visibility == View.VISIBLE) {
                    hideFindBar()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun zoom(delta: Int) = setZoom(webView.settings.textZoom + delta)

    private fun setZoom(value: Int) {
        val zoom = value.coerceIn(50, 200)
        webView.settings.textZoom = zoom
        toast("Text zoom $zoom%")
    }

    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullscreenView != null -> {
                        val callback = fullscreenCallback
                        if (callback != null) callback.onCustomViewHidden() else hideFullscreen()
                    }
                    findBar.visibility == View.VISIBLE -> hideFindBar()
                    webView.canGoBack() -> webView.goBack()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
    }

    private fun currentUrl(): String = webView.url?.takeUnless { it == "about:blank" }.orEmpty()

    private fun render(url: String) {
        val host = Uri.parse(url).host.orEmpty()
        if (host != lastHost) {
            lastHost = host
            titleView.text = host.ifBlank { "Private tab" }
        }
        urlView.text = if (url == "about:blank") "" else url
        address.text = if (url == "about:blank") "" else url
        back.alpha = if (webView.canGoBack()) 1f else 0.35f
    }

    private fun updateProgress(value: Int) {
        if (loading) {
            progress.visibility = View.VISIBLE
            progress.progress = value
            reload.setImageResource(R.drawable.ic_close)
        } else {
            progress.visibility = View.INVISIBLE
            reload.setImageResource(R.drawable.ic_refresh)
        }
    }

    private fun promptAddress() {
        val edit = EditText(this).apply {
            setText(currentUrl())
            hint = "Search or enter address"
            isSingleLine = true
            setSelectAllOnFocus(true)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Private tab")
            .setView(edit)
            .setPositiveButton("Go") { _, _ ->
                val input = edit.text.toString().trim()
                if (input.isNotEmpty()) webView.loadUrl(UrlInput.resolve(input))
            }
            .setNegativeButton("Cancel", null)
            .show()
        edit.requestFocus()
        edit.selectAll()
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    private fun showMenu() {
        val url = currentUrl()
        val items = mutableListOf<SheetAction>()
        if (url.isNotEmpty()) {
            items += SheetAction("Open in normal browser") { openNormal(url) }
            items += SheetAction("Copy URL") { copyText(url, "URL copied") }
            items += SheetAction("Share") { share(url) }
            if (webView.canGoForward()) items += SheetAction("Forward") { webView.goForward() }
            items += SheetAction("Find in page") { showFindBar() }
            items += SheetAction("Print / Save as PDF") { printPage() }
            items += SheetAction("Hard reload") { webView.clearCache(true); webView.reload() }
        }
        items += SheetAction("Clear private data") {
            clearPrivateData()
            toast("Private data cleared")
            webView.postDelayed({ webView.reload() }, 300)
        }
        items += SheetAction("Close private tab", destructive = true) { finish() }
        actions("Private tab", items)
    }

    private fun openNormal(url: String) {
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setData(Uri.parse(url)))
        } catch (e: Exception) {
            toast("Couldn't open a normal tab")
        }
    }

    private fun printPage() {
        try {
            val manager = getSystemService(Context.PRINT_SERVICE) as android.print.PrintManager
            val name = titleView.text.toString().ifBlank { "Page" }
            manager.print(name, webView.createPrintDocumentAdapter(name),
                android.print.PrintAttributes.Builder().build())
            toast("Choose \"Save as PDF\" in the print dialog")
        } catch (e: Exception) {
            toast("Printing isn't available")
        }
    }

    private fun share(text: String) {
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }

    private fun openExternal(uri: Uri): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            intent.component = null
            intent.selector = null
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            toast("No app can open this link")
            true
        }
    }

    private fun showPermission(request: PermissionRequest) {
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
            .setMessage("$host wants to use your $label in a private tab.")
            .setPositiveButton("Allow") { _, _ ->
                if (missing.isEmpty()) request.grant(request.resources) else {
                    pendingPermission = request
                    permissionLauncher.launch(missing.toTypedArray())
                }
            }
            .setNegativeButton("Block") { _, _ -> request.deny() }
            .setOnCancelListener { request.deny() }
            .show()
    }

    private fun showGeolocation(origin: String, callback: GeolocationPermissions.Callback) {
        val host = Uri.parse(origin).host ?: origin
        AlertDialog.Builder(this)
            .setTitle("Location request")
            .setMessage("$host wants to know your location in a private tab.")
            .setPositiveButton("Allow") { _, _ ->
                val perms = arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION)
                val missing = perms.filter {
                    checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) callback.invoke(origin, true, false) else {
                    pendingGeolocation = origin to callback
                    permissionLauncher.launch(missing.toTypedArray())
                }
            }
            .setNegativeButton("Block") { _, _ -> callback.invoke(origin, false, false) }
            .setOnCancelListener { callback.invoke(origin, false, false) }
            .show()
    }

    private fun showAuth(handler: HttpAuthHandler, host: String, realm: String) {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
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

    private fun showSslError(handler: SslErrorHandler, error: SslError) {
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

    private fun showFullscreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullscreenView != null) { callback.onCustomViewHidden(); return }
        fullscreenView = view
        fullscreenCallback = callback
        (view.parent as? ViewGroup)?.removeView(view)
        findViewById<ViewGroup>(android.R.id.content).addView(
            view, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        findViewById<View>(R.id.privateRoot).visibility = View.GONE
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun hideFullscreen() {
        val view = fullscreenView ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        fullscreenView = null
        fullscreenCallback = null
        findViewById<View>(R.id.privateRoot).visibility = View.VISIBLE
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    private fun clearPrivateData() {
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            WebViewDatabase.getInstance(this).clearFormData()
            WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
            webView.clearCache(true)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't clear private data: ${e.message}")
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank() || url == "about:blank") {
            webView.loadUrl("about:blank")
            promptAddress()
        } else {
            webView.loadUrl(UrlInput.resolve(url))
        }
    }

    override fun onPause() {
        super.onPause()
        webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            clearPrivateData()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }
}
