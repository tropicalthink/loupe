package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
import android.text.SpannableStringBuilder
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.NetRequest
import com.unixshells.devbrowser.inspector.PrettyPrinter
import com.unixshells.devbrowser.ui.*
import org.json.JSONArray
import org.json.JSONObject

class NetworkPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private val categories = listOf("All", "Fetch/XHR", "Doc", "CSS", "JS", "Img", "Media", "Font", "WS", "Other")
    private var category = 0
    private var query = ""
    private var detail: NetRequest? = null
    private var detailTab = 0

    private val adapter = Rows(create = { _, _ -> rowView() }, bind = { v, item, _ -> bindRow(v as LinearLayout, item as NetRequest) })
    private val list = ctx.recycler(adapter).apply { hairlines() }
    private val throttle = Throttle(list) { render() }
    private val summary = ctx.text("", 11f, Pal.FAINT).apply { setPadding(dp(12), dp(6), dp(12), dp(6)) }
    private val empty = ctx.emptyState("Recording network activity.\nReload the page to see every request.", "Reload page") { host.reloadPage() }
    private val recordBtn = ctx.icon(R.drawable.ic_record, "Stop recording", tint = Pal.ERROR) { toggleRecord() }

    private val listView = ctx.vbox {
        addView(Segmented(ctx, categories) { category = it; render() }, lp().apply { topMargin = dp(4) })
        addView(ctx.hbox {
            setPadding(dp(8), dp(4), dp(4), dp(6))
            addView(ctx.field("Filter by URL") { query = it.lowercase(); render() }, lp(0, WRAP, 1f))
            addView(recordBtn)
            addView(ctx.icon(R.drawable.ic_block, "Clear") { session?.network?.clear() })
            addView(ctx.icon(R.drawable.ic_more, "Network options") { options() })
        })
        addView(ctx.divider())
        addView(FrameLayout(ctx).apply {
            addView(list)
            addView(empty, FrameLayout.LayoutParams(MATCH, MATCH))
        }, lp(MATCH, 0, 1f))
        addView(ctx.divider())
        addView(summary)
    }

    private val detailBox = FrameLayout(ctx).apply { visibility = View.GONE; setBackgroundColor(Pal.BG) }

    override val view: View = FrameLayout(ctx).apply {
        setBackgroundColor(Pal.BG)
        addView(listView)
        addView(detailBox)
    }

    override fun onBind() { closeDetail() }
    override fun onAttach(s: InspectorSession) { listen(s.network.changed) { throttle.request() } }

    override fun back(): Boolean { if (detail != null) { closeDetail(); return true }; return false }

    private fun matches(r: NetRequest) = (category == 0 || r.category == categories[category]) &&
        (query.isEmpty() || r.url.lowercase().contains(query))

    override fun render() {
        val s = session
        val reqs = s?.network?.requests?.filter(::matches) ?: emptyList()
        val stick = list.atBottom()
        adapter.submit(reqs)
        empty.visibility = if (reqs.isEmpty()) View.VISIBLE else View.GONE
        recordBtn.tint(if (s?.network?.recording != false) Pal.ERROR else Pal.MUTED)
        val all = s?.network?.requests ?: emptyList()
        val transferred = all.sumOf { it.encodedSize }
        val start = all.minOfOrNull { it.startTime } ?: 0.0
        val end = all.maxOfOrNull { maxOf(it.endTime, it.responseTime) } ?: 0.0
        summary.text = (if (reqs.size != all.size) "${reqs.size} / ${all.size} requests" else "${all.size} requests") +
            "  ·  ${bytes(transferred)} transferred" + (if (end > start) "  ·  ${millis((end - start) * 1000)}" else "")
        if (stick && reqs.isNotEmpty()) list.scrollToPosition(reqs.size - 1)
        detail?.let { if (detailBox.visibility == View.VISIBLE) refreshDetailHeader(it) }
    }

    private fun statusColor(r: NetRequest) = when {
        r.failed -> Pal.ERROR
        r.status == 0 -> Pal.FAINT
        r.status >= 400 -> Pal.ERROR
        r.status >= 300 -> Pal.WARN
        else -> Pal.OK
    }

    private fun rowView(): View = ctx.hbox {
        layoutParams = RecyclerView.LayoutParams(lp())
        setPadding(dp(10), dp(8), dp(12), dp(8))
        background = rowBg()
        addView(ctx.text("", 11f, Pal.OK, bold = true, mono = true).apply {
            tag = "status"; gravity = Gravity.CENTER
        }, lp(dp(40), WRAP).apply { marginEnd = dp(8) })
        addView(ctx.vbox {
            addView(ctx.text("", 13f, Pal.TEXT, lines = 1).apply { tag = "name"; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "sub" }, lp().apply { topMargin = dp(2) })
        }, lp(0, WRAP, 1f))
        addView(ctx.vbox {
            gravity = Gravity.END
            addView(ctx.text("", 11.5f, Pal.MUTED, lines = 1).apply { tag = "size"; gravity = Gravity.END })
            addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "time"; gravity = Gravity.END }, lp(WRAP).apply { topMargin = dp(2) })
        }, lp(WRAP).apply { marginStart = dp(8) })
    }

    private fun bindRow(v: LinearLayout, r: NetRequest) {
        val status = v.findViewWithTag<TextView>("status")
        status.text = when { r.failed -> if (r.canceled) "×" else "ERR"; r.status == 0 -> "···"; else -> r.status.toString() }
        status.setTextColor(statusColor(r))
        v.findViewWithTag<TextView>("name").apply { text = r.name; setTextColor(if (r.failed || r.status >= 400) Pal.ERROR else Pal.TEXT) }
        v.findViewWithTag<TextView>("sub").text = listOf(r.method, r.host, r.category).joinToString(" · ") +
            (if (r.fromCache) " · cache" else "") + (if (r.fromServiceWorker) " · SW" else "")
        v.findViewWithTag<TextView>("size").text = when {
            r.failed -> r.errorText.removePrefix("net::").take(24)
            r.fromCache && r.encodedSize == 0L -> "cache"
            r.pending -> "pending"
            else -> bytes(r.encodedSize)
        }
        v.findViewWithTag<TextView>("time").text = if (r.pending) "" else millis(r.durationMs)
        v.setOnClickListener { openDetail(r) }
        v.setOnLongClickListener { requestActions(r); true }
    }

    private fun toggleRecord() {
        val n = session?.network ?: return
        n.recording = !n.recording
        ctx.toast(if (n.recording) "Recording" else "Recording paused")
        render()
    }

    private fun options() {
        val n = session?.network ?: return
        ctx.actions(null, listOf(
            SheetAction(if (n.preserveLog) "✓ Preserve log on navigation" else "Preserve log on navigation") { n.preserveLog = !n.preserveLog },
            SheetAction("Reload page") { host.reloadPage() },
            SheetAction("Copy all as HAR-ish JSON") { ctx.copyText(harish(n.requests), "Requests copied") },
        ))
    }

    private fun harish(reqs: List<NetRequest>): String = JSONArray(reqs.map { r ->
        JSONObject().put("url", r.url).put("method", r.method).put("status", r.status).put("type", r.type)
            .put("size", r.encodedSize).put("timeMs", r.durationMs.toInt())
            .put("requestHeaders", JSONObject(r.requestHeaders as Map<*, *>)).put("responseHeaders", JSONObject(r.responseHeaders as Map<*, *>))
    }).toString(2)

    private fun requestActions(r: NetRequest) {
        val n = session?.network ?: return
        ctx.actions(r.url, listOf(
            SheetAction("Copy URL") { ctx.copyText(r.url, "URL copied") },
            SheetAction("Copy as cURL") { n.getPostData(r) { ctx.copyText(n.curl(r, it), "cURL copied") } },
            SheetAction("Copy as fetch") { n.getPostData(r) { ctx.copyText(n.fetchSnippet(r, it), "fetch copied") } },
            SheetAction("Copy response") { n.getBody(r) { b, b64, err -> if (b != null && !b64) ctx.copyText(b, "Response copied") else ctx.toast(err ?: "Binary response") } },
            SheetAction("Replay request") { n.replay(r) { ctx.toast("Replayed: ${it ?: "done"}") } },
            SheetAction("Open in new tab") { host.openInNewTab(r.url) },
        ))
    }

    // ── Detail ──

    private val detailTitle = ctx.text("", 14f, Pal.TEXT, bold = true, lines = 1).apply { ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
    private val detailSub = ctx.text("", 11.5f, Pal.MUTED, lines = 1)
    private val detailBody = FrameLayout(ctx)
    private var tabs: Segmented? = null
    private var tabNames: List<String> = emptyList()

    private fun openDetail(r: NetRequest) {
        detail = r
        detailTab = 0
        detailBox.removeAllViews()
        tabNames = buildList {
            add("Headers")
            if (r.hasPostData || r.postData != null) add("Payload")
            if (r.type == "WebSocket") add("Messages") else { add("Response"); add("Preview") }
            if (r.timing != null) add("Timing")
        }
        tabs = Segmented(ctx, tabNames) { detailTab = it; showTab() }
        detailBox.addView(ctx.vbox {
            addView(ctx.hbox {
                setPadding(dp(2), dp(4), dp(4), dp(2))
                addView(ctx.icon(R.drawable.ic_back, "Back to requests") { closeDetail() })
                addView(ctx.vbox {
                    addView(detailTitle)
                    addView(detailSub, lp().apply { topMargin = dp(2) })
                }, lp(0, WRAP, 1f))
                addView(ctx.icon(R.drawable.ic_replay, "Replay") { session?.network?.replay(r) { ctx.toast("Replayed: ${it ?: "done"}") } })
                addView(ctx.icon(R.drawable.ic_more, "More") { requestActions(r) })
            })
            addView(tabs, lp().apply { bottomMargin = dp(6) })
            addView(ctx.divider())
            addView(detailBody, lp(MATCH, 0, 1f))
        })
        refreshDetailHeader(r)
        detailBox.visibility = View.VISIBLE
        detailBox.alpha = 0f; detailBox.translationX = ctx.dp(24).toFloat()
        detailBox.animate().alpha(1f).translationX(0f).setDuration(160).start()
        showTab()
    }

    private fun refreshDetailHeader(r: NetRequest) {
        detailTitle.text = r.name
        detailSub.text = SpannableStringBuilder().colored(if (r.failed) r.errorText else "${r.status} ${r.statusText}".trim(), statusColor(r))
            .colored("  ·  ${r.method}  ·  ${bytes(r.encodedSize)}  ·  ${millis(r.durationMs)}", Pal.MUTED)
    }

    private fun closeDetail() {
        detail = null
        detailBox.visibility = View.GONE
        detailBox.removeAllViews()
    }

    private fun showTab() {
        val r = detail ?: return
        detailBody.removeAllViews()
        when (tabNames.getOrNull(detailTab)) {
            "Headers" -> detailBody.addView(headersView(r))
            "Payload" -> session?.network?.getPostData(r) { body -> codeOrText(body ?: "(empty)", pretty = true, mime = guessJson(body)) }
            "Response" -> loadBody(r, pretty = false)
            "Preview" -> loadBody(r, pretty = true)
            "Timing" -> detailBody.addView(timingView(r))
            "Messages" -> detailBody.addView(framesView(r))
        }
    }

    private fun guessJson(s: String?) = if (s != null && (s.trimStart().startsWith("{") || s.trimStart().startsWith("["))) "json" else "text"

    private fun loadBody(r: NetRequest, pretty: Boolean) {
        detailBody.addView(ctx.emptyState("Loading…"))
        session?.network?.getBody(r) { body, base64, err ->
            if (detail !== r) return@getBody
            detailBody.removeAllViews()
            when {
                body == null -> detailBody.addView(ctx.emptyState(err?.let { "No response body\n$it" } ?: "No response body"))
                base64 && r.mimeType.startsWith("image/") -> {
                    val bytes = try { Base64.decode(body, Base64.DEFAULT) } catch (e: Exception) { null }
                    val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    if (bmp == null) detailBody.addView(ctx.emptyState("Can't preview this image (${r.mimeType})"))
                    else detailBody.addView(ctx.vbox {
                        gravity = Gravity.CENTER
                        setPadding(dp(16), dp(16), dp(16), dp(16))
                        addView(ImageView(ctx).apply {
                            setImageBitmap(bmp); adjustViewBounds = true
                            background = rounded(Pal.SURFACE2, dp(8).toFloat())
                        }, lp(MATCH, 0, 1f))
                        addView(ctx.text("${bmp.width} × ${bmp.height}  ·  ${bytes(bytes.size.toLong())}  ·  ${r.mimeType}", 12f, Pal.MUTED).apply {
                            gravity = Gravity.CENTER; setPadding(0, dp(10), 0, 0) })
                    })
                }
                base64 -> detailBody.addView(ctx.emptyState("Binary response (${r.mimeType}, ${bytes(r.decodedSize)})"))
                else -> codeOrText(body, pretty, r.mimeType.ifEmpty { r.url })
            }
        }
    }

    private fun codeOrText(body: String, pretty: Boolean, mime: String) {
        detailBody.removeAllViews()
        var text = body
        var lang = Highlight.langFor(mime)
        if (pretty) {
            val t = body.trim()
            if (t.startsWith("{") || t.startsWith("[")) try {
                text = if (t.startsWith("{")) JSONObject(t).toString(2) else JSONArray(t).toString(2)
                lang = Lang.JS
            } catch (e: Exception) { }
            else if (PrettyPrinter.looksMinified(body) && (lang == Lang.JS || lang == Lang.CSS)) text = PrettyPrinter.format(body).lines.joinToString("\n")
        }
        detailBody.addView(CodeView(ctx).apply { setText(text, lang) })
    }

    private fun section(box: LinearLayout, title: String, rows: List<Pair<String, String>>) {
        if (rows.isEmpty()) return
        box.addView(ctx.text(title.uppercase(), 11f, Pal.FAINT, bold = true).apply {
            letterSpacing = 0.06f; setPadding(dp(14), dp(14), dp(14), dp(6)) })
        rows.forEach { (k, v) ->
            box.addView(ctx.vbox {
                setPadding(dp(14), dp(5), dp(14), dp(5))
                background = rowBg()
                addView(ctx.text(k, 11.5f, Pal.PROP, mono = true))
                addView(ctx.text(v, 12f, Pal.TEXT, mono = true).apply { setPadding(0, dp(1), 0, 0) })
                setOnLongClickListener { ctx.copyText("$k: $v", "Header copied"); true }
            })
        }
    }

    private fun headersView(r: NetRequest): View = ScrollView(ctx).apply {
        addView(ctx.vbox {
            setPadding(0, 0, 0, dp(16))
            section(this, "General", listOfNotNull(
                "Request URL" to r.url,
                "Method" to r.method,
                "Status" to (if (r.failed) r.errorText else "${r.status} ${r.statusText}".trim()),
                r.remoteAddress.takeIf { it.isNotEmpty() }?.let { "Remote address" to it },
                r.protocol.takeIf { it.isNotEmpty() }?.let { "Protocol" to it },
                r.initiator.takeIf { it.isNotEmpty() }?.let { "Initiator" to it },
                r.redirectedTo?.let { "Redirected to" to it },
                (if (r.fromCache) "Served from" to "cache" else if (r.fromServiceWorker) "Served from" to "service worker" else null),
            ))
            section(this, "Response headers", r.responseHeaders.toList().sortedBy { it.first.lowercase() })
            section(this, "Request headers", r.requestHeaders.toList().sortedBy { it.first.lowercase() })
            val q = r.url.substringAfter('?', "").substringBefore('#')
            if (q.isNotEmpty()) section(this, "Query string", q.split('&').map {
                val k = it.substringBefore('='); val v = it.substringAfter('=', "")
                fun d(s: String) = try { java.net.URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { s }
                d(k) to d(v)
            })
        })
    }

    private fun timingView(r: NetRequest): View {
        val t = r.timing ?: return ctx.emptyState("No timing data")
        fun span(a: String, b: String) = t.optDouble(b, -1.0).let { e -> val s = t.optDouble(a, -1.0); if (s >= 0 && e >= s) e - s else -1.0 }
        val waiting = t.optDouble("receiveHeadersEnd", -1.0) - t.optDouble("sendEnd", 0.0)
        val total = r.durationMs
        val download = if (total > 0) total - t.optDouble("receiveHeadersEnd", 0.0) else -1.0
        val phases = listOf(
            Triple("Queueing", t.optDouble("dnsStart", -1.0).takeIf { it > 0 } ?: -1.0, Pal.FAINT),
            Triple("DNS lookup", span("dnsStart", "dnsEnd"), Pal.FUNC),
            Triple("Connecting", span("connectStart", "connectEnd"), Pal.WARN),
            Triple("TLS", span("sslStart", "sslEnd"), Pal.KEYWORD),
            Triple("Request sent", span("sendStart", "sendEnd"), Pal.MUTED),
            Triple("Waiting (TTFB)", waiting, Pal.OK),
            Triple("Content download", download, Pal.ACCENT),
        ).filter { it.second > 0.05 }
        val max = phases.maxOfOrNull { it.second }?.coerceAtLeast(1.0) ?: 1.0
        return ScrollView(ctx).apply {
            addView(ctx.vbox {
                setPadding(dp(14), dp(12), dp(14), dp(16))
                phases.forEach { (label, ms, color) ->
                    addView(ctx.hbox {
                        setPadding(0, dp(6), 0, dp(6))
                        addView(ctx.text(label, 12.5f, Pal.TEXT), lp(dp(120), WRAP))
                        addView(FrameLayout(ctx).apply {
                            addView(View(ctx).apply { background = rounded(color, dp(3).toFloat()) },
                                FrameLayout.LayoutParams(0, dp(8), Gravity.CENTER_VERTICAL))
                            post { getChildAt(0).layoutParams.width = (width * (ms / max)).toInt().coerceAtLeast(dp(2)); getChildAt(0).requestLayout() }
                        }, lp(0, dp(12), 1f))
                        addView(ctx.text(millis(ms), 12f, Pal.MUTED).apply { gravity = Gravity.END }, lp(dp(64), WRAP))
                    })
                }
                addView(ctx.divider(), lp().apply { setMargins(0, dp(8), 0, dp(8)) })
                addView(ctx.hbox {
                    addView(ctx.text("Total", 13f, Pal.TEXT, bold = true), lp(0, WRAP, 1f))
                    addView(ctx.text(millis(total), 13f, Pal.TEXT, bold = true))
                })
            })
        }
    }

    private fun framesView(r: NetRequest): View {
        if (r.wsFrames.isEmpty()) return ctx.emptyState("No messages yet")
        val rows = Rows(create = { _, _ -> ctx.text("", 12f, Pal.TEXT, mono = true).apply {
            layoutParams = RecyclerView.LayoutParams(lp()); setPadding(dp(12), dp(6), dp(12), dp(6)); maxLines = 8; background = rowBg() } },
            bind = { v, item, _ ->
                val f = item as com.unixshells.devbrowser.inspector.WsFrame
                (v as TextView).text = SpannableStringBuilder().colored(if (f.sent) "↑ " else "↓ ", if (f.sent) Pal.OK else Pal.ACCENT)
                    .colored(if (f.opcode == 2) "(binary ${f.data.length} b64 chars)" else f.data, Pal.TEXT)
                v.setOnClickListener { ctx.copyText(f.data, "Message copied") }
            })
        rows.submit(r.wsFrames.toList())
        return ctx.recycler(rows).apply { hairlines(); background = ColorDrawable(Pal.BG) }
    }
}
