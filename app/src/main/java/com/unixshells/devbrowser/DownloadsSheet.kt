package com.unixshells.devbrowser

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.unixshells.devbrowser.ui.MATCH
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.Rows
import com.unixshells.devbrowser.ui.SheetAction
import com.unixshells.devbrowser.ui.WRAP
import com.unixshells.devbrowser.ui.actions
import com.unixshells.devbrowser.ui.bytes
import com.unixshells.devbrowser.ui.copyText
import com.unixshells.devbrowser.ui.dp
import com.unixshells.devbrowser.ui.hbox
import com.unixshells.devbrowser.ui.icon
import com.unixshells.devbrowser.ui.lp
import com.unixshells.devbrowser.ui.recycler
import com.unixshells.devbrowser.ui.ripple
import com.unixshells.devbrowser.ui.rowBg
import com.unixshells.devbrowser.ui.sheet
import com.unixshells.devbrowser.ui.text
import com.unixshells.devbrowser.ui.tint
import com.unixshells.devbrowser.ui.toast
import com.unixshells.devbrowser.ui.vbox
import java.util.concurrent.Executors

/** A native list of the app's downloads with live progress and open/remove actions. */
class DownloadsSheet(private val ctx: Context) {

    private data class Item(
        val id: Long,
        val title: String,
        val status: Int,
        val done: Long,
        val total: Long,
        val mediaType: String?,
        val localUri: Uri?,
        val date: Long,
    )

    private lateinit var dialog: BottomSheetDialog
    private lateinit var title: TextView
    private lateinit var empty: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var current: List<Item> = emptyList()
    private var loading = false
    private var visible = true
    private val adapter = Rows(
        create = { _, _ -> row() },
        bind = { view, item, _ -> bind(view, item as Item) },
    )
    private val list = ctx.recycler(adapter)
    private val tick = object : Runnable {
        override fun run() {
            if (!visible) return
            refresh()
            if (current.any { it.status == DownloadManager.STATUS_RUNNING ||
                    it.status == DownloadManager.STATUS_PENDING })
                handler.postDelayed(this, 1200)
        }
    }

    private val dm get() = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager

    fun show() {
        title = ctx.text("Downloads", 17f, Pal.TEXT, bold = true)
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
                setPadding(ctx.dp(20), 0, ctx.dp(8), ctx.dp(4))
                addView(title, lp(0, WRAP, 1f))
                addView(ctx.icon(R.drawable.ic_more, "Download options") { options() })
            })
            addView(frame, lp(MATCH, 0, 1f))
        }
        dialog = ctx.sheet(box, fullHeight = true)
        dialog.setOnDismissListener {
            visible = false
            handler.removeCallbacks(tick)
            io.shutdown()
        }
        refresh()
        handler.postDelayed(tick, 1200)
    }

    private fun refresh() {
        if (loading) return
        loading = true
        io.execute {
            val items = query()
            handler.post {
                loading = false
                current = items
                adapter.submit(items)
                renderEmpty()
            }
        }
    }

    private fun renderEmpty() {
        empty.text = when {
            current.isEmpty() -> "No downloads yet"
            else -> ""
        }
        empty.visibility = if (current.isEmpty()) View.VISIBLE else View.GONE
        title.text = if (current.size == 1) "1 download" else "${current.size} downloads"
    }

    private fun query(): List<Item> {
        val out = mutableListOf<Item>()
        val cursor = dm.query(DownloadManager.Query())
        cursor.use { c ->
            val idCol = c.getColumnIndex(DownloadManager.COLUMN_ID)
            val titleCol = c.getColumnIndex(DownloadManager.COLUMN_TITLE)
            val statusCol = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
            val doneCol = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val totalCol = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            val typeCol = c.getColumnIndex(DownloadManager.COLUMN_MEDIA_TYPE)
            val uriCol = c.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
            val dateCol = c.getColumnIndex(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                out += Item(
                    id = id,
                    title = c.getString(titleCol) ?: "Download",
                    status = c.getInt(statusCol),
                    done = c.getLong(doneCol),
                    total = c.getLong(totalCol),
                    mediaType = c.getString(typeCol),
                    localUri = c.getString(uriCol)?.let { runCatching { Uri.parse(it) }.getOrNull() },
                    date = c.getLong(dateCol),
                )
            }
        }
        return out.sortedByDescending { it.date }.take(200)
    }

    private fun row(): View = ctx.hbox(Gravity.CENTER_VERTICAL) {
        setPadding(ctx.dp(18), ctx.dp(9), ctx.dp(10), ctx.dp(9))
        background = rowBg()
        addView(ctx.icon(R.drawable.ic_file, "Download", size = 36).apply { tag = "icon" })
        addView(ctx.vbox {
            addView(ctx.text("", 14f, Pal.TEXT, lines = 1).apply { tag = "title" })
            addView(ctx.text("", 11.5f, Pal.FAINT, lines = 1).apply {
                tag = "sub"
                setPadding(0, ctx.dp(2), 0, 0)
            })
        }, lp(0, WRAP, 1f).apply { marginStart = ctx.dp(12) })
    }

    private fun bind(view: View, item: Item) {
        val iconView = view.findViewWithTag<android.widget.ImageView>("icon")
        val (res, tintColor) = when (item.status) {
            DownloadManager.STATUS_RUNNING -> R.drawable.ic_play to Pal.ACCENT
            DownloadManager.STATUS_PAUSED, DownloadManager.STATUS_PENDING -> R.drawable.ic_pause to Pal.WARN
            DownloadManager.STATUS_SUCCESSFUL -> R.drawable.ic_file to Pal.OK
            else -> R.drawable.ic_block to Pal.ERROR
        }
        iconView.setImageResource(res)
        iconView.tint(tintColor)
        view.findViewWithTag<TextView>("title").text = item.title
        view.findViewWithTag<TextView>("sub").text = subtitle(item)
        view.setOnClickListener { open(item) }
        view.setOnLongClickListener { actions(item); true }
    }

    private fun subtitle(item: Item): String {
        val size = if (item.total > 0) "${bytes(item.done)} / ${bytes(item.total)}"
            else if (item.done > 0) bytes(item.done) else ""
        return when (item.status) {
            DownloadManager.STATUS_RUNNING -> {
                val percent = if (item.total > 0)
                    "${item.done * 100 / item.total}% · " else ""
                "Downloading · $percent$size"
            }
            DownloadManager.STATUS_PAUSED -> "Paused · $size"
            DownloadManager.STATUS_PENDING -> "Queued"
            DownloadManager.STATUS_SUCCESSFUL -> listOf("Complete", size)
                .filter { it.isNotEmpty() }.joinToString(" · ")
            DownloadManager.STATUS_FAILED -> "Failed"
            else -> size
        }
    }

    private fun open(item: Item) {
        if (item.status != DownloadManager.STATUS_SUCCESSFUL) {
            ctx.toast("This download isn't finished")
            return
        }
        val uri = item.localUri ?: dm.getUriForDownloadedFile(item.id)
        if (uri == null) {
            ctx.toast("The file is no longer available")
            return
        }
        val type = item.mediaType ?: dm.getMimeTypeForDownloadedFile(item.id) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            ctx.toast("No app can open this file")
        }
    }

    private fun actions(item: Item) {
        val items = mutableListOf<SheetAction>()
        items += SheetAction("Open") { open(item) }
        items += SheetAction("Copy file name") { ctx.copyText(item.title, "File name copied") }
        items += SheetAction("Remove download", destructive = true) {
            runCatching { dm.remove(item.id) }
            refresh()
        }
        ctx.actions(item.title, items)
    }

    private fun options() {
        val completed = current.count { it.status == DownloadManager.STATUS_SUCCESSFUL }
        val items = mutableListOf<SheetAction>()
        items += SheetAction("Open system Downloads") {
            runCatching { ctx.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                .onFailure { ctx.toast("No downloads app found") }
        }
        items += SheetAction("Refresh") { refresh() }
        if (completed > 0) items += SheetAction("Remove completed downloads", destructive = true) {
            io.execute {
                current.filter { it.status == DownloadManager.STATUS_SUCCESSFUL }
                    .forEach { runCatching { dm.remove(it.id) } }
                handler.post { refresh() }
            }
        }
        ctx.actions(null, items)
    }
}
