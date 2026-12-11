package com.unixshells.devbrowser

import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

data class DevicePreset(val key: String, val label: String, val width: Int, val height: Int,
                        val dpr: Double, val mobile: Boolean)

data class NetworkPreset(val key: String, val label: String, val offline: Boolean,
                         val latencyMs: Double, val downBps: Double, val upBps: Double)

/** A request override: redirect matching URLs, or answer them with a fixed body. */
data class OverrideRule(val pattern: String, val redirectTo: String?, val body: String?)

/** Emulation and network settings applied to the active tab over CDP. Persisted. */
data class DevState(
    var device: String = "",
    var colorScheme: String = "",
    var reducedMotion: Boolean = false,
    var network: String = "",
    var cpu: Int = 1,
    var cacheDisabled: Boolean = false,
    var blocked: List<String> = emptyList(),
    var headers: Map<String, String> = emptyMap(),
    var rules: List<OverrideRule> = emptyList(),
) {
    val isActive get() = device.isNotEmpty() || colorScheme.isNotEmpty() || reducedMotion ||
        network.isNotEmpty() || cpu > 1 || cacheDisabled || blocked.isNotEmpty() ||
        headers.isNotEmpty() || rules.isNotEmpty()

    fun toJson(): String = JSONObject()
        .put("device", device).put("colorScheme", colorScheme).put("reducedMotion", reducedMotion)
        .put("network", network).put("cpu", cpu).put("cacheDisabled", cacheDisabled)
        .put("blocked", JSONArray(blocked))
        .put("headers", JSONObject(headers as Map<*, *>))
        .put("rules", JSONArray(rules.map {
            JSONObject().put("pattern", it.pattern).put("redirectTo", it.redirectTo).put("body", it.body)
        }))
        .toString()

    companion object {
        fun fromJson(s: String?): DevState = try {
            val o = JSONObject(s ?: "{}")
            val h = o.optJSONObject("headers") ?: JSONObject()
            val b = o.optJSONArray("blocked") ?: JSONArray()
            val r = o.optJSONArray("rules") ?: JSONArray()
            DevState(
                device = o.optString("device"),
                colorScheme = o.optString("colorScheme"),
                reducedMotion = o.optBoolean("reducedMotion"),
                network = o.optString("network"),
                cpu = o.optInt("cpu", 1),
                cacheDisabled = o.optBoolean("cacheDisabled"),
                blocked = (0 until b.length()).map { b.getString(it) },
                headers = h.keys().asSequence().associateWith { h.getString(it) },
                rules = (0 until r.length()).map { i ->
                    val x = r.getJSONObject(i)
                    OverrideRule(
                        x.getString("pattern"),
                        x.optString("redirectTo").takeIf { x.has("redirectTo") && !x.isNull("redirectTo") },
                        x.optString("body").takeIf { x.has("body") && !x.isNull("body") },
                    )
                },
            )
        } catch (e: Exception) {
            DevState()
        }
    }
}

class DevSession(
    private val prefs: SharedPreferences,
    private val cdpPort: () -> Int,
    private val devtoolsPort: Int,
    private val viewWidthDp: () -> Int,
) {
    companion object {
        private const val TAG = "DevSession"

        val DEVICES = listOf(
            DevicePreset("phone_s", "Small phone", 360, 640, 3.0, true),
            DevicePreset("phone", "Phone", 393, 852, 3.0, true),
            DevicePreset("phone_l", "Large phone", 430, 932, 3.0, true),
            DevicePreset("tablet", "Tablet", 820, 1180, 2.0, true),
            DevicePreset("laptop", "Laptop", 1280, 800, 1.0, false),
            DevicePreset("desktop", "Desktop", 1440, 900, 1.0, false),
        )

        // Throughput in bytes/s, matching DevTools' built-in presets.
        val NETWORKS = listOf(
            NetworkPreset("fast4g", "Fast 4G", false, 165.0, 1_012_500.0, 168_750.0),
            NetworkPreset("fast3g", "Fast 3G", false, 562.5, 180_000.0, 84_375.0),
            NetworkPreset("slow3g", "Slow 3G", false, 2000.0, 50_000.0, 50_000.0),
            NetworkPreset("offline", "Offline", true, 0.0, 0.0, 0.0),
        )

        /** DevTools-style URL pattern: '*' matches anything, otherwise a substring match. */
        fun globMatches(pattern: String, url: String): Boolean {
            if (!pattern.contains('*')) return url.contains(pattern)
            val re = pattern.split('*').joinToString(".*") { Regex.escape(it) }
            return Regex(re).containsMatchIn(url)
        }

        fun guessContentType(rule: OverrideRule, url: String): String {
            val body = rule.body?.trimStart() ?: ""
            val path = url.substringBefore('?')
            return when {
                path.endsWith(".js") || path.endsWith(".mjs") -> "application/javascript"
                path.endsWith(".css") -> "text/css"
                body.startsWith("{") || body.startsWith("[") -> "application/json"
                body.startsWith("<") -> "text/html; charset=utf-8"
                else -> "text/plain; charset=utf-8"
            }
        }
    }

    var state: DevState = DevState.fromJson(prefs.getString("dev_state", null))
        private set

    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var client: CdpClient? = null

    fun update(change: (DevState) -> Unit) {
        change(state)
        prefs.edit().putString("dev_state", state.toJson()).apply()
        exec.execute { client?.let { applyAll(it) } }
    }

    /** (Re)connects to the active tab's target and applies the current state. */
    fun attach(tabUrl: String) = exec.execute {
        client?.close()
        client = null
        Thread.sleep(250) // let the newly shown WebView report itself visible
        var id: String? = null
        for (attempt in 0 until 5) {
            id = try {
                Cdp.findActivePage(cdpPort(), tabUrl, devtoolsPort)
            } catch (e: Exception) {
                Log.e(TAG, "Target lookup failed: ${e.message}")
                null
            }
            if (id != null) break
            Thread.sleep(400)
        }
        val pageId = id ?: return@execute
        val c = CdpClient("ws://127.0.0.1:${cdpPort()}/devtools/page/$pageId", ::onEvent)
        client = c
        applyAll(c)
    }

    private fun applyAll(c: CdpClient) {
        val s = state
        val preset = DEVICES.firstOrNull { it.key == s.device }
        if (preset != null) {
            val scale = minOf(1.0, viewWidthDp().coerceAtLeast(1).toDouble() / preset.width)
            c.send("Emulation.setDeviceMetricsOverride", JSONObject()
                .put("width", preset.width).put("height", preset.height)
                .put("deviceScaleFactor", preset.dpr).put("mobile", preset.mobile)
                .put("scale", scale))
        } else {
            c.send("Emulation.clearDeviceMetricsOverride")
        }

        val features = JSONArray()
            .put(JSONObject().put("name", "prefers-color-scheme").put("value", s.colorScheme))
            .put(JSONObject().put("name", "prefers-reduced-motion")
                .put("value", if (s.reducedMotion) "reduce" else ""))
        c.send("Emulation.setEmulatedMedia", JSONObject().put("media", "").put("features", features))
        c.send("Emulation.setCPUThrottlingRate", JSONObject().put("rate", s.cpu))

        val net = NETWORKS.firstOrNull { it.key == s.network }
        c.send("Network.enable")
        c.send("Network.emulateNetworkConditions", JSONObject()
            .put("offline", net?.offline ?: false)
            .put("latency", net?.latencyMs ?: 0.0)
            .put("downloadThroughput", net?.downBps ?: -1.0)
            .put("uploadThroughput", net?.upBps ?: -1.0))
        c.send("Network.setCacheDisabled", JSONObject().put("cacheDisabled", s.cacheDisabled))
        c.send("Network.setBlockedURLs", JSONObject().put("urls", JSONArray(s.blocked)))
        c.send("Network.setExtraHTTPHeaders", JSONObject().put("headers", JSONObject(s.headers as Map<*, *>)))
        val needsNetwork = net != null || s.cacheDisabled || s.blocked.isNotEmpty() || s.headers.isNotEmpty()
        if (!needsNetwork) c.send("Network.disable")

        if (s.rules.isEmpty()) {
            c.send("Fetch.disable")
        } else {
            val patterns = JSONArray()
            s.rules.forEach {
                val p = if (it.pattern.contains('*')) it.pattern else "*${it.pattern}*"
                patterns.put(JSONObject().put("urlPattern", p).put("requestStage", "Request"))
            }
            c.send("Fetch.enable", JSONObject().put("patterns", patterns))
        }
    }

    private fun onEvent(method: String, params: JSONObject) {
        if (method != "Fetch.requestPaused") return
        val c = client ?: return
        val requestId = params.getString("requestId")
        val url = params.getJSONObject("request").getString("url")
        val rule = state.rules.firstOrNull { globMatches(it.pattern, url) }
        when {
            rule?.redirectTo != null && rule.redirectTo != url -> c.send("Fetch.continueRequest",
                JSONObject().put("requestId", requestId).put("url", rule.redirectTo))
            rule?.body != null -> c.send("Fetch.fulfillRequest", JSONObject()
                .put("requestId", requestId)
                .put("responseCode", 200)
                .put("responseHeaders", JSONArray()
                    .put(JSONObject().put("name", "Content-Type").put("value", guessContentType(rule, url)))
                    .put(JSONObject().put("name", "Access-Control-Allow-Origin").put("value", "*"))
                    .put(JSONObject().put("name", "Cache-Control").put("value", "no-store")))
                .put("body", Base64.encodeToString(rule.body.toByteArray(), Base64.NO_WRAP)))
            else -> c.send("Fetch.continueRequest", JSONObject().put("requestId", requestId))
        }
    }

    /** Captures a PNG of the viewport, or of the whole page when [fullPage]. */
    fun screenshot(fullPage: Boolean, cb: (ByteArray?, String?) -> Unit) = exec.execute {
        val c = client ?: return@execute cb(null, "Not connected to the page yet")
        fun capture(params: JSONObject) {
            c.send("Page.captureScreenshot", params.put("format", "png")) { reply ->
                val data = reply.optJSONObject("result")?.optString("data")
                if (data.isNullOrEmpty()) {
                    cb(null, reply.optJSONObject("error")?.optString("message") ?: "Capture failed")
                } else {
                    cb(Base64.decode(data, Base64.DEFAULT), null)
                }
            }
        }
        if (!fullPage) return@execute capture(JSONObject())
        c.send("Page.getLayoutMetrics") { reply ->
            val r = reply.optJSONObject("result")
            val size = r?.optJSONObject("cssContentSize") ?: r?.optJSONObject("contentSize")
            if (size == null) {
                capture(JSONObject())
            } else {
                val w = size.optDouble("width").coerceAtLeast(1.0)
                val h = size.optDouble("height").coerceIn(1.0, 16000.0)
                capture(JSONObject().put("captureBeyondViewport", true).put("clip", JSONObject()
                    .put("x", 0).put("y", 0).put("width", w).put("height", h).put("scale", 1)))
            }
        }
    }

    fun close() = exec.execute { client?.close(); client = null }
}
