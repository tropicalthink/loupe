package com.unixshells.devbrowser.inspector

import com.unixshells.devbrowser.UrlInput
import org.json.JSONObject

/** The TLS connection and certificate a response arrived over. Times are seconds since the epoch. */
class CertInfo(
    val subject: String,
    val issuer: String,
    val sans: List<String>,
    val validFrom: Long,
    val validTo: Long,
    val protocol: String,
    val keyExchange: String,
    val cipher: String,
    val transparency: String,
) {
    fun daysLeft(nowSeconds: Long): Long = Math.floorDiv(validTo - nowSeconds, 86_400L)

    companion object {
        /** Parses a protocol SecurityDetails object, as found on Network responses. */
        fun parse(d: JSONObject) = CertInfo(
            subject = d.optString("subjectName"),
            issuer = d.optString("issuer"),
            sans = d.arr("sanList").strings(),
            validFrom = d.optDouble("validFrom", 0.0).toLong(),
            validTo = d.optDouble("validTo", 0.0).toLong(),
            protocol = d.optString("protocol"),
            keyExchange = listOfNotNull(d.str("keyExchange"), d.str("keyExchangeGroup")).filter { it.isNotEmpty() }.joinToString(" · "),
            cipher = listOfNotNull(d.str("cipher"), d.str("mac")).filter { it.isNotEmpty() }.joinToString(" · "),
            transparency = d.optString("certificateTransparencyCompliance"),
        )
    }
}

enum class OriginState { SECURE, INSECURE, LOCAL, UNKNOWN }

/** What the page's requests to one origin say about it. */
class OriginSecurity(val origin: String) {
    var state = OriginState.UNKNOWN
    var cert: CertInfo? = null
    var requests = 0
    /** Requests the browser flagged as mixed content (plain HTTP from a secure page). */
    var mixed = 0
    /** The network error of a failed certificate check, e.g. net::ERR_CERT_DATE_INVALID. */
    var certError: String? = null
}

class SecurityNote(val state: String, val title: String, val summary: String)

class SecuritySummary(val pageOrigin: String, val page: OriginSecurity?, val origins: List<OriginSecurity>) {
    /** Other origins reached without encryption while the page itself is on HTTPS. */
    val insecureOrigins: List<OriginSecurity> get() =
        if (!pageOrigin.startsWith("https://")) emptyList()
        else origins.filter { it.origin != pageOrigin && it.state == OriginState.INSECURE }
}

/**
 * The native Security panel's data. Certificates and connection details come from the Network
 * domain's responses, which every DevTools target reports; the Security domain's own events add
 * the browser's notes where the target sends them.
 */
class SecurityModel(private val session: InspectorSession) {
    val changed = Signal()
    var notes: List<SecurityNote> = emptyList()
        private set
    private var enabled = false

    fun enable() {
        if (enabled) return
        enabled = true
        session.send("Security.enable")
    }

    fun onNavigated() { notes = emptyList() }

    fun onEvent(method: String, p: JSONObject) {
        if (method != "Security.securityStateChanged") return
        notes = p.arr("explanations").objects().map {
            SecurityNote(it.optString("securityState"), it.optString("title"), it.optString("summary"))
        }.filter { it.title.isNotEmpty() }
        changed.emit()
    }

    fun summary(): SecuritySummary = summarize(session.pageUrl, session.network.requests)

    companion object {
        /** scheme://host[:port] for network URLs; null for data:, blob:, about: and the like. */
        fun originOf(url: String): String? {
            val scheme = url.substringBefore("://", "").lowercase()
            if (scheme !in setOf("http", "https", "ws", "wss")) return null
            val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
            return if (authority.isEmpty()) null else scheme + "://" + authority.lowercase()
        }

        private fun hostOf(origin: String) = origin.substringAfter("://").let {
            if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':')
        }

        fun summarize(pageUrl: String, requests: List<NetRequest>): SecuritySummary {
            val origins = LinkedHashMap<String, OriginSecurity>()
            for (r in requests) {
                val origin = originOf(r.url) ?: continue
                val o = origins.getOrPut(origin) { OriginSecurity(origin) }
                o.requests++
                if (r.mixedContent.isNotEmpty() && r.mixedContent != "none") o.mixed++
                r.security?.let { if (o.cert == null) o.cert = CertInfo.parse(it) }
                val encrypted = origin.startsWith("https://") || origin.startsWith("wss://")
                when {
                    r.failed && r.errorText.contains("ERR_CERT") -> { o.state = OriginState.INSECURE; o.certError = r.errorText }
                    o.certError != null -> {}
                    !encrypted && UrlInput.isLocalHost(hostOf(origin)) -> o.state = OriginState.LOCAL
                    !encrypted -> o.state = OriginState.INSECURE
                    r.securityState == "insecure" -> o.state = OriginState.INSECURE
                    r.securityState == "secure" && o.state == OriginState.UNKNOWN -> o.state = OriginState.SECURE
                }
            }
            val pageOrigin = originOf(pageUrl).orEmpty()
            return SecuritySummary(pageOrigin, origins[pageOrigin], origins.values.toList())
        }
    }
}
