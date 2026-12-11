package com.unixshells.devbrowser.inspector

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SecurityTest {
    private fun req(url: String, state: String = "", details: JSONObject? = null, mixed: String = "none", error: String? = null) =
        NetRequest(url, url, "GET", "Other", LinkedHashMap(), false, null, 0.0, 0.0, "").apply {
            securityState = state; security = details; mixedContent = mixed
            if (error != null) { failed = true; errorText = error }
        }

    private val details = JSONObject("""{"protocol":"TLS 1.3","keyExchange":"","keyExchangeGroup":"X25519","cipher":"AES_128_GCM",
        "subjectName":"example.com","sanList":["example.com","www.example.com"],"issuer":"R11",
        "validFrom":1700000000,"validTo":1707776000,"certificateTransparencyCompliance":"compliant"}""")

    @Test fun originsIgnoreNonNetworkUrls() {
        assertEquals("https://example.com", SecurityModel.originOf("https://Example.com/a/b?c#d"))
        assertEquals("http://127.0.0.1:3000", SecurityModel.originOf("http://127.0.0.1:3000/"))
        assertEquals("https://example.com", SecurityModel.originOf("https://user:pw@example.com/x"))
        assertNull(SecurityModel.originOf("data:text/html,hi"))
        assertNull(SecurityModel.originOf("about:blank"))
    }

    @Test fun summarizesASecurePageWithInsecureSubresources() {
        val s = SecurityModel.summarize("https://example.com/", listOf(
            req("https://example.com/", "secure", details),
            req("https://example.com/app.js", "secure", details),
            req("http://cdn.example.net/pixel.gif", "insecure", mixed = "optionally-blockable"),
            req("https://fonts.example.org/a.woff2", "secure", details),
            req("data:image/png;base64,AAAA"),
        ))
        val page = s.page!!
        assertEquals(OriginState.SECURE, page.state)
        assertEquals(2, page.requests)
        assertEquals("TLS 1.3", page.cert!!.protocol)
        assertEquals("X25519", page.cert!!.keyExchange)
        assertEquals(listOf("example.com", "www.example.com"), page.cert!!.sans)
        assertEquals(90, page.cert!!.daysLeft(1700000000))
        assertEquals(-1, page.cert!!.daysLeft(1707776001))
        assertEquals(3, s.origins.size)
        assertEquals(listOf("http://cdn.example.net"), s.insecureOrigins.map { it.origin })
        assertEquals(1, s.insecureOrigins[0].mixed)
    }

    @Test fun localHttpIsNeutralAndCertErrorsWin() {
        val local = SecurityModel.summarize("http://localhost:3000/", listOf(req("http://localhost:3000/", "secure")))
        assertEquals(OriginState.LOCAL, local.page!!.state)
        assertTrue(local.insecureOrigins.isEmpty())

        val bad = SecurityModel.summarize("https://expired.example.com/", listOf(
            req("https://expired.example.com/", error = "net::ERR_CERT_DATE_INVALID"),
            req("https://expired.example.com/", "secure", details),
        ))
        assertEquals(OriginState.INSECURE, bad.page!!.state)
        assertEquals("net::ERR_CERT_DATE_INVALID", bad.page!!.certError)
    }

    /** Against real Chromium: a TLS page reports its certificate through the Network domain. */
    @Test fun readsTheCertificateOfALiveTlsPage() {
        val chrome = Chrome.start(9345, "--ignore-certificate-errors")
        assumeTrue("Chromium not installed", chrome != null)
        val server = TestPages.startServer(https = true)
        val ui = Executors.newSingleThreadExecutor()
        try {
            val session = InspectorSession(chrome!!.pageWs) { block -> ui.execute(block) }
            val base = "https://127.0.0.1:" + server.port
            ui.submit { session.start(); session.security.enable(); session.send("Page.navigate", jsonOf("url" to "$base/")) }.get(5, TimeUnit.SECONDS)
            val end = System.currentTimeMillis() + 10_000
            var page: OriginSecurity? = null
            while (System.currentTimeMillis() < end && page?.cert == null) {
                Thread.sleep(100)
                page = ui.submit<OriginSecurity?> { session.security.summary().page }.get(5, TimeUnit.SECONDS)
            }
            val cert = page?.cert
            assertNotNull("no certificate reported for $base", cert)
            println("SECURITY live: state=" + page!!.state + " protocol=" + cert!!.protocol + " kx=" + cert.keyExchange + " cipher=" + cert.cipher +
                " subject=" + cert.subject + " issuer=" + cert.issuer + " sans=" + cert.sans + " notes=" + session.security.notes.map { it.title })
            assertTrue(cert.protocol.startsWith("TLS"))
            assertEquals("loupe.test", cert.subject)
            assertTrue("127.0.0.1" in cert.sans)
            assertTrue(cert.validTo > cert.validFrom)
            session.close()
        } finally {
            chrome?.stop()
            server.shutdown()
            ui.shutdown()
        }
    }
}
