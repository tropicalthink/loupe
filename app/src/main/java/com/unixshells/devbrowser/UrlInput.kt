package com.unixshells.devbrowser

import java.net.URLEncoder

/** Turns what the user typed into a URL, preferring http for dev and tailnet hosts. */
object UrlInput {
    private val schemeRe = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val ipv4Re = Regex("^[0-9]{1,3}([.][0-9]{1,3}){3}$")
    private val localSuffixes = listOf(".local", ".lan", ".internal", ".home.arpa", ".localhost", ".ts.net")

    data class SearchEngine(val key: String, val label: String)

    val SEARCH_ENGINES = listOf(
        SearchEngine("google", "Google"),
        SearchEngine("duckduckgo", "DuckDuckGo"),
        SearchEngine("bing", "Bing"),
        SearchEngine("brave", "Brave Search"),
        SearchEngine("startpage", "Startpage"),
        SearchEngine("kagi", "Kagi"),
        SearchEngine("custom", "Custom"),
    )

    private val templates = mapOf(
        "google" to "https://www.google.com/search?q=",
        "duckduckgo" to "https://duckduckgo.com/?q=",
        "bing" to "https://www.bing.com/search?q=",
        "brave" to "https://search.brave.com/search?q=",
        "startpage" to "https://www.startpage.com/sp/search?query=",
        "kagi" to "https://kagi.com/search?q=",
    )

    @Volatile private var engineKey = "google"
    @Volatile private var customTemplate = ""

    fun configure(engine: String, custom: String) {
        engineKey = engine
        customTemplate = custom.trim()
    }

    private fun template(): String {
        if (engineKey == "custom") {
            if (customTemplate.contains("%s")) return customTemplate
            if (customTemplate.isNotEmpty()) {
                return if (customTemplate.endsWith("=") || customTemplate.endsWith("?") ||
                    customTemplate.endsWith("&")) customTemplate else "$customTemplate?q="
            }
        }
        return templates[engineKey] ?: templates.getValue("google")
    }

    fun search(q: String): String {
        val encoded = URLEncoder.encode(q, "UTF-8")
        val t = template()
        return if (t.contains("%s")) t.replace("%s", encoded) else t + encoded
    }

    fun isLocalHost(host: String): Boolean {
        if (host == "localhost" || !host.contains('.') || host.endsWith(".local") ||
            host.endsWith(".ts.net")) return true
        val parts = host.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return parts[0] == 10 || parts[0] == 127 || (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 172 && parts[1] in 16..31) || (parts[0] == 100 && parts[1] in 64..127)
    }

    fun isSearch(url: String): Boolean {
        val prefixes = templates.values.toMutableList()
        if (customTemplate.isNotBlank()) prefixes += customTemplate.substringBefore("%s")
        return prefixes.any { it.isNotBlank() && url.startsWith(it) }
    }

    fun resolve(input: String, knownHosts: Set<String> = emptySet()): String {
        val s = input.trim()
        if (s.isEmpty()) return "about:blank"
        if (schemeRe.containsMatchIn(s) || s.startsWith("about:") ||
            s.startsWith("data:") || s.startsWith("javascript:")) return s
        if (s.any { it.isWhitespace() }) return search(s)

        val authority = s.substringBefore('/').substringBefore('?').substringBefore('#')
        val host = authority.substringBefore(':').lowercase()
        val port = authority.substringAfter(':', "")
        val hasPort = port.isNotEmpty() && port.all { it.isDigit() }
        if (host.isEmpty() || (authority.contains(':') && !hasPort)) return search(s)

        val plainHttp = host == "localhost" || ipv4Re.matches(host) ||
            localSuffixes.any { host.endsWith(it) } || host in knownHosts ||
            (hasPort && port != "443")
        if (plainHttp) return "http://$s"
        if (host.contains('.') && !host.endsWith('.') && host.substringAfterLast('.').length >= 2) {
            return "https://$s"
        }
        return search(s)
    }
}
