package com.unixshells.devbrowser.ext

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** One network request as declarativeNetRequest sees it. */
data class DnrRequest(
    val url: String,
    val type: String,
    val method: String = "get",
    val initiator: String? = null,
    val tabId: Int = -1,
) {
    val host: String = hostOf(url)
    val initiatorHost: String? = initiator?.let { hostOf(it) }?.takeIf { it.isNotEmpty() }

    companion object {
        fun hostOf(url: String): String {
            val afterScheme = url.substringAfter("://", "")
            return afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfter('@').substringBefore(':').lowercase().trimEnd('.')
        }
    }
}

sealed class DnrAction(val rank: Int) {
    object Allow : DnrAction(5)
    object AllowAllRequests : DnrAction(4)
    object Block : DnrAction(3)
    object UpgradeScheme : DnrAction(2)
    class Redirect(val extensionPath: String?, val url: String?, val transform: JSONObject?, val regexSubstitution: String?) : DnrAction(1)
    class ModifyHeaders(val json: JSONObject) : DnrAction(0)
}

class DnrCondition(
    val urlFilter: UrlFilter?,
    val regex: Regex?,
    val resourceTypes: Set<String>?,
    val excludedResourceTypes: Set<String>?,
    val requestMethods: Set<String>?,
    val excludedRequestMethods: Set<String>?,
    val requestDomains: Set<String>?,
    val excludedRequestDomains: Set<String>?,
    val initiatorDomains: Set<String>?,
    val excludedInitiatorDomains: Set<String>?,
    val domainType: String?,
    val tabIds: Set<Int>?,
    val excludedTabIds: Set<Int>?,
    /** Conditions we can't evaluate before the request is sent (e.g. responseHeaders). */
    val unsupported: Boolean,
)

class DnrRule(
    val extensionId: String,
    val rulesetId: String,
    val id: Int,
    val priority: Int,
    val action: DnrAction,
    val condition: DnrCondition,
)

/** The outcome for one request. */
class DnrDecision(val rule: DnrRule) {
    val action get() = rule.action
}

/**
 * Evaluates declarativeNetRequest rules the way Chrome does: the highest-priority matching
 * rule wins, and at equal priority allow > allowAllRequests > block > upgradeScheme > redirect.
 * Rules are indexed by a literal URL token so each request only tests a few candidates.
 * Immutable once built, so it's safe to use from WebView's network threads.
 */
class DnrEngine(rules: List<DnrRule>) {
    private val byToken = HashMap<String, MutableList<DnrRule>>()
    private val generic = ArrayList<DnrRule>()
    val size = rules.size
    val genericCount get() = generic.size

    init {
        for (r in rules) {
            if (r.condition.unsupported || r.action is DnrAction.ModifyHeaders) continue
            val tok = r.condition.urlFilter?.let { UrlFilter.indexToken(it.pattern) }
            when {
                tok != null -> byToken.getOrPut(tok) { ArrayList(2) } += r
                r.condition.urlFilter == null && r.condition.regex == null && r.condition.requestDomains != null -> {
                    // Index under each domain's most distinctive label.
                    for (d in r.condition.requestDomains) {
                        val label = d.split('.').filter { it.isNotEmpty() }.maxByOrNull { it.length } ?: continue
                        byToken.getOrPut(label) { ArrayList(2) } += r
                    }
                }
                else -> generic += r
            }
        }
    }

    /**
     * The winning rule for [req], or null when nothing matches. [frameAllowAll] is an
     * allowAllRequests rule that matched the request's frame (e.g. the tab's main frame).
     */
    fun evaluate(req: DnrRequest, frameAllowAll: DnrRule? = null): DnrDecision? {
        var best: DnrRule? = frameAllowAll?.takeIf { req.type != "main_frame" }
        val seen = HashSet<DnrRule>()
        fun consider(r: DnrRule) {
            if (!seen.add(r)) return
            val b = best
            if (b != null && (r.priority < b.priority || (r.priority == b.priority && r.action.rank <= b.action.rank))) return
            if (matches(r, req)) best = r
        }
        for (t in UrlFilter.tokens(req.url)) byToken[t]?.forEach(::consider)
        generic.forEach(::consider)
        return best?.let { DnrDecision(it) }
    }

    companion object {
        private val partyCache = ConcurrentHashMap<String, String>()

        fun registrable(host: String): String = partyCache.getOrPut(host) {
            ("https://$host/").toHttpUrlOrNull()?.topPrivateDomain() ?: host
        }.also { if (partyCache.size > 4000) partyCache.clear() }

        private fun inDomains(host: String, set: Set<String>): Boolean {
            var h = host
            while (true) {
                if (h in set) return true
                val dot = h.indexOf('.')
                if (dot < 0) return false
                h = h.substring(dot + 1)
            }
        }

        fun matches(r: DnrRule, req: DnrRequest): Boolean {
            val c = r.condition
            when {
                c.resourceTypes != null -> if (req.type !in c.resourceTypes) return false
                c.excludedResourceTypes != null -> if (req.type in c.excludedResourceTypes) return false
                else -> if (req.type == "main_frame") return false
            }
            if (c.requestMethods != null && req.method !in c.requestMethods) return false
            if (c.excludedRequestMethods != null && req.method in c.excludedRequestMethods) return false
            if (c.tabIds != null && req.tabId !in c.tabIds) return false
            if (c.excludedTabIds != null && req.tabId in c.excludedTabIds) return false
            if (c.excludedRequestDomains != null && inDomains(req.host, c.excludedRequestDomains)) return false
            if (c.requestDomains != null && !inDomains(req.host, c.requestDomains)) return false
            val ih = req.initiatorHost
            if (c.excludedInitiatorDomains != null && ih != null && inDomains(ih, c.excludedInitiatorDomains)) return false
            if (c.initiatorDomains != null && (ih == null || !inDomains(ih, c.initiatorDomains))) return false
            if (c.domainType != null) {
                val first = ih == null || registrable(ih) == registrable(req.host)
                if ((c.domainType == "firstParty") != first) return false
            }
            if (c.urlFilter != null && !c.urlFilter.matches(req.url)) return false
            if (c.regex != null && !c.regex.containsMatchIn(req.url)) return false
            return true
        }

        private fun strings(o: JSONObject, key: String, lower: Boolean = true): Set<String>? =
            o.optJSONArray(key)?.let { a -> (0 until a.length()).map { if (lower) a.optString(it).lowercase() else a.optString(it) }.toHashSet() }

        private fun ints(o: JSONObject, key: String): Set<Int>? =
            o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.optInt(it) }.toHashSet() }

        fun parseRule(o: JSONObject, extensionId: String, rulesetId: String): DnrRule? {
            val a = o.optJSONObject("action") ?: return null
            val c = o.optJSONObject("condition") ?: JSONObject()
            val action = when (a.optString("type")) {
                "block" -> DnrAction.Block
                "allow" -> DnrAction.Allow
                "allowAllRequests" -> DnrAction.AllowAllRequests
                "upgradeScheme" -> DnrAction.UpgradeScheme
                "redirect" -> a.optJSONObject("redirect")?.let { r ->
                    DnrAction.Redirect(r.optString("extensionPath").ifEmpty { null }, r.optString("url").ifEmpty { null },
                        r.optJSONObject("transform"), r.optString("regexSubstitution").ifEmpty { null })
                } ?: return null
                "modifyHeaders" -> DnrAction.ModifyHeaders(a)
                else -> return null
            }
            val caseSensitive = c.optBoolean("isUrlFilterCaseSensitive", false)
            val regex = c.optString("regexFilter").ifEmpty { null }?.let {
                try { Regex(it, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)) } catch (e: Exception) { return null }
            }
            val cond = DnrCondition(
                urlFilter = c.optString("urlFilter").ifEmpty { null }?.let { UrlFilter(it, caseSensitive) },
                regex = regex,
                resourceTypes = strings(c, "resourceTypes"),
                excludedResourceTypes = strings(c, "excludedResourceTypes"),
                requestMethods = strings(c, "requestMethods"),
                excludedRequestMethods = strings(c, "excludedRequestMethods"),
                requestDomains = strings(c, "requestDomains"),
                excludedRequestDomains = strings(c, "excludedRequestDomains"),
                initiatorDomains = strings(c, "initiatorDomains") ?: strings(c, "domains"),
                excludedInitiatorDomains = strings(c, "excludedInitiatorDomains") ?: strings(c, "excludedDomains"),
                domainType = c.optString("domainType").ifEmpty { null },
                tabIds = ints(c, "tabIds"),
                excludedTabIds = ints(c, "excludedTabIds"),
                unsupported = c.has("responseHeaders") || c.has("excludedResponseHeaders"),
            )
            return DnrRule(extensionId, rulesetId, o.optInt("id"), o.optInt("priority", 1), action, cond)
        }

        fun parseRules(json: String, extensionId: String, rulesetId: String): List<DnrRule> {
            val a = JSONArray(json)
            val out = ArrayList<DnrRule>(a.length())
            for (i in 0 until a.length()) parseRule(a.getJSONObject(i), extensionId, rulesetId)?.let { out += it }
            return out
        }

        /** Where a redirect rule sends [url]; "extension:" + path for packaged resources. */
        fun redirectTarget(rule: DnrRule, url: String): String? {
            val a = rule.action as? DnrAction.Redirect ?: return null
            a.extensionPath?.let { return "extension:" + it.removePrefix("/") }
            a.url?.let { return it }
            a.regexSubstitution?.let { sub ->
                val re = rule.condition.regex ?: return null
                val m = re.find(url) ?: return null
                return Regex("\\\\(\\d)").replace(sub) { g -> m.groupValues.getOrElse(g.groupValues[1].toInt()) { "" } }
            }
            a.transform?.let { t ->
                val u = url.toHttpUrlOrNull() ?: return null
                val b = u.newBuilder()
                t.optString("scheme").ifEmpty { null }?.let { b.scheme(it) }
                t.optString("host").ifEmpty { null }?.let { b.host(it) }
                if (t.has("port")) t.optString("port").let { p -> if (p.isEmpty()) b.port(okhttp3.HttpUrl.defaultPort(u.scheme)) else p.toIntOrNull()?.let { b.port(it) } }
                if (t.has("path")) b.encodedPath(t.optString("path").ifEmpty { "/" })
                if (t.has("query")) t.optString("query").removePrefix("?").let { b.encodedQuery(it.ifEmpty { null }) }
                t.optJSONObject("queryTransform")?.let { qt ->
                    qt.optJSONArray("removeParams")?.let { rp -> for (i in 0 until rp.length()) b.removeAllQueryParameters(rp.optString(i)) }
                    qt.optJSONArray("addOrReplaceParams")?.let { ap ->
                        for (i in 0 until ap.length()) {
                            val p = ap.getJSONObject(i)
                            val key = p.optString("key")
                            if (p.optBoolean("replaceOnly") && u.queryParameter(key) == null) continue
                            b.setQueryParameter(key, p.optString("value"))
                        }
                    }
                }
                if (t.has("fragment")) t.optString("fragment").removePrefix("#").let { b.encodedFragment(it.ifEmpty { null }) }
                t.optString("username").ifEmpty { null }?.let { b.username(it) }
                t.optString("password").ifEmpty { null }?.let { b.password(it) }
                return b.build().toString()
            }
            return null
        }
    }
}
