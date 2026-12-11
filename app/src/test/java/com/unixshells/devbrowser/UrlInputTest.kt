package com.unixshells.devbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UrlInputTest {

    @Before
    fun reset() {
        UrlInput.configure("google", "")
    }

    @Test
    fun resolveKeepsExplicitSchemes() {
        assertEquals("https://example.com/a", UrlInput.resolve("https://example.com/a"))
        assertEquals("about:blank", UrlInput.resolve("about:blank"))
        assertEquals("javascript:void(0)", UrlInput.resolve("javascript:void(0)"))
    }

    @Test
    fun resolvePrefersHttpForDevHosts() {
        assertEquals("http://localhost:3000", UrlInput.resolve("localhost:3000"))
        assertEquals("http://192.168.1.4:8080", UrlInput.resolve("192.168.1.4:8080"))
        assertEquals("http://dev.local", UrlInput.resolve("dev.local"))
        assertEquals("http://box.tailnet.ts.net", UrlInput.resolve("box.tailnet.ts.net"))
        assertEquals("http://mybox", UrlInput.resolve("mybox", setOf("mybox")))
    }

    @Test
    fun resolveAddsHttpsForPublicHosts() {
        assertEquals("https://example.com", UrlInput.resolve("example.com"))
        assertEquals("https://sub.example.com/path", UrlInput.resolve("sub.example.com/path"))
    }

    @Test
    fun resolveSearchesQueries() {
        assertEquals(
            "https://www.google.com/search?q=hello+world",
            UrlInput.resolve("hello world"),
        )
        assertEquals(
            "https://www.google.com/search?q=not-a-host",
            UrlInput.resolve("not-a-host"),
        )
    }

    @Test
    fun customSearchEngineUsesPlaceholder() {
        UrlInput.configure("custom", "https://searx.example.com/search?q=%s")
        assertEquals(
            "https://searx.example.com/search?q=hello+world",
            UrlInput.search("hello world"),
        )
        assertTrue(UrlInput.isSearch(UrlInput.search("anything")))
    }

    @Test
    fun customSearchEngineWithoutPlaceholderAppendsQuery() {
        UrlInput.configure("custom", "https://search.example.com/?q=")
        assertEquals(
            "https://search.example.com/?q=hello+world",
            UrlInput.search("hello world"),
        )
    }

    @Test
    fun enginesHaveDistinctSearches() {
        UrlInput.configure("duckduckgo", "")
        assertTrue(UrlInput.search("a b").startsWith("https://duckduckgo.com/"))
        UrlInput.configure("bing", "")
        assertTrue(UrlInput.search("a b").startsWith("https://www.bing.com/"))
        assertTrue(UrlInput.isSearch("https://www.google.com/search?q=x"))
        assertFalse(UrlInput.isSearch("https://example.com"))
    }

    @Test
    fun localHostDetection() {
        assertTrue(UrlInput.isLocalHost("localhost"))
        assertTrue(UrlInput.isLocalHost("mybox"))
        assertTrue(UrlInput.isLocalHost("10.0.0.2"))
        assertTrue(UrlInput.isLocalHost("127.0.0.1"))
        assertTrue(UrlInput.isLocalHost("192.168.0.10"))
        assertTrue(UrlInput.isLocalHost("172.20.1.1"))
        assertTrue(UrlInput.isLocalHost("100.64.1.1"))
        assertTrue(UrlInput.isLocalHost("foo.local"))
        assertTrue(UrlInput.isLocalHost("box.ts.net"))
        assertFalse(UrlInput.isLocalHost("example.com"))
        assertFalse(UrlInput.isLocalHost("8.8.8.8"))
    }
}
