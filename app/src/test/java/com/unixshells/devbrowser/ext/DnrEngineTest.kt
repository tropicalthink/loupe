package com.unixshells.devbrowser.ext

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class DnrEngineTest {
    private fun rule(json: String, id: Int = 1) = DnrEngine.parseRule(JSONObject(json).put("id", id), "x", "r")!!
    private fun engine(vararg rules: String) = DnrEngine(rules.mapIndexed { i, r -> rule(r, i + 1) })

    @Test fun urlFilterSyntax() {
        val f = UrlFilter("||ads.example.com^")
        assertTrue(f.matches("https://ads.example.com/x.js"))
        assertTrue(f.matches("https://cdn.ads.example.com/"))
        assertTrue(!f.matches("https://notads.example.com/"))
        assertTrue(!f.matches("https://ads.example.community/"))
        assertTrue(UrlFilter("|https://a.com/p|").matches("https://a.com/p"))
        assertTrue(!UrlFilter("|https://a.com/p|").matches("https://a.com/p2"))
        assertTrue(UrlFilter("/banner/*/img^").matches("http://x.org/banner/foo/img?x"))
        assertEquals("doubleclick", UrlFilter.indexToken("||doubleclick.net^"))
        assertNull(UrlFilter.indexToken("*ad*"))
    }

    @Test fun precedence() {
        val e = engine(
            """{"action":{"type":"block"},"condition":{"urlFilter":"||tracker.io^"}}""",
            """{"action":{"type":"allow"},"condition":{"urlFilter":"||tracker.io/ok.js","initiatorDomains":["good.com"]}}""",
            """{"priority":3,"action":{"type":"block"},"condition":{"urlFilter":"||tracker.io/hard.js"}}""",
            """{"priority":2,"action":{"type":"allow"},"condition":{"urlFilter":"||tracker.io/hard.js"}}""",
        )
        assertTrue(e.evaluate(DnrRequest("https://tracker.io/a.js", "script", initiator = "https://site.com/"))?.action is DnrAction.Block)
        assertTrue(e.evaluate(DnrRequest("https://tracker.io/ok.js", "script", initiator = "https://www.good.com/"))?.action is DnrAction.Allow)
        assertTrue(e.evaluate(DnrRequest("https://tracker.io/ok.js", "script", initiator = "https://bad.com/"))?.action is DnrAction.Block)
        assertTrue(e.evaluate(DnrRequest("https://tracker.io/hard.js", "script"))?.action is DnrAction.Block)
        // Rules without resourceTypes never apply to the main frame.
        assertNull(e.evaluate(DnrRequest("https://tracker.io/", "main_frame")))
    }

    @Test fun conditions() {
        val e = engine(
            """{"action":{"type":"block"},"condition":{"requestDomains":["ads.net"],"domainType":"thirdParty","resourceTypes":["image"]}}""",
        )
        assertNotNull(e.evaluate(DnrRequest("https://img.ads.net/p.gif", "image", initiator = "https://news.com/")))
        assertNull(e.evaluate(DnrRequest("https://img.ads.net/p.gif", "image", initiator = "https://www.ads.net/")))
        assertNull(e.evaluate(DnrRequest("https://img.ads.net/p.gif", "script", initiator = "https://news.com/")))
    }

    @Test fun redirects() {
        val r = rule("""{"action":{"type":"redirect","redirect":{"transform":{"queryTransform":{"removeParams":["utm_source","fbclid"]}}}},"condition":{"urlFilter":"utm_source=","resourceTypes":["main_frame"]}}""")
        assertEquals("https://a.com/p?x=1", DnrEngine.redirectTarget(r, "https://a.com/p?x=1&utm_source=tw&fbclid=9"))
        val r2 = rule("""{"action":{"type":"redirect","redirect":{"extensionPath":"/web_accessible_resources/noop.js"}},"condition":{"urlFilter":"||g.com/ga.js"}}""")
        assertEquals("extension:web_accessible_resources/noop.js", DnrEngine.redirectTarget(r2, "https://g.com/ga.js"))
    }

    /** Runs the real uBO Lite rulesets when a copy is unpacked at UBOL_DIR. */
    @Test fun ubolRulesets() {
        val dir = System.getenv("UBOL_DIR")?.let(::File)
        assumeTrue("set UBOL_DIR to an unpacked uBO Lite", dir?.isDirectory == true)
        val t0 = System.nanoTime()
        val pkg = ExtensionPackage(dir!!)
        val rules = pkg.rulesets.filter { it.third }.flatMap { (id, path, _) -> DnrEngine.parseRules(pkg.file(path)!!.readText(), pkg.id, id) }
        val e = DnrEngine(rules)
        val loadMs = (System.nanoTime() - t0) / 1e6
        val page = "https://www.cnn.com/"
        fun verdict(url: String, type: String) = e.evaluate(DnrRequest(url, type, initiator = page))?.action
        val blocked = listOf(
            "https://securepubads.g.doubleclick.net/tag/js/gpt.js" to "script",
            "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js" to "script",
            "https://www.google-analytics.com/analytics.js" to "script",
            "https://connect.facebook.net/en_US/fbevents.js" to "script",
            "https://ib.adnxs.com/ut/v3/prebid" to "xmlhttprequest",
            "https://static.criteo.net/js/ld/publishertag.js" to "script",
        )
        val allowed = listOf(
            "https://www.cnn.com/index.html" to "sub_frame",
            "https://cdn.cnn.com/cnn/.e/css/3.0/global.css" to "stylesheet",
            "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js" to "script",
            "https://fonts.gstatic.com/s/roboto/v30/x.woff2" to "font",
        )
        val misses = blocked.filter { (u, t) -> verdict(u, t).let { it !is DnrAction.Block && it !is DnrAction.Redirect } }
        val wrong = allowed.filter { (u, t) -> verdict(u, t).let { it is DnrAction.Block } }
        // Speed: typical page fan-out, a few thousand lookups.
        val urls = (blocked + allowed).map { it.first }
        val n = 20000
        val t1 = System.nanoTime()
        for (i in 0 until n) e.evaluate(DnrRequest(urls[i % urls.size] + "?v=" + i, "script", initiator = page))
        val perReqUs = (System.nanoTime() - t1) / 1e3 / n
        println("UBOL rules=${rules.size} generic=${e.genericCount} load=${loadMs.toInt()}ms perRequest=${"%.1f".format(perReqUs)}us misses=$misses wrong=$wrong")
        assertTrue("not blocked: $misses", misses.isEmpty())
        assertTrue("wrongly blocked: $wrong", wrong.isEmpty())
        assertTrue("too slow: $perReqUs us", perReqUs < 200)
    }
}
