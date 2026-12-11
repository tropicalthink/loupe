package com.unixshells.devbrowser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.unixshells.devbrowser.ui.*

/** Tabs as a two-column grid of page previews, with search, close and a round + button. */
class TabGrid(
    private val ctx: Context,
    private val tabs: TabManager,
    private val thumbs: Map<Int, Bitmap>,
    private val onNewTab: () -> Unit,
) {
    private lateinit var dialog: BottomSheetDialog
    private var query = ""
    private val title = ctx.text("", 17f, Pal.TEXT, bold = true)
    private val adapter = Rows(create = { _, _ -> card() }, bind = { v, item, _ -> bind(v, item as Tab) })

    fun show() {
        val list = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, 2)
            adapter = this@TabGrid.adapter
            itemAnimator = null
            setPadding(dp(10), 0, dp(10), dp(16)); clipToPadding = false
        }
        val box = ctx.vbox {
            addView(ctx.hbox {
                setPadding(dp(20), 0, dp(14), dp(10))
                addView(title, lp(0, WRAP, 1f))
                addView(ctx.text("Close all", 13f, Pal.MUTED, bold = true).apply {
                    setPadding(dp(12), dp(10), dp(12), dp(10)); background = ripple(null, dp(18).toFloat())
                    setOnClickListener {
                        ctx.actions("Close all ${tabs.tabCount} tabs?", listOf(SheetAction("Close all tabs", destructive = true) {
                            while (tabs.tabCount > 0) tabs.closeTab(0)
                            dialog.dismiss()
                        }))
                    }
                })
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_add); tint(Pal.BG); scaleType = ImageView.ScaleType.CENTER
                    background = ripple(rounded(Pal.ACCENT, dp(22).toFloat()), dp(22).toFloat())
                    contentDescription = "New tab"
                    setOnClickListener { dialog.dismiss(); onNewTab() }
                }, lp(dp(44), dp(44)).apply { marginStart = dp(6) })
            })
            if (tabs.tabCount > 6) addView(ctx.field("Search tabs") { query = it.lowercase(); render() },
                lp().apply { setMargins(dp(16), 0, dp(16), dp(8)) })
            addView(list, lp(MATCH, 0, 1f))
        }
        render()
        dialog = ctx.sheet(box, fullHeight = true)
        val active = tabs.activeIndex
        if (active > 1) list.scrollToPosition(active)
    }

    private fun render() {
        val all = tabs.allTabs
        title.text = if (all.size == 1) "1 tab" else "${all.size} tabs"
        adapter.submit(all.filter { query.isEmpty() || it.title.lowercase().contains(query) || it.url.lowercase().contains(query) })
    }

    private fun card(): View = ctx.vbox {
        layoutParams = RecyclerView.LayoutParams(MATCH, WRAP).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) }
        background = rounded(Pal.SURFACE2, dp(16).toFloat())
        clipToOutline = true
        addView(ctx.hbox {
            setPadding(dp(10), 0, dp(2), 0)
            addView(ImageView(ctx).apply { tag = "icon" }, lp(dp(16), dp(16)))
            addView(ctx.text("", 12.5f, Pal.TEXT, lines = 1).apply { tag = "title"; setPadding(dp(8), 0, dp(4), 0) }, lp(0, WRAP, 1f))
            addView(ctx.icon(R.drawable.ic_close, "Close tab", size = 34).apply { tag = "close" })
        }, lp(MATCH, dp(38)))
        addView(FrameLayout(ctx).apply {
            setBackgroundColor(Pal.SURFACE3)
            addView(ctx.text("", 22f, Pal.FAINT, bold = true).apply { tag = "letter"; gravity = Gravity.CENTER },
                FrameLayout.LayoutParams(MATCH, MATCH))
            addView(ImageView(ctx).apply { tag = "thumb"; scaleType = ImageView.ScaleType.CENTER_CROP },
                FrameLayout.LayoutParams(MATCH, MATCH))
        }, lp(MATCH, dp(196)))
    }

    private fun bind(v: View, tab: Tab) {
        val index = tabs.allTabs.indexOf(tab)
        val active = index == tabs.activeIndex
        v.foreground = if (active) rounded(Color.TRANSPARENT, v.dp(16).toFloat(), Pal.ACCENT, v.dp(2)) else null
        v.findViewWithTag<TextView>("title").text = tab.title.ifBlank { tab.url }.ifBlank { "New tab" }
        v.findViewWithTag<ImageView>("icon").apply {
            if (tab.favicon != null) { setImageBitmap(tab.favicon); visibility = View.VISIBLE } else visibility = View.GONE
        }
        val thumb = thumbs[tab.id]
        v.findViewWithTag<ImageView>("thumb").apply { setImageBitmap(thumb); visibility = if (thumb != null) View.VISIBLE else View.GONE }
        v.findViewWithTag<TextView>("letter").text = android.net.Uri.parse(tab.url).host?.removePrefix("www.")?.take(1)?.uppercase() ?: "+"
        v.findViewWithTag<View>("close").setOnClickListener {
            val i = tabs.allTabs.indexOf(tab)
            if (i >= 0) tabs.closeTab(i)
            if (tabs.tabCount == 0) dialog.dismiss() else render()
        }
        v.setOnClickListener {
            val i = tabs.allTabs.indexOf(tab)
            if (i >= 0) tabs.switchToTab(i)
            dialog.dismiss()
        }
        v.setOnLongClickListener {
            val pos = tabs.allTabs.indexOf(tab)
            if (pos < 0) return@setOnLongClickListener false
            val items = mutableListOf(
                SheetAction("Reload") { tab.webView.reload() },
                SheetAction("Duplicate") { tabs.createTab(tab.url); dialog.dismiss() },
                SheetAction("Copy URL") { ctx.copyText(tab.url, "URL copied") },
            )
            if (pos > 0) items += SheetAction("Move left") {
                tabs.moveTab(pos, pos - 1)
                render()
            }
            if (pos < tabs.tabCount - 1) items += SheetAction("Move right") {
                tabs.moveTab(pos, pos + 1)
                render()
            }
            items += SheetAction("Close tab", destructive = true) {
                tabs.closeTab(pos)
                if (tabs.tabCount == 0) dialog.dismiss() else render()
            }
            if (tabs.tabCount > 1) items += SheetAction("Close other tabs", destructive = true) {
                while (tabs.tabCount > 1) {
                    val other = tabs.allTabs.indexOfFirst { it !== tab }
                    if (other < 0) break
                    tabs.closeTab(other)
                }
                val kept = tabs.allTabs.indexOf(tab)
                if (kept >= 0) tabs.switchToTab(kept)
                dialog.dismiss()
            }
            ctx.actions(tab.title.ifBlank { tab.url }, items)
            true
        }
    }
}

