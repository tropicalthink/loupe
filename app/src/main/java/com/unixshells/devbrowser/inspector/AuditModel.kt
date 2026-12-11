package com.unixshells.devbrowser.inspector

import com.unixshells.devbrowser.UrlInput
import org.json.JSONObject

enum class CheckState { PASS, WARN, FAIL, INFO }

class AuditCheck(val title: String, val state: CheckState, val detail: String, val items: List<String> = emptyList())

class AuditCategory(val name: String, val checks: List<AuditCheck>) {
    /** 0..100 over the checks that could pass or fail; informational ones do not count. */
    val score: Int get() {
        val scored = checks.filter { it.state != CheckState.INFO }
        if (scored.isEmpty()) return 100
        val points = scored.sumOf { when (it.state) { CheckState.PASS -> 1.0; CheckState.WARN -> 0.5; else -> 0.0 } }
        return Math.round(points / scored.size * 100).toInt()
    }
}

class AuditReport(val url: String, val categories: List<AuditCategory>)

/**
 * Loupe's own page audit: reloads the page on this device, measures it for real, and checks the
 * DOM and the network log against a short list of rules. It is not Lighthouse and its scores are
 * not comparable with Lighthouse's.
 */
class AuditModel(private val session: InspectorSession) {
    val changed = Signal()
    var running = false
        private set
    var stage = ""
        private set
    var report: AuditReport? = null
        private set
    var error: String? = null
        private set
    private var awaitingLoad: (() -> Unit)? = null

    fun run() {
        if (running) return
        running = true; error = null
        stage = "Reloading the page…"
        changed.emit()
        val onLoad = { settleThenCollect() }
        awaitingLoad = onLoad
        session.navigated.add(onLoad)
        session.send("Page.reload", jsonOf("ignoreCache" to true)) { r -> r.cdpError()?.let { fail(it) } }
    }

    /** Stops waiting for the reload to commit and audits whatever is there; for a page that never navigates. */
    fun collectNow() { if (running && awaitingLoad != null) settleThenCollect() }

    private fun stopWaiting() { awaitingLoad?.let { session.navigated.remove(it) }; awaitingLoad = null }

    private fun fail(message: String) {
        stopWaiting()
        running = false; error = message
        changed.emit()
    }

    private fun settleThenCollect() {
        if (awaitingLoad == null) return
        stopWaiting()
        stage = "Waiting for the page to settle…"
        changed.emit()
        session.send("Runtime.evaluate", jsonOf("expression" to SETTLE_JS, "awaitPromise" to true, "returnByValue" to true)) {
            stage = "Measuring…"
            changed.emit()
            session.performance.loadTimings {
                session.send("Runtime.evaluate", jsonOf("expression" to DOM_JS, "returnByValue" to true)) { r ->
                    val dom = try { JSONObject(r.result().obj("result")?.str("value") ?: "") } catch (e: Exception) { null }
                    if (dom == null) { fail(r.cdpError() ?: "Couldn't read the page"); return@send }
                    report = build(session.pageUrl, dom, session.performance.timings, session.network.requests.toList(),
                        session.console.errorCount, System.currentTimeMillis() / 1000)
                    running = false
                    changed.emit()
                }
            }
        }
    }

    companion object {
        private val SETTLE_JS = """
            new Promise(function (resolve) {
              var done = function () { setTimeout(resolve, 1500); };
              if (document.readyState === 'complete') done(); else window.addEventListener('load', done);
              setTimeout(resolve, 20000);
            })
        """.trimIndent()

        private val DOM_JS = """
            (function () {
              var q = function (s) { return Array.prototype.slice.call(document.querySelectorAll(s)); };
              function sel(e) {
                var s = e.tagName.toLowerCase();
                if (e.id) s += '#' + e.id;
                else if (typeof e.className === 'string' && e.className.trim()) s += '.' + e.className.trim().split(' ').filter(Boolean).slice(0, 2).join('.');
                var t = (e.textContent || '').trim().slice(0, 24);
                return t ? s + ' "' + t + '"' : s;
              }
              function visible(e) {
                var r = e.getBoundingClientRect();
                if (r.width === 0 || r.height === 0) return false;
                var cs = getComputedStyle(e);
                return cs.visibility !== 'hidden' && cs.display !== 'none';
              }
              function named(e) {
                if ((e.getAttribute('aria-label') || e.getAttribute('title') || e.textContent || '').trim()) return true;
                if (e.getAttribute('aria-labelledby')) return true;
                return !!e.querySelector('img[alt]:not([alt=""]), svg title');
              }
              function list(a, f) { return a.slice(0, 8).map(f || sel); }
              var dpr = window.devicePixelRatio || 1;
              var imgs = q('img');
              var noAlt = imgs.filter(function (i) { return !i.hasAttribute('alt'); });
              var big = imgs.filter(function (i) {
                return i.naturalWidth > 0 && i.clientWidth > 0 && i.naturalWidth > i.clientWidth * dpr * 2 && i.naturalWidth * i.naturalHeight > 250000;
              });
              var unlabeled = q('input:not([type=hidden]):not([type=submit]):not([type=button]):not([type=image]),select,textarea').filter(function (c) {
                if (c.getAttribute('aria-label') || c.getAttribute('aria-labelledby') || c.getAttribute('title')) return false;
                return !(c.labels && c.labels.length);
              });
              var unnamed = q('button,a[href],[role=button]').filter(function (e) { return visible(e) && !named(e); });
              var small = q('a[href],button,input:not([type=hidden]),select,[role=button]').filter(function (e) {
                if (!visible(e) || getComputedStyle(e).display === 'inline') return false;
                var r = e.getBoundingClientRect();
                return r.width < 24 || r.height < 24;
              });
              function rgb(s) { var m = s.match(/[0-9.]+/g); return m && m.length >= 3 ? { r: +m[0], g: +m[1], b: +m[2], a: m.length > 3 ? +m[3] : 1 } : null; }
              function lum(c) {
                function f(v) { v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); }
                return 0.2126 * f(c.r) + 0.7152 * f(c.g) + 0.0722 * f(c.b);
              }
              function backdrop(e) {
                for (var n = e; n && n.nodeType === 1; n = n.parentElement) {
                  var cs = getComputedStyle(n);
                  if (cs.backgroundImage && cs.backgroundImage !== 'none') return null;
                  var c = rgb(cs.backgroundColor);
                  if (c && c.a >= 0.99) return c;
                  if (c && c.a > 0.01) return null;
                }
                return { r: 255, g: 255, b: 255, a: 1 };
              }
              var low = [], checked = 0, texts = q('p,span,a,li,td,th,label,button,h1,h2,h3,h4,h5,h6,div');
              for (var i = 0; i < texts.length && checked < 400; i++) {
                var e = texts[i], own = false;
                for (var j = 0; j < e.childNodes.length; j++) {
                  var t = e.childNodes[j];
                  if (t.nodeType === 3 && t.textContent.trim().length > 1) { own = true; break; }
                }
                if (!own || !visible(e)) continue;
                checked++;
                var cs = getComputedStyle(e), fg = rgb(cs.color), bg = backdrop(e);
                if (!fg || !bg || fg.a < 0.99) continue;
                var l1 = lum(fg), l2 = lum(bg), ratio = (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
                var size = parseFloat(cs.fontSize), large = size >= 24 || (parseInt(cs.fontWeight, 10) >= 700 && size >= 18.66);
                if (ratio < (large ? 3 : 4.5)) low.push(sel(e) + ' at ' + ratio.toFixed(1) + ':1');
              }
              var blockingJs = q('head script[src]').filter(function (s) { return !s.async && !s.defer && s.type !== 'module'; }).map(function (s) { return s.src; });
              var vp = document.querySelector('meta[name=viewport]');
              var desc = document.querySelector('meta[name=description]');
              var badLinks = q('a').filter(function (a) {
                var h = a.getAttribute('href');
                return visible(a) && (!h || h === '#' || h.indexOf('javascript:') === 0);
              });
              return JSON.stringify({
                viewport: vp ? vp.getAttribute('content') || '' : null, lang: document.documentElement.getAttribute('lang') || '',
                title: document.title || '', description: desc ? desc.getAttribute('content') || '' : null,
                canonical: !!document.querySelector('link[rel=canonical]'), doctype: !!document.doctype,
                images: imgs.length, noAlt: noAlt.length, noAltItems: list(noAlt, function (i) { return i.currentSrc || i.src || sel(i); }),
                oversized: big.length, oversizedItems: list(big, function (i) { return (i.currentSrc || i.src) + ' is ' + i.naturalWidth + 'px wide, shown at ' + i.clientWidth + 'px'; }),
                unlabeled: unlabeled.length, unlabeledItems: list(unlabeled), unnamed: unnamed.length, unnamedItems: list(unnamed),
                smallTargets: small.length, smallTargetItems: list(small), lowContrast: low.length, lowContrastItems: low.slice(0, 8), textChecked: checked,
                blockingJs: blockingJs, badLinks: badLinks.length, badLinkItems: list(badLinks), nodes: document.getElementsByTagName('*').length
              });
            })()
        """.trimIndent()

        private fun header(r: NetRequest, name: String) =
            r.responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()

        private fun short(url: String) = url.substringBefore('?').let { if (it.length > 70) "…" + it.takeLast(69) else it }
        private fun size(n: Long) = if (n >= 1_000_000) "%.1f MB".format(n / 1e6) else "%.0f kB".format(n / 1e3)
        private fun ms(v: Double) = if (v >= 1000) "%.2f s".format(v / 1000) else "%.0f ms".format(v)
        private fun plural(n: Int, word: String) = "$n $word" + if (n == 1) "" else "s"

        /** Good at or under [good], failing over [poor]. */
        private fun timed(title: String, v: Double?, good: Double, poor: Double, fmt: (Double) -> String = ::ms) = when {
            v == null -> AuditCheck(title, CheckState.INFO, "The page did not report it")
            v <= good -> AuditCheck(title, CheckState.PASS, fmt(v))
            v <= poor -> AuditCheck(title, CheckState.WARN, fmt(v) + ", good is " + fmt(good) + " or less")
            else -> AuditCheck(title, CheckState.FAIL, fmt(v) + ", good is " + fmt(good) + " or less")
        }

        /** Passes at zero, warns up to [warnUpTo], fails beyond. */
        private fun counted(title: String, n: Int, warnUpTo: Int, ok: String, bad: String, items: List<String> = emptyList()) = when {
            n == 0 -> AuditCheck(title, CheckState.PASS, ok)
            n <= warnUpTo -> AuditCheck(title, CheckState.WARN, bad, items)
            else -> AuditCheck(title, CheckState.FAIL, bad, items)
        }

        fun build(pageUrl: String, dom: JSONObject, timings: PageTimings?, requests: List<NetRequest>, consoleErrors: Int, nowSeconds: Long): AuditReport {
            val security = SecurityModel.summarize(pageUrl, requests)
            val https = pageUrl.startsWith("https://")
            val host = pageUrl.substringAfter("://").substringBefore('/').substringBefore(':')
            val local = UrlInput.isLocalHost(host)
            val skipLocal = AuditCheck("", CheckState.INFO, "Not checked on a local server")
            fun strings(key: String) = dom.arr(key).strings()

            // ── Performance ──
            val perf = mutableListOf<AuditCheck>()
            perf += timed("Largest contentful paint", timings?.lcp, 2500.0, 4000.0)
            perf += timed("Cumulative layout shift", timings?.cls, 0.1, 0.25) { "%.3f".format(it) }
            perf += timed("First contentful paint", timings?.fcp, 1800.0, 3000.0)
            perf += timed("Time to first byte", timings?.ttfb, 800.0, 1800.0)
            perf += timed("Main thread blocked by long tasks", timings?.longTaskMs, 200.0, 600.0)
            val weight = requests.sumOf { it.encodedSize }
            perf += when {
                weight <= 1_600_000 -> AuditCheck("Page weight", CheckState.PASS, size(weight) + " in " + plural(requests.size, "request"))
                else -> AuditCheck("Page weight", if (weight <= 4_000_000) CheckState.WARN else CheckState.FAIL,
                    size(weight) + " in " + plural(requests.size, "request") + ", aim for under 1.6 MB",
                    requests.sortedByDescending { it.encodedSize }.take(6).map { size(it.encodedSize) + "  " + short(it.url) })
            }
            val blocking = strings("blockingJs")
            perf += counted("Render-blocking scripts", blocking.size, 2, "None in the head",
                plural(blocking.size, "script") + " in the head without async or defer", blocking.map(::short))
            val textual = requests.filter { r ->
                val m = r.mimeType.lowercase()
                r.status == 200 && !r.fromCache && r.encodedSize > 2048 && header(r, "content-encoding").isEmpty() &&
                    (m.startsWith("text/") || "javascript" in m || "json" in m || "xml" in m || "svg" in m)
            }
            perf += if (local) AuditCheck("Text compression", CheckState.INFO, skipLocal.detail) else
                counted("Text compression", textual.size, 3, "Text responses are compressed",
                    plural(textual.size, "text response") + " sent without gzip or brotli", textual.take(8).map { size(it.encodedSize) + "  " + short(it.url) })
            val uncached = requests.filter { r ->
                val cc = header(r, "cache-control").lowercase()
                r.status == 200 && r.type in setOf("Script", "Stylesheet", "Image", "Font") &&
                    (cc.isEmpty() || "no-store" in cc || "max-age=0" in cc)
            }
            perf += if (local) AuditCheck("Caching of static files", CheckState.INFO, skipLocal.detail) else
                counted("Caching of static files", uncached.size, 5, "Static files can be cached",
                    plural(uncached.size, "static file") + " with no usable Cache-Control", uncached.take(8).map { short(it.url) })
            val oversized = dom.optInt("oversized")
            perf += counted("Image sizes", oversized, 100, "Images match the size they are shown at",
                plural(oversized, "image") + " more than twice the size shown", strings("oversizedItems").map(::short))
            val nodes = dom.optInt("nodes")
            perf += when {
                nodes <= 800 -> AuditCheck("DOM size", CheckState.PASS, "%,d elements".format(nodes))
                nodes <= 1400 -> AuditCheck("DOM size", CheckState.WARN, "%,d elements, aim for under 800".format(nodes))
                else -> AuditCheck("DOM size", CheckState.FAIL, "%,d elements, aim for under 800".format(nodes))
            }

            // ── Best practices ──
            val best = mutableListOf<AuditCheck>()
            best += when {
                https -> AuditCheck("Served over HTTPS", CheckState.PASS, "Yes")
                local -> AuditCheck("Served over HTTPS", CheckState.INFO, skipLocal.detail)
                else -> AuditCheck("Served over HTTPS", CheckState.FAIL, "The page is not encrypted")
            }
            if (https) {
                val insecure = security.insecureOrigins
                best += counted("No unencrypted requests", insecure.size, 0, "Everything loads over TLS",
                    plural(insecure.size, "origin") + " loaded without encryption", insecure.map { it.origin })
                val days = security.page?.cert?.daysLeft(nowSeconds)
                best += when {
                    days == null -> AuditCheck("Certificate expiry", CheckState.INFO, "No certificate details were reported")
                    days < 0 -> AuditCheck("Certificate expiry", CheckState.FAIL, "The certificate has expired")
                    days < 15 -> AuditCheck("Certificate expiry", CheckState.WARN, "Expires in " + plural(days.toInt(), "day"))
                    else -> AuditCheck("Certificate expiry", CheckState.PASS, "Valid for another " + plural(days.toInt(), "day"))
                }
            }
            best += counted("No console errors", consoleErrors, 3, "The console is clean", plural(consoleErrors, "error") + " logged while loading")
            val failed = requests.filter { (it.failed && !it.canceled) || it.status >= 400 }
            best += counted("No failed requests", failed.size, 2, "Every request succeeded", plural(failed.size, "request") + " failed",
                failed.take(8).map { (if (it.status > 0) it.status.toString() else it.errorText.removePrefix("net::")) + "  " + short(it.url) })
            val old = requests.filter { it.protocol.equals("http/1.1", ignoreCase = true) }
            best += if (local) AuditCheck("HTTP/2 or newer", CheckState.INFO, skipLocal.detail) else
                counted("HTTP/2 or newer", old.size, 1000, "No requests over HTTP/1.1", plural(old.size, "request") + " over HTTP/1.1",
                    old.map { SecurityModel.originOf(it.url).orEmpty() }.distinct().take(8))
            best += if (dom.optBoolean("doctype")) AuditCheck("HTML doctype", CheckState.PASS, "Present")
                else AuditCheck("HTML doctype", CheckState.FAIL, "Missing, so the page renders in quirks mode")
            val viewport = if (dom.isNull("viewport")) null else dom.optString("viewport")
            best += when {
                viewport == null -> AuditCheck("Mobile viewport", CheckState.FAIL, "No viewport meta tag, so phones show the desktop layout")
                "width=" !in viewport.replace(" ", "") -> AuditCheck("Mobile viewport", CheckState.WARN, "The viewport tag does not set a width")
                else -> AuditCheck("Mobile viewport", CheckState.PASS, viewport)
            }

            // ── Accessibility ──
            val a11y = mutableListOf<AuditCheck>()
            a11y += if (dom.optString("lang").isNotEmpty()) AuditCheck("Page language", CheckState.PASS, dom.optString("lang"))
                else AuditCheck("Page language", CheckState.FAIL, "The html element has no lang attribute")
            a11y += counted("Image alt text", dom.optInt("noAlt"), 2, if (dom.optInt("images") == 0) "No images" else "Every image has an alt attribute",
                plural(dom.optInt("noAlt"), "image") + " without an alt attribute", strings("noAltItems").map(::short))
            a11y += counted("Form labels", dom.optInt("unlabeled"), 1, "Every form control has a label",
                plural(dom.optInt("unlabeled"), "form control") + " without a label", strings("unlabeledItems"))
            a11y += counted("Names for buttons and links", dom.optInt("unnamed"), 1, "Every button and link has a name",
                plural(dom.optInt("unnamed"), "button or link").replace("links", "link") + " with nothing for a screen reader to announce", strings("unnamedItems"))
            a11y += counted("Tap target size", dom.optInt("smallTargets"), 5, "Tap targets are at least 24 px",
                plural(dom.optInt("smallTargets"), "tap target") + " smaller than 24 px", strings("smallTargetItems"))
            a11y += counted("Text contrast", dom.optInt("lowContrast"), 3,
                if (dom.optInt("textChecked") == 0) "No text to check" else "Checked " + plural(dom.optInt("textChecked"), "text element"),
                plural(dom.optInt("lowContrast"), "text element") + " below the WCAG AA contrast ratio", strings("lowContrastItems"))
            if (viewport != null) {
                val v = viewport.replace(" ", "").lowercase()
                val maxScale = Regex("maximum-scale=([0-9.]+)").find(v)?.groupValues?.get(1)?.toDoubleOrNull()
                a11y += if ("user-scalable=no" in v || "user-scalable=0" in v || (maxScale != null && maxScale < 2))
                    AuditCheck("Pinch to zoom", CheckState.WARN, "The viewport tag stops people from zooming in")
                else AuditCheck("Pinch to zoom", CheckState.PASS, "Allowed")
            }

            // ── SEO ──
            val seo = mutableListOf<AuditCheck>()
            val title = dom.optString("title")
            seo += if (title.isNotBlank()) AuditCheck("Page title", CheckState.PASS, title) else AuditCheck("Page title", CheckState.FAIL, "The page has no title")
            val description = if (dom.isNull("description")) null else dom.optString("description")
            seo += if (!description.isNullOrBlank()) AuditCheck("Meta description", CheckState.PASS, description.take(120))
                else AuditCheck("Meta description", CheckState.WARN, "No meta description for search results")
            val doc = requests.firstOrNull { it.type == "Document" }
            seo += when {
                doc == null || doc.status == 0 -> AuditCheck("Page status", CheckState.INFO, "The document request was not recorded")
                doc.status >= 400 -> AuditCheck("Page status", CheckState.FAIL, "The page answered with HTTP " + doc.status)
                else -> AuditCheck("Page status", CheckState.PASS, "HTTP " + doc.status)
            }
            seo += counted("Crawlable links", dom.optInt("badLinks"), 3, "Links have real destinations",
                plural(dom.optInt("badLinks"), "link") + " without a real href", strings("badLinkItems"))
            seo += if (dom.optBoolean("canonical")) AuditCheck("Canonical URL", CheckState.PASS, "Declared")
                else AuditCheck("Canonical URL", CheckState.INFO, "None declared")

            return AuditReport(pageUrl, listOf(
                AuditCategory("Performance", perf), AuditCategory("Best practices", best),
                AuditCategory("Accessibility", a11y), AuditCategory("SEO", seo)))
        }
    }
}
