package com.unixshells.devbrowser

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private val defaultBrowserLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { refreshDefaultBrowser() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        prefs = getSharedPreferences("devbrowser_settings", Context.MODE_PRIVATE)

        setupViews()
    }

    override fun onResume() {
        super.onResume()
        refreshDefaultBrowser()
    }

    private fun refreshDefaultBrowser() {
        findViewById<Button>(R.id.btnDefaultBrowser).text =
            if (DefaultBrowser.isDefault(this)) "Loupe is your default browser" else "Set as default browser"
    }

    override fun onPause() {
        super.onPause()
        prefs.edit()
            .putString("search_engine_custom",
                findViewById<EditText>(R.id.editSearchEngineCustom).text.toString().trim())
            .putString("custom_user_agent",
                findViewById<EditText>(R.id.editUserAgent).text.toString().trim())
            .apply()
    }

    private fun setupViews() {
        val btnBack = findViewById<ImageButton>(R.id.settingsBack)
        btnBack.setOnClickListener { finish() }

        // JavaScript enabled
        val switchJs = findViewById<Switch>(R.id.switchJavascript)
        switchJs.isChecked = prefs.getBoolean("javascript_enabled", true)
        switchJs.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("javascript_enabled", checked).apply()
        }

        // Desktop mode default
        val switchDesktop = findViewById<Switch>(R.id.switchDesktopDefault)
        switchDesktop.isChecked = prefs.getBoolean("desktop_mode_default", true)
        switchDesktop.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("desktop_mode_default", checked).apply()
        }

        val adStatus = findViewById<TextView>(R.id.adBlockStatus)
        AdBlock.init(this)
        adStatus.text = AdBlock.status()
        adStatus.setOnClickListener {
            adStatus.text = "Downloading the blocklist…"
            AdBlock.updateNow { err ->
                runOnUiThread {
                    if (err != null) Toast.makeText(this, "Couldn't update: $err", Toast.LENGTH_LONG).show()
                    adStatus.text = AdBlock.status()
                }
            }
        }
        val switchAds = findViewById<Switch>(R.id.switchBlockAds)
        switchAds.isChecked = prefs.getBoolean("block_ads", true)
        switchAds.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("block_ads", checked).apply()
            AdBlock.enabled = checked
        }

        // Block images
        val switchImages = findViewById<Switch>(R.id.switchBlockImages)
        switchImages.isChecked = prefs.getBoolean("block_images", false)
        switchImages.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("block_images", checked).apply()
        }

        val switchThirdPartyCookies = findViewById<Switch>(R.id.switchThirdPartyCookies)
        switchThirdPartyCookies.isChecked = prefs.getBoolean("block_third_party_cookies", false)
        switchThirdPartyCookies.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("block_third_party_cookies", checked).apply()
        }

        val switchClearOnExit = findViewById<Switch>(R.id.switchClearOnExit)
        switchClearOnExit.isChecked = prefs.getBoolean("clear_on_exit", false)
        switchClearOnExit.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("clear_on_exit", checked).apply()
        }

        findViewById<Button>(R.id.btnDefaultBrowser).setOnClickListener {
            try {
                defaultBrowserLauncher.launch(DefaultBrowser.intent(this))
            } catch (e: Exception) {
                Toast.makeText(this, "Change the default browser in Android settings, under Default apps", Toast.LENGTH_LONG).show()
            }
        }

        // Search engine
        val engines = UrlInput.SEARCH_ENGINES
        val spinner = findViewById<Spinner>(R.id.searchEngineSpinner)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            engines.map { it.label })
        val savedEngine = prefs.getString("search_engine", "google") ?: "google"
        spinner.setSelection(engines.indexOfFirst { it.key == savedEngine }.coerceAtLeast(0), false)
        val editSearch = findViewById<EditText>(R.id.editSearchEngineCustom)
        editSearch.setText(prefs.getString("search_engine_custom", ""))
        editSearch.isEnabled = savedEngine == "custom"
        editSearch.setOnFocusChangeListener { _, focused ->
            if (!focused) prefs.edit()
                .putString("search_engine_custom", editSearch.text.toString().trim()).apply()
        }
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?,
                                        position: Int, id: Long) {
                val key = engines.getOrNull(position)?.key ?: "google"
                prefs.edit().putString("search_engine", key).apply()
                editSearch.isEnabled = key == "custom"
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Custom user agent
        val editUa = findViewById<EditText>(R.id.editUserAgent)
        editUa.setText(prefs.getString("custom_user_agent", ""))
        editUa.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                prefs.edit().putString("custom_user_agent", editUa.text.toString()).apply()
            }
        }

        // Clear data buttons
        findViewById<Button>(R.id.btnClearCache).setOnClickListener {
            android.webkit.WebView(this).clearCache(true)
            Toast.makeText(this, "Cache cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnClearCookies).setOnClickListener {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            Toast.makeText(this, "Cookies cleared", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btnClearHistory).setOnClickListener {
            Store.get(this).clearHistory()
            Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
        }

        val switchRemote = findViewById<android.widget.Switch>(R.id.switchRemoteDebug)
        switchRemote.isChecked = prefs.getBoolean("remote_debugging", false)
        switchRemote.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("remote_debugging", checked).apply()
            Toast.makeText(this,
                if (checked) "Restart the app. Devices on your tailnet will be able to debug this browser."
                else "Restart the app to stop remote debugging", Toast.LENGTH_LONG).show()
        }
        findViewById<android.widget.TextView>(R.id.versionText).text = try {
            "v" + packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) { "" }

        // DevTools ports
        val editHttpPort = findViewById<EditText>(R.id.editCdpHttpPort)
        val editWsPort = findViewById<EditText>(R.id.editCdpWsPort)
        editHttpPort.setText(prefs.getInt("cdp_http_port", 9222).toString())
        editWsPort.setText(prefs.getInt("cdp_ws_port", 9223).toString())

        editHttpPort.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val port = editHttpPort.text.toString().toIntOrNull() ?: 9222
                prefs.edit().putInt("cdp_http_port", port).apply()
            }
        }
        editWsPort.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                val port = editWsPort.text.toString().toIntOrNull() ?: 9223
                prefs.edit().putInt("cdp_ws_port", port).apply()
            }
        }
    }
}
