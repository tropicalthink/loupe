package com.unixshells.devbrowser.inspector

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL

/** Pages served to headless Chromium for the inspector tests. */
object TestPages {
    // src/app.ts is the "original"; app.js is identical code mapped line-for-line.
    val APP_SRC = listOf(
        "function add(a, b) {",
        "  const sum = a + b;",
        "  return sum;",
        "}",
        "window.add = add;",
    )

    private fun vlq(v: Int): String {
        val b64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        var x = if (v < 0) ((-v) shl 1) or 1 else v shl 1
        val sb = StringBuilder()
        do { var d = x and 31; x = x ushr 5; if (x > 0) d = d or 32; sb.append(b64[d]) } while (x > 0)
        return sb.toString()
    }

    val PAGE = """<!doctype html><html><head><title>Inspector test</title>
        <style>#box { color: rgb(255, 0, 0); padding: 4px; }</style>
        <script src="/app.js"></script></head>
        <body><div id="box" class="card">Hello box</div><p>para</p>
        <script>
          console.log('hello %d', 42, {a: 1, b: 'x'});
          console.warn('careful');
          localStorage.setItem('k1', 'v1');
          document.cookie = 'c1=cookieval; path=/';
          var req = indexedDB.open('testdb', 1);
          req.onupgradeneeded = function(){ req.result.createObjectStore('items', {keyPath: 'id'}); };
          req.onsuccess = function(){ var tx = req.result.transaction('items','readwrite'); tx.objectStore('items').put({id: 1, name: 'one'}); };
          setTimeout(function(){ throw new Error('boom'); }, 10);
        </script></body></html>"""

    /** A small, realistic app page for screenshots. */
    val DEMO = """<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Acme Dashboard</title>
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <style>
          :root { --brand: #5ab0ff; --radius: 12px; }
          body { margin: 0; font: 15px/1.5 system-ui, sans-serif; color: #1d2330; background: #f5f7fb; }
          .nav { display: flex; gap: 16px; padding: 12px 20px; background: white; border-bottom: 1px solid #e3e8ef; }
          .card { background: white; border-radius: var(--radius); padding: 16px 20px; margin: 16px; box-shadow: 0 1px 3px rgba(0,0,0,.08); }
          .card h2 { margin: 0 0 8px; font-size: 18px; color: #0e1a2b; }
          .btn { background: var(--brand); color: white; border: 0; padding: 8px 14px; border-radius: 8px; }
          .btn:hover { background: #3d8fe0; }
        </style>
        <script src="/app.js"></script></head>
        <body>
          <nav class="nav"><a href="/">Home</a><a href="/reports">Reports</a><a href="/settings">Settings</a></nav>
          <main id="app">
            <section class="card" id="revenue"><h2>Revenue</h2><p>Up 12% this week</p><button class="btn" data-action="refresh">Refresh</button></section>
            <section class="card"><h2>Users</h2><ul id="users"></ul></section>
          </main>
          <!-- analytics placeholder -->
          <script>
            localStorage.setItem('theme', 'dark');
            localStorage.setItem('session', JSON.stringify({user: 'ada', role: 'admin', exp: 1767225600}));
            localStorage.setItem('featureFlags', '{"newNav":true,"beta":false}');
            sessionStorage.setItem('tab', 'overview');
            document.cookie = 'sid=f3a9c2e1b7; path=/';
            document.cookie = 'consent=granted; path=/; max-age=31536000';
            var req = indexedDB.open('acme-cache', 3);
            req.onupgradeneeded = function(){ req.result.createObjectStore('users', {keyPath: 'id'}); req.result.createObjectStore('drafts', {autoIncrement: true}); };
            req.onsuccess = function(){ var s = req.result.transaction('users','readwrite').objectStore('users');
              s.put({id: 1, name: 'Ada', email: 'ada@example.com'}); s.put({id: 2, name: 'Linus', email: 'linus@example.com'}); };
            console.info('App booted in %dms', 184);
            console.log('Loaded config', {env: 'staging', version: '2.4.1', features: ['newNav', 'search'], retries: 3});
            fetch('/api/users').then(r => r.json()).then(users => {
              console.log('users', users);
              document.getElementById('users').innerHTML = users.map(u => '<li>' + u.name + '</li>').join('');
            });
            fetch('/api/metrics?range=7d', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({range: '7d'})});
            fetch('/api/broken').then(r => { if (!r.ok) console.warn('Metrics service returned', r.status); });
            setTimeout(function loadWidgets(){ undefinedWidget.render(); }, 30);
          </script>
        </body></html>"""

    /** With [https] the server presents a self-signed certificate for 127.0.0.1. */
    fun startServer(https: Boolean = false): MockWebServer = MockWebServer().apply {
        if (https) {
            val cert = okhttp3.tls.HeldCertificate.Builder().commonName("loupe.test")
                .addSubjectAlternativeName("127.0.0.1").addSubjectAlternativeName("loupe.test").build()
            useHttps(okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        }
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                fun ok(type: String, body: String) = MockResponse().setHeader("Content-Type", type).setBody(body)
                return when (request.path?.substringBefore('?')) {
                    "/app.js.map" -> {
                        val mappings = APP_SRC.indices.joinToString(";") { i -> "AA" + (if (i == 0) "A" else vlq(1)) + "A" }
                        ok("application/json", JSONObject().put("version", 3).put("sources", JSONArray().put("src/app.ts"))
                            .put("sourcesContent", JSONArray().put(APP_SRC.joinToString("\n"))).put("mappings", mappings).toString())
                    }
                    "/app.js" -> ok("application/javascript", APP_SRC.joinToString("\n") + "\n//# sourceMappingURL=app.js.map")
                    "/api.json" -> ok("application/json", "{\"ok\":true,\"items\":[1,2,3]}")
                    "/api/users" -> ok("application/json", "[{\"id\":1,\"name\":\"Ada\",\"role\":\"admin\"},{\"id\":2,\"name\":\"Linus\",\"role\":\"dev\"}]")
                    "/api/metrics" -> ok("application/json", "{\"visits\":1832,\"conversion\":0.034}")
                    "/api/broken" -> MockResponse().setResponseCode(500).setBody("upstream timeout")
                    "/demo" -> ok("text/html", DEMO)
                    "/" -> ok("text/html", PAGE)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        start(java.net.InetAddress.getByName("127.0.0.1"), 0)
    }
}

/** Headless Chromium with a remote-debugging port; null when it isn't installed. */
class Chrome private constructor(val process: Process, val pageWs: String) {
    fun stop() { process.destroy() }

    companion object {
        fun start(port: Int, vararg extraArgs: String): Chrome? {
            val bin = listOf("/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/google-chrome").firstOrNull { File(it).exists() }
                ?: return null
            val profile = File.createTempFile("cdp", "").apply { delete(); mkdirs() }
            val p = ProcessBuilder(bin, "--headless=new", "--no-sandbox", "--disable-gpu", "--remote-debugging-port=$port",
                "--window-size=412,900", "--user-data-dir=${profile.absolutePath}", *extraArgs, "about:blank").redirectErrorStream(true)
                .redirectOutput(File(profile, "log.txt")).start()
            for (i in 0 until 50) {
                try {
                    val ws = JSONArray(URL("http://127.0.0.1:$port/json").readText()).let { a ->
                        (0 until a.length()).map { a.getJSONObject(it) }.first { it.optString("type") == "page" }.getString("webSocketDebuggerUrl")
                    }
                    return Chrome(p, ws)
                } catch (e: Exception) { Thread.sleep(200) }
            }
            p.destroy()
            return null
        }
    }
}
