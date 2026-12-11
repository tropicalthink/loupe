package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.OriginSecurity
import com.unixshells.devbrowser.inspector.OriginState
import com.unixshells.devbrowser.ui.*
import java.text.DateFormat
import java.util.Date

private class Verdict(val icon: Int, val color: Int, val title: String, val sub: String)
private class Head(val title: String)
private class Fact(val label: String, val value: String, val color: Int = Pal.TEXT)
private class OriginRow(val origin: OriginSecurity)
private class Action(val label: String, val run: () -> Unit)

/** Connection security for the page: its certificate, TLS parameters and every origin it loads from. */
class SecurityPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    /** The origin whose details are open, or null for the page overview. */
    private var selected: String? = null

    private val adapter = Rows(
        create = { _, kind -> rowView(kind) },
        bind = { v, item, _ -> bind(v as LinearLayout, item) },
        kind = { when (it) { is Verdict -> 0; is Head -> 1; is Fact -> 2; is OriginRow -> 3; else -> 4 } },
    )
    private val list = ctx.recycler(adapter)
    private val throttle = Throttle(list) { render() }
    private val crumb = ctx.text("", 12f, Pal.MUTED, lines = 1)
    private val crumbBar = ctx.hbox {
        setPadding(dp(2), 0, dp(12), 0)
        addView(ctx.icon(R.drawable.ic_back, "Back") { back() })
        addView(crumb, lp(0, WRAP, 1f))
        visibility = View.GONE
    }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(crumbBar, lp(MATCH, dp(40)))
        addView(list, lp(MATCH, 0, 1f))
    }

    override fun onBind() { selected = null }

    override fun onAttach(s: InspectorSession) {
        s.security.enable()
        listen(s.network.changed) { throttle.request() }
        listen(s.security.changed) { throttle.request() }
        listen(s.navigated) { selected = null; throttle.request() }
    }

    override fun back(): Boolean { if (selected != null) { selected = null; render(); return true }; return false }

    override fun render() {
        val s = session ?: return adapter.submit(emptyList())
        val sum = s.security.summary()
        val open = selected?.let { sel -> sum.origins.firstOrNull { it.origin == sel } }
        crumbBar.visibility = if (open != null) View.VISIBLE else View.GONE
        val items = mutableListOf<Any>()
        if (open != null) {
            crumb.text = open.origin
            items += verdict(open.origin, open)
            items.addAll(details(open))
        } else {
            items += verdict(sum.pageOrigin, sum.page)
            if (sum.pageOrigin.startsWith("https://") && sum.page?.cert == null && sum.page?.certError == null) {
                items += Action("Reload to read the certificate") { host.reloadPage() }
            }
            sum.page?.let { items.addAll(details(it)) }
            if (s.security.notes.isNotEmpty()) {
                items += Head("Browser notes")
                s.security.notes.forEach { items += Fact(it.title, it.summary, if (it.state == "insecure") Pal.WARN else Pal.TEXT) }
            }
            val insecure = sum.insecureOrigins
            if (insecure.isNotEmpty()) {
                items += Head("Loaded without encryption")
                insecure.forEach { items += OriginRow(it) }
            }
            val others = sum.origins.filter { it.origin != sum.pageOrigin && it !in insecure }
            if (others.isNotEmpty()) {
                items += Head(if (others.size == 1) "1 other origin" else "${others.size} other origins")
                others.sortedBy { it.state.ordinal }.forEach { items += OriginRow(it) }
            }
        }
        adapter.submit(items)
    }

    private fun plural(n: Long, word: String) = "$n $word" + if (n == 1L) "" else "s"

    private fun verdict(origin: String, o: OriginSecurity?): Verdict {
        val now = System.currentTimeMillis() / 1000
        val cert = o?.cert
        return when {
            origin.isEmpty() -> Verdict(R.drawable.ic_info, Pal.MUTED, "Nothing to inspect", "This page was not loaded over the network.")
            o?.certError != null -> Verdict(R.drawable.ic_info, Pal.ERROR, "Certificate is not trusted", o.certError!!.removePrefix("net::"))
            o?.state == OriginState.LOCAL -> Verdict(R.drawable.ic_info, Pal.MUTED, "Local server, no TLS", origin)
            origin.startsWith("http://") || origin.startsWith("ws://") || o?.state == OriginState.INSECURE ->
                Verdict(R.drawable.ic_info, Pal.WARN, "Not secure", if (cert == null) "$origin is not encrypted." else origin)
            cert != null && cert.daysLeft(now) < 0 -> Verdict(R.drawable.ic_info, Pal.ERROR, "Certificate has expired", origin)
            cert != null && o.mixed > 0 -> Verdict(R.drawable.ic_lock, Pal.WARN, "Secure, with mixed content",
                plural(o.mixed.toLong(), "request") + " flagged as mixed content.")
            cert != null -> Verdict(R.drawable.ic_lock, Pal.OK, "Connection is secure", origin)
            else -> Verdict(R.drawable.ic_lock, Pal.MUTED, "Connection details unknown", origin)
        }
    }

    private fun details(o: OriginSecurity): List<Any> {
        val c = o.cert ?: return emptyList()
        val items = mutableListOf<Any>()
        val days = c.daysLeft(System.currentTimeMillis() / 1000)
        val fmt = DateFormat.getDateInstance(DateFormat.MEDIUM)
        items += Head("Certificate")
        items += Fact("Issued to", c.subject)
        items += Fact("Issued by", c.issuer)
        items += Fact("Valid", fmt.format(Date(c.validFrom * 1000)) + " to " + fmt.format(Date(c.validTo * 1000)))
        items += when {
            days < 0 -> Fact("Expiry", "Expired " + plural(-days, "day") + " ago", Pal.ERROR)
            days == 0L -> Fact("Expiry", "Expires today", Pal.WARN)
            days < 15 -> Fact("Expiry", "Expires in " + plural(days, "day"), Pal.WARN)
            else -> Fact("Expiry", "Expires in " + plural(days, "day"))
        }
        if (c.sans.isNotEmpty()) {
            items += Fact("Also valid for", c.sans.take(8).joinToString(", ") + if (c.sans.size > 8) " and ${c.sans.size - 8} more" else "")
        }
        items += Head("Connection")
        items += Fact("Protocol", c.protocol)
        if (c.keyExchange.isNotEmpty()) items += Fact("Key exchange", c.keyExchange)
        if (c.cipher.isNotEmpty()) items += Fact("Cipher", c.cipher)
        if (c.transparency.isNotEmpty() && c.transparency != "unknown") items += Fact("Certificate Transparency", c.transparency)
        items += Fact("Requests", o.requests.toString())
        return items
    }

    private fun rowView(kind: Int): View = when (kind) {
        0 -> ctx.hbox {
            setPadding(dp(16), dp(16), dp(16), dp(14))
            addView(ImageView(ctx).apply { tag = "icon" }, lp(dp(30), dp(30)))
            addView(ctx.vbox {
                addView(ctx.text("", 16f, Pal.TEXT, bold = true).apply { tag = "title" })
                addView(ctx.text("", 12f, Pal.MUTED).apply { tag = "sub" }, lp().apply { topMargin = dp(2) })
            }, lp(0, WRAP, 1f).apply { marginStart = dp(14) })
        }
        1 -> ctx.hbox {
            setPadding(dp(16), dp(14), dp(16), dp(6))
            addView(ctx.text("", 11f, Pal.FAINT, bold = true).apply { tag = "title" })
        }
        2 -> ctx.hbox(android.view.Gravity.TOP) {
            setPadding(dp(16), dp(7), dp(16), dp(7))
            background = rowBg()
            addView(ctx.text("", 12.5f, Pal.MUTED).apply { tag = "label" }, lp(dp(112), WRAP))
            addView(ctx.text("", 12.5f, Pal.TEXT).apply { tag = "value" }, lp(0, WRAP, 1f))
        }
        3 -> ctx.hbox {
            setPadding(dp(16), dp(9), dp(8), dp(9))
            background = rowBg()
            addView(View(ctx).apply { tag = "dot" }, lp(dp(8), dp(8)))
            addView(ctx.vbox {
                addView(ctx.text("", 13f, Pal.TEXT, lines = 1).apply { tag = "title"; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
                addView(ctx.text("", 11f, Pal.FAINT, lines = 1).apply { tag = "sub" }, lp().apply { topMargin = dp(2) })
            }, lp(0, WRAP, 1f).apply { marginStart = dp(12) })
            addView(ctx.icon(R.drawable.ic_chevron_right, "Open", size = 28, tint = Pal.FAINT))
        }
        else -> ctx.hbox {
            setPadding(dp(60), 0, dp(16), dp(8))
            addView(ctx.text("", 13f, Pal.ACCENT, bold = true).apply { tag = "title"; setPadding(0, dp(8), dp(12), dp(8)) })
        }
    }.apply { layoutParams = RecyclerView.LayoutParams(lp()) }

    private fun stateColor(s: OriginState) = when (s) {
        OriginState.SECURE -> Pal.OK
        OriginState.INSECURE -> Pal.WARN
        else -> Pal.FAINT
    }

    private fun bind(v: LinearLayout, item: Any) {
        when (item) {
            is Verdict -> {
                v.findViewWithTag<ImageView>("icon").apply { setImageResource(item.icon); tint(item.color) }
                v.findViewWithTag<TextView>("title").apply { text = item.title; setTextColor(item.color) }
                v.findViewWithTag<TextView>("sub").text = item.sub
            }
            is Head -> v.findViewWithTag<TextView>("title").text = item.title.uppercase()
            is Fact -> {
                v.findViewWithTag<TextView>("label").text = item.label
                v.findViewWithTag<TextView>("value").apply { text = item.value; setTextColor(item.color) }
                v.setOnLongClickListener { ctx.copyText(item.value, item.label + " copied"); true }
            }
            is OriginRow -> {
                val o = item.origin
                v.findViewWithTag<View>("dot").background = rounded(stateColor(o.state), ctx.dp(4).toFloat())
                v.findViewWithTag<TextView>("title").text = o.origin
                val what = when {
                    o.certError != null -> o.certError!!.removePrefix("net::")
                    o.cert != null -> o.cert!!.protocol
                    o.state == OriginState.LOCAL -> "Local, no TLS"
                    o.state == OriginState.INSECURE -> "Not encrypted"
                    else -> "No details yet"
                }
                v.findViewWithTag<TextView>("sub").text = what + " · " + plural(o.requests.toLong(), "request")
                v.setOnClickListener { selected = o.origin; render(); list.scrollToPosition(0) }
            }
            is Action -> v.findViewWithTag<TextView>("title").apply { text = item.label; setOnClickListener { item.run() } }
        }
    }
}
