package com.unixshells.devbrowser.inspector

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AuditTest {
    private fun req(url: String, type: String, bytes: Long, status: Int = 200, mime: String = "", headers: Map<String, String> = emptyMap(),
                    protocol: String = "h2", state: String = "secure") =
        NetRequest(url, url, "GET", type, LinkedHashMap(), false, null, 0.0, 0.0, "").apply {
            this.status = status; encodedSize = bytes; mimeType = mime; this.protocol = protocol; securityState = state
            responseHeaders.putAll(headers); finished = true
        }

    private fun check(r: AuditReport, category: String, title: String) =
        r.categories.first { it.name == category }.checks.first { it.title == title }

    private val cleanDom = JSONObject("""{"viewport":"width=device-width, initial-scale=1","lang":"en","title":"Shop","description":"Buy things",
        "canonical":true,"doctype":true,"images":3,"noAlt":0,"oversized":0,"unlabeled":0,"unnamed":0,"smallTargets":0,"lowContrast":0,
        "textChecked":40,"blockingJs":[],"badLinks":0,"nodes":320}""")

    @Test fun aCleanPageScoresFullMarks() {
        val timings = PageTimings(120.0, 900.0, 1400.0, 800.0, 1500.0, 0.01, 0, 0.0, 4000)
        val r = AuditModel.build("https://shop.example/", cleanDom, timings, listOf(
            req("https://shop.example/", "Document", 9000, mime = "text/html", headers = mapOf("Content-Encoding" to "br")),
            req("https://shop.example/app.js", "Script", 80_000, mime = "application/javascript", headers = mapOf("content-encoding" to "gzip", "Cache-Control" to "max-age=31536000")),
        ), 0, 1_700_000_000)
        assertEquals(listOf("Performance", "Best practices", "Accessibility", "SEO"), r.categories.map { it.name })
        r.categories.forEach { c -> assertEquals(c.name + ": " + c.checks.filter { it.state != CheckState.PASS }.map { it.title + "=" + it.state }, 100, c.score) }
        // No certificate details in this log, so expiry is reported as unknown and does not count.
        assertEquals(CheckState.INFO, check(r, "Best practices", "Certificate expiry").state)
    }

    @Test fun problemsAreFoundAndListed() {
        val dom = JSONObject(cleanDom.toString()).put("viewport", JSONObject.NULL).put("lang", "").put("noAlt", 4)
            .put("noAltItems", org.json.JSONArray(listOf("https://slow.example/hero.png"))).put("lowContrast", 9).put("nodes", 2100)
            .put("blockingJs", org.json.JSONArray(listOf("https://slow.example/a.js", "https://slow.example/b.js", "https://slow.example/c.js")))
            .put("title", "").put("description", JSONObject.NULL)
        val timings = PageTimings(2400.0, 3500.0, 5200.0, 4000.0, 6000.0, 0.31, 6, 900.0, 4000)
        val r = AuditModel.build("https://slow.example/", dom, timings, listOf(
            req("https://slow.example/", "Document", 60_000, mime = "text/html", protocol = "http/1.1"),
            req("https://slow.example/big.js", "Script", 5_000_000, mime = "application/javascript"),
            req("http://ads.example/pixel.gif", "Image", 100, state = "insecure", headers = mapOf("Cache-Control" to "no-store")),
            req("https://slow.example/missing.css", "Stylesheet", 0, status = 404),
        ), 5, 1_700_000_000)
        assertEquals(CheckState.FAIL, check(r, "Performance", "Largest contentful paint").state)
        assertEquals(CheckState.FAIL, check(r, "Performance", "Cumulative layout shift").state)
        assertEquals(CheckState.FAIL, check(r, "Performance", "Page weight").state)
        assertEquals(CheckState.FAIL, check(r, "Performance", "Render-blocking scripts").state)
        assertEquals(3, check(r, "Performance", "Render-blocking scripts").items.size)
        assertEquals(CheckState.WARN, check(r, "Performance", "Text compression").state)
        assertEquals(CheckState.FAIL, check(r, "Performance", "DOM size").state)
        assertEquals(CheckState.FAIL, check(r, "Best practices", "No unencrypted requests").state)
        assertEquals(listOf("http://ads.example"), check(r, "Best practices", "No unencrypted requests").items)
        assertEquals(CheckState.FAIL, check(r, "Best practices", "No console errors").state)
        assertEquals(CheckState.WARN, check(r, "Best practices", "No failed requests").state)
        assertEquals(CheckState.WARN, check(r, "Best practices", "HTTP/2 or newer").state)
        assertEquals(CheckState.FAIL, check(r, "Best practices", "Mobile viewport").state)
        assertEquals(CheckState.FAIL, check(r, "Accessibility", "Page language").state)
        assertEquals(CheckState.FAIL, check(r, "Accessibility", "Image alt text").state)
        assertEquals(CheckState.FAIL, check(r, "Accessibility", "Text contrast").state)
        assertEquals(CheckState.FAIL, check(r, "SEO", "Page title").state)
        assertEquals(CheckState.WARN, check(r, "SEO", "Meta description").state)
        assertTrue(r.categories.all { it.score < 80 })
    }

    @Test fun localServersSkipDeploymentChecks() {
        val r = AuditModel.build("http://localhost:5173/", cleanDom, null, listOf(
            req("http://localhost:5173/", "Document", 9000, mime = "text/html", protocol = "http/1.1", state = "secure"),
            req("http://localhost:5173/src/main.js", "Script", 90_000, mime = "application/javascript", protocol = "http/1.1"),
        ), 0, 1_700_000_000)
        for (title in listOf("Text compression", "Caching of static files"))
            assertEquals(title, CheckState.INFO, check(r, "Performance", title).state)
        assertEquals(CheckState.INFO, check(r, "Best practices", "Served over HTTPS").state)
        assertEquals(CheckState.INFO, check(r, "Best practices", "HTTP/2 or newer").state)
        assertEquals(CheckState.INFO, check(r, "Performance", "Largest contentful paint").state)
    }

    /** Against real Chromium: the audit reloads the test page and reports on what is really in it. */
    @Test fun auditsALivePage() {
        val chrome = Chrome.start(9349)
        assumeTrue("Chromium not installed", chrome != null)
        val server = TestPages.startServer()
        val ui = Executors.newSingleThreadExecutor()
        fun <T> on(block: () -> T): T = ui.submit<T> { block() }.get(10, TimeUnit.SECONDS)
        try {
            val session = InspectorSession(chrome!!.pageWs) { block -> ui.execute(block) }
            on { session.start(); session.send("Page.navigate", jsonOf("url" to "http://127.0.0.1:" + server.port + "/demo")) }
            Thread.sleep(1500)
            on { session.audit.run() }
            val end = System.currentTimeMillis() + 40_000
            while (System.currentTimeMillis() < end && on { session.audit.running }) Thread.sleep(100)
            val r = on { session.audit.report }
            assertNotNull("audit failed: " + on { session.audit.error }, r)
            r!!.categories.forEach { c -> println("AUDIT " + c.name + " " + c.score + ": " + c.checks.joinToString("; ") { it.title + "=" + it.state + " (" + it.detail + ")" }) }
            assertEquals(CheckState.PASS, check(r, "SEO", "Page title").state)
            assertEquals("Acme Dashboard", check(r, "SEO", "Page title").detail)
            assertEquals(CheckState.PASS, check(r, "Accessibility", "Page language").state)
            assertEquals(CheckState.PASS, check(r, "Best practices", "Mobile viewport").state)
            assertEquals(CheckState.PASS, check(r, "SEO", "Page status").state)
            // The demo page calls /api/broken (HTTP 500) and throws from a timer.
            assertTrue(check(r, "Best practices", "No failed requests").state != CheckState.PASS)
            assertTrue(check(r, "Best practices", "No console errors").state != CheckState.PASS)
            // Its nav links to routes the test server does not serve are real hrefs, so they are crawlable.
            assertEquals(CheckState.PASS, check(r, "SEO", "Crawlable links").state)
            session.close()
        } finally {
            chrome?.stop()
            server.shutdown()
            ui.shutdown()
        }
    }
}
