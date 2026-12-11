package com.unixshells.devbrowser

import android.app.Activity
import android.view.View
import android.widget.ImageView
import com.unixshells.devbrowser.ui.*

/** First-run sheet: says that ads are blocked and offers the default-browser role. */
class WelcomeSheet(private val ctx: Activity, private val requestDefaultBrowser: () -> Unit) {
    private val list = ctx.vbox()

    /** Shows the sheet unless Loupe is already the default browser; returns whether it did. */
    fun show(): Boolean {
        if (DefaultBrowser.isDefault(ctx)) return false
        val box = ctx.vbox {
            setPadding(0, 0, 0, dp(20))
            addView(ctx.text("Welcome to Loupe", 17f, Pal.TEXT, bold = true).apply { setPadding(dp(20), 0, dp(20), dp(4)) })
            addView(ctx.text("Ads and trackers are blocked. Tap the lock in the address bar to turn that off for a site, or use Settings to turn it off everywhere.",
                13f, Pal.MUTED).apply { setPadding(dp(20), 0, dp(20), dp(10)) })
            addView(list)
        }
        render()
        ctx.sheet(box)
        return true
    }

    /** Refreshes the card after the system default-browser prompt closes. */
    fun render() {
        list.removeAllViews()
        list.addView(if (DefaultBrowser.isDefault(ctx)) {
            card("Links from other apps open in Loupe.", null)
        } else {
            card("Open links from other apps in Loupe.", "Set")
        })
    }

    private fun card(sub: String, button: String?): View = ctx.hbox {
        setPadding(dp(16), dp(14), dp(14), dp(14))
        background = rounded(Pal.SURFACE2, dp(16).toFloat())
        addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_star); tint(if (button != null) Pal.ACCENT else Pal.OK) }, lp(dp(26), dp(26)))
        addView(ctx.vbox {
            addView(ctx.text("Default browser", 15f, Pal.TEXT, bold = true))
            addView(ctx.text(sub, 12.5f, Pal.MUTED).apply { setPadding(0, dp(2), 0, 0) })
        }, lp(0, WRAP, 1f).apply { marginStart = dp(14); marginEnd = dp(10) })
        if (button != null) addView(ctx.text(button, 13.5f, Pal.BG, bold = true).apply {
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = ripple(rounded(Pal.ACCENT, dp(18).toFloat()), dp(18).toFloat())
            setOnClickListener { requestDefaultBrowser() }
        })
        layoutParams = lp().apply { setMargins(dp(14), dp(6), dp(14), dp(6)) }
    }
}
