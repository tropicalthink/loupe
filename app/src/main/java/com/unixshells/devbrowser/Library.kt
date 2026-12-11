package com.unixshells.devbrowser

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.unixshells.devbrowser.ui.MATCH
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.Rows
import com.unixshells.devbrowser.ui.Segmented
import com.unixshells.devbrowser.ui.SheetAction
import com.unixshells.devbrowser.ui.WRAP
import com.unixshells.devbrowser.ui.actions
import com.unixshells.devbrowser.ui.dp
import com.unixshells.devbrowser.ui.field
import com.unixshells.devbrowser.ui.hbox
import com.unixshells.devbrowser.ui.icon
import com.unixshells.devbrowser.ui.lp
import com.unixshells.devbrowser.ui.recycler
import com.unixshells.devbrowser.ui.ripple
import com.unixshells.devbrowser.ui.rowBg
import com.unixshells.devbrowser.ui.sheet
import com.unixshells.devbrowser.ui.text
import com.unixshells.devbrowser.ui.vbox

/** History and bookmarks, in one searchable sheet. */
class Library(
    private val ctx: Context,
    private val store: Store,
    initial: Int = 0,
    private val onOpen: (String) -> Unit,
) {
    private lateinit var dialog: BottomSheetDialog
    private var mode = initial.coerceIn(0, 1)
    private var query = ""
    private lateinit var title: TextView
    private lateinit var clear: TextView
    private lateinit var segment: Segmented
    private lateinit var empty: TextView
    private val list = ctx.recycler(Rows(
        create = { _, _ -> row() },
        bind = { view, item, _ -> bind(view, item as Entry) },
    ))

    fun show() {
        title = ctx.text("", 17f, Pal.TEXT, bold = true)
        clear = ctx.text("Clear", 13f, Pal.MUTED, bold = true).apply {
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            background = ripple(null, ctx.dp(18).toFloat())
            setOnClickListener { confirmClear() }
        }
        segment = Segmented(ctx, listOf("History", "Bookmarks"), mode) {
            mode = it
            render()
        }
        empty = ctx.text("", 13f, Pal.FAINT).apply {
            gravity = Gravity.CENTER
            setPadding(0, ctx.dp(40), 0, ctx.dp(40))
        }
        val frame = FrameLayout(ctx).apply {
            addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(empty, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        }
        val box = ctx.vbox {
            setPadding(0, 0, 0, ctx.dp(8))
            addView(ctx.hbox {
                setPadding(ctx.dp(20), 0, ctx.dp(12), ctx.dp(4))
                addView(title, lp(0, WRAP, 1f))
                addView(clear)
            })
            addView(segment, lp().apply { setMargins(ctx.dp(12), 0, ctx.dp(12), ctx.dp(6)) })
            addView(ctx.field("Search") { query = it.trim().lowercase(); render() },
                lp().apply { setMargins(ctx.dp(16), 0, ctx.dp(16), ctx.dp(8)) })
            addView(frame, lp(MATCH, 0, 1f))
        }
        render()
        dialog = ctx.sheet(box, fullHeight = true)
    }

    private fun entries(): List<Entry> = if (mode == 0) store.history else store.bookmarks

    private fun render() {
        title.text = if (mode == 0) "History" else "Bookmarks"
        clear.visibility = if (entries().isEmpty()) View.GONE else View.VISIBLE
        val items = entries().filter {
            query.isEmpty() || it.title.lowercase().contains(query) ||
                it.url.lowercase().contains(query)
        }
        (list.adapter as? Rows)?.submit(items)
        empty.text = when {
            entries().isEmpty() && mode == 0 -> "No history yet"
            entries().isEmpty() -> "No bookmarks yet"
            items.isEmpty() -> "No matches"
            else -> ""
        }
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun row(): View = ctx.hbox(Gravity.CENTER_VERTICAL) {
        setPadding(ctx.dp(18), ctx.dp(9), ctx.dp(6), ctx.dp(9))
        background = rowBg()
        addView(ctx.vbox {
            addView(ctx.text("", 14f, Pal.TEXT, lines = 1).apply { tag = "title" })
            addView(ctx.text("", 11.5f, Pal.FAINT, lines = 1).apply {
                tag = "sub"
                setPadding(0, ctx.dp(2), 0, 0)
            })
        }, lp(0, WRAP, 1f))
        addView(ctx.icon(R.drawable.ic_close, "Remove", size = 34).apply { tag = "remove" })
    }

    private fun bind(view: View, entry: Entry) {
        view.findViewWithTag<TextView>("title").text = entry.title.ifBlank { entry.url }
        view.findViewWithTag<TextView>("sub").text = entry.url + " · " + relative(entry.time)
        view.findViewWithTag<View>("remove").setOnClickListener {
            remove(entry)
            render()
        }
        view.setOnClickListener {
            dialog.dismiss()
            onOpen(entry.url)
        }
        view.setOnLongClickListener {
            remove(entry)
            render()
            true
        }
    }

    private fun remove(entry: Entry) {
        if (mode == 0) store.removeHistory(entry.url) else store.removeBookmark(entry.url)
    }

    private fun confirmClear() {
        ctx.actions(
            if (mode == 0) "Clear all history?" else "Remove all bookmarks?",
            listOf(SheetAction("Delete all", destructive = true) {
                if (mode == 0) store.clearHistory() else store.clearBookmarks()
                render()
            }),
        )
    }

    private fun relative(time: Long): String {
        val diff = System.currentTimeMillis() - time
        return when {
            diff < 60_000 -> "just now"
            diff < 3_600_000 -> "${diff / 60_000}m ago"
            diff < 86_400_000 -> "${diff / 3_600_000}h ago"
            diff < 7 * 86_400_000 -> "${diff / 86_400_000}d ago"
            else -> java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault())
                .format(java.util.Date(time))
        }
    }
}
