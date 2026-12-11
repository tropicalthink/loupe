package com.unixshells.devbrowser

import android.content.Context
import android.net.Uri
import android.view.Gravity
import android.webkit.CookieManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.WRAP
import com.unixshells.devbrowser.ui.copyText
import com.unixshells.devbrowser.ui.dp
import com.unixshells.devbrowser.ui.hbox
import com.unixshells.devbrowser.ui.icon
import com.unixshells.devbrowser.ui.lp
import com.unixshells.devbrowser.ui.rowBg
import com.unixshells.devbrowser.ui.sheet
import com.unixshells.devbrowser.ui.text
import com.unixshells.devbrowser.ui.toast
import com.unixshells.devbrowser.ui.vbox

/** Security, cookies and site-specific actions, opened by tapping the URL bar's lock. */
class SiteInfo(
    private val ctx: Context,
    private val store: Store,
    private val url: String,
    private val title: String,
    private val blockedAds: Int,
    private val onReload: () -> Unit,
    private val onClearData: () -> Unit,
    private val onViewSource: () -> Unit,
) {
    fun show() {
        val uri = Uri.parse(url)
        val host = uri.host ?: url
        val secure = uri.scheme == "https"
        val local = UrlInput.isLocalHost(host)
        val cookies = CookieManager.getInstance().getCookie(url).orEmpty()
        val cookieCount = cookies.split(';').count { it.isNotBlank() }
        val (status, statusColor) = when {
            secure && local -> "Secure connection · local server" to Pal.OK
            secure -> "Secure connection" to Pal.OK
            local -> "Local server · no TLS" to Pal.MUTED
            else -> "Not secure" to Pal.WARN
        }
        val origin = "${uri.scheme}://${uri.authority}"
        val bookmarked = store.isBookmarked(url)
        val devServer = store.devServers.any { it.url.trimEnd('/') == origin }
        lateinit var dialog: BottomSheetDialog

        fun row(res: Int, label: String, sub: String? = null, color: Int = Pal.TEXT, run: () -> Unit) {
            val box = ctx.hbox(Gravity.CENTER_VERTICAL) {
                setPadding(ctx.dp(18), ctx.dp(10), ctx.dp(16), ctx.dp(10))
                background = rowBg()
                addView(ctx.icon(res, label, size = 36, tint = if (color == Pal.ERROR) Pal.ERROR else Pal.MUTED))
                addView(ctx.vbox {
                    addView(ctx.text(label, 14.5f, color))
                    if (sub != null) addView(ctx.text(sub, 11.5f, Pal.FAINT, lines = 1).apply {
                        setPadding(0, ctx.dp(2), 0, 0)
                    })
                }, lp(0, WRAP, 1f).apply { marginStart = ctx.dp(12) })
                setOnClickListener { dialog.dismiss(); run() }
            }
            (dialogContent ?: return).addView(box)
        }

        dialogContent = ctx.vbox {
            setPadding(0, 0, 0, ctx.dp(10))
            addView(ctx.vbox {
                setPadding(ctx.dp(20), 0, ctx.dp(20), ctx.dp(14))
                addView(ctx.text(host, 18f, Pal.TEXT, bold = true))
                addView(ctx.text(status, 12f, statusColor).apply { setPadding(0, ctx.dp(3), 0, 0) })
                addView(ctx.text(url, 11.5f, Pal.FAINT, lines = 2).apply { setPadding(0, ctx.dp(6), 0, 0) })
            })
            addView(android.view.View(ctx).apply { setBackgroundColor(Pal.BORDER); layoutParams = lp(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, 1) })
        }

        row(R.drawable.ic_copy, "Copy URL", url) { ctx.copyText(url, "URL copied") }
        if (cookieCount > 0) {
            row(R.drawable.ic_copy, "Copy cookies",
                if (cookieCount == 1) "1 cookie for this site" else "$cookieCount cookies for this site") {
                ctx.copyText(cookies, "Cookies copied")
            }
        } else {
            row(R.drawable.ic_info, "Cookies", "None set for this site") { ctx.toast("No cookies") }
        }
        row(if (bookmarked) R.drawable.ic_star else R.drawable.ic_star_border,
            if (bookmarked) "Remove bookmark" else "Bookmark this page") {
            ctx.toast(if (store.toggleBookmark(url, title)) "Bookmarked" else "Bookmark removed")
        }
        row(if (devServer) R.drawable.ic_terminal else R.drawable.ic_add,
            if (devServer) "Remove from dev servers" else "Save as dev server", origin) {
            if (devServer) {
                store.removeDevServer(origin)
                ctx.toast("Removed dev server")
            } else {
                store.addDevServer(origin, title)
                ctx.toast("Saved $origin")
            }
        }
        if (AdBlock.enabled) {
            val off = AdBlock.isAllowed(host)
            row(R.drawable.ic_block, if (off) "Ad blocking is off for this site" else "Ad blocking is on",
                if (off) "Tap to turn it back on" else "$blockedAds blocked on this page · tap to turn off for $host") {
                AdBlock.setAllowed(host, !off)
                onReload()
            }
        }
        row(R.drawable.ic_braces, "View page source") { onViewSource() }
        row(R.drawable.ic_delete, "Clear site data", "Cookies, storage and caches for $host",
            color = Pal.ERROR) { onClearData() }

        dialog = ctx.sheet(dialogContent!!)
    }

    private var dialogContent: android.widget.LinearLayout? = null
}
