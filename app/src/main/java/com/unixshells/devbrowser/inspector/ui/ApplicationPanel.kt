package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.text.SpannableStringBuilder
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.CacheEntry
import com.unixshells.devbrowser.inspector.CacheInfo
import com.unixshells.devbrowser.inspector.Cookie
import com.unixshells.devbrowser.inspector.IdbDatabase
import com.unixshells.devbrowser.inspector.IdbStore
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.RemoteObj
import com.unixshells.devbrowser.inspector.Worker
import com.unixshells.devbrowser.ui.*
import java.text.DateFormat
import java.util.Date

private data class KV(val key: String, val value: String, val local: Boolean)
private data class StoreRow(val db: IdbDatabase, val store: IdbStore)
private data class DbHead(val db: IdbDatabase)
private data class IdbEntry(val key: RemoteObj, val value: RemoteObj, val index: Int)
private object MoreRow

class ApplicationPanel(ctx: Context, host: InspectorHost) : Panel(ctx, host) {
    private val sections = listOf("Local storage", "Session storage", "Cookies", "IndexedDB", "Cache", "Service workers")
    private var section = 0
    private var query = ""
    private var openStore: StoreRow? = null
    private var storeEntries = mutableListOf<IdbEntry>()
    private var storeHasMore = false
    private var openCache: CacheInfo? = null
    private var cacheEntries: List<CacheEntry> = emptyList()
    private val tree: ObjTree = ObjTree { render() }

    private val adapter = Rows(
        create = { _, kind -> if (kind == 1) ctx.treeRowView() else rowView() },
        bind = { v, item, _ -> bind(v, item) },
        kind = { if (it is TreeRow) 1 else 0 },
    )
    private val list = ctx.recycler(adapter).apply { hairlines() }
    private val throttle = Throttle(list) { render() }
    private val emptyBox = FrameLayout(ctx)
    private val crumb = ctx.text("", 12f, Pal.MUTED, lines = 1)
    private val crumbBar = ctx.hbox {
        setPadding(dp(2), 0, dp(12), 0)
        addView(ctx.icon(R.drawable.ic_back, "Back") { back() })
        addView(crumb, lp(0, WRAP, 1f))
        visibility = View.GONE
    }
    private val originText = ctx.text("", 11f, Pal.FAINT, lines = 1)
    private val addBtn = ctx.icon(R.drawable.ic_add, "Add") { add() }

    override val view: View = ctx.vbox {
        setBackgroundColor(Pal.BG)
        addView(Segmented(ctx, sections) { section = it; openStore = null; openCache = null; query = ""; refresh() }, lp().apply { topMargin = dp(4) })
        addView(ctx.hbox {
            setPadding(dp(8), dp(4), dp(4), dp(6))
            addView(ctx.field("Filter") { query = it.lowercase(); render() }, lp(0, WRAP, 1f))
            addView(addBtn)
            addView(ctx.icon(R.drawable.ic_replay, "Refresh") { refresh() })
            addView(ctx.icon(R.drawable.ic_more, "More") { options() })
        })
        addView(crumbBar, lp(MATCH, dp(40)))
        addView(ctx.divider())
        addView(FrameLayout(ctx).apply {
            addView(list)
            addView(emptyBox, FrameLayout.LayoutParams(MATCH, MATCH))
        }, lp(MATCH, 0, 1f))
        addView(ctx.divider())
        addView(originText.apply { setPadding(dp(12), dp(6), dp(12), dp(6)) })
    }

    override fun onBind() { openStore = null; openCache = null; tree.clear(); tree.session = session }
    override fun onAttach(s: InspectorSession) {
        s.storage.enable()
        listen(s.storage.changed) { throttle.request() }
        listen(s.navigated) { openStore = null; openCache = null; throttle.request() }
    }

    private fun refresh() {
        val st = session?.storage ?: return
        when {
            openStore != null -> loadStore(reset = true)
            openCache != null -> openCache?.let { c -> st.cacheEntries(c) { cacheEntries = it; render() } }
            else -> st.load()
        }
        render()
    }

    override fun back(): Boolean {
        if (openStore != null) { openStore = null; tree.clear(); render(); return true }
        if (openCache != null) { openCache = null; render(); return true }
        return false
    }

    private fun matchesQ(vararg s: String) = query.isEmpty() || s.any { it.lowercase().contains(query) }

    override fun render() {
        val st = session?.storage
        emptyBox.removeAllViews()
        if (st == null) { adapter.submit(emptyList()); return }
        originText.text = st.origin
        val out = ArrayList<Any>()
        crumbBar.visibility = if (openStore != null || openCache != null) View.VISIBLE else View.GONE
        addBtn.visibility = if (section <= 2) View.VISIBLE else View.GONE
        when (section) {
            0, 1 -> (if (section == 0) st.local else st.sessionItems).filter { matchesQ(it.first, it.second) }
                .forEach { out += KV(it.first, it.second, section == 0) }
            2 -> st.cookies.filter { matchesQ(it.name, it.value, it.domain) }.forEach { out += it }
            3 -> {
                val os = openStore
                if (os != null) {
                    crumb.text = "${os.db.name} › ${os.store.name}"
                    storeEntries.forEach { e ->
                        if (matchesQ(e.key.format(), e.value.format())) {
                            out += e
                            tree.emit(out, "e${e.index}", 1)
                        }
                    }
                    if (storeHasMore) out += MoreRow
                } else st.databases.forEach { db ->
                    out += DbHead(db)
                    db.stores.filter { matchesQ(it.name) }.forEach { out += StoreRow(db, it) }
                }
            }
            4 -> {
                val oc = openCache
                if (oc != null) { crumb.text = oc.name; cacheEntries.filter { matchesQ(it.url) }.forEach { out += it } }
                else st.caches.filter { matchesQ(it.name) }.forEach { out += it }
            }
            5 -> st.workers.values.filter { matchesQ(it.scope, it.scriptUrl) }.forEach { out += it }
        }
        adapter.submit(out)
        if (out.isEmpty()) emptyBox.addView(ctx.emptyState(when (section) {
            0 -> "No localStorage items for this origin"
            1 -> "No sessionStorage items"
            2 -> "No cookies for this page"
            3 -> if (openStore != null) "This object store is empty" else "No IndexedDB databases"
            4 -> if (openCache != null) "This cache is empty" else "No Cache Storage caches"
            else -> "No service workers registered for this origin"
        }, if (section <= 2) "Add one" else null) { add() })
    }

    private fun rowView(): View = ctx.hbox(Gravity.TOP) {
        layoutParams = RecyclerView.LayoutParams(lp())
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = rowBg()
        addView(ctx.vbox {
            addView(ctx.text("", 12.5f, Pal.TEXT, mono = true, lines = 2).apply { tag = "a" })
            addView(ctx.text("", 12f, Pal.MUTED, mono = true, lines = 3).apply { tag = "b"; setPadding(0, dp(2), 0, 0) })
            addView(ctx.text("", 11f, Pal.FAINT, lines = 2).apply { tag = "c"; setPadding(0, dp(3), 0, 0) })
        }, lp(0, WRAP, 1f))
        addView(ctx.text("", 11f, Pal.FAINT).apply { tag = "d"; gravity = Gravity.END }, lp(WRAP).apply { marginStart = dp(8) })
    }

    private fun bind(v: View, item: Any) {
        if (item is TreeRow) { bindTreeRow(v as TextView, item, tree.isOpen(item.key)) { tree.toggle(item.key, item.prop?.value) }; return }
        val a = v.findViewWithTag<TextView>("a"); val b = v.findViewWithTag<TextView>("b")
        val c = v.findViewWithTag<TextView>("c"); val d = v.findViewWithTag<TextView>("d")
        fun set(x: CharSequence, y: CharSequence = "", z: CharSequence = "", w: CharSequence = "") {
            a.text = x; b.text = y; c.text = z; d.text = w
            b.visibility = if (y.isEmpty()) View.GONE else View.VISIBLE
            c.visibility = if (z.isEmpty()) View.GONE else View.VISIBLE
        }
        a.setTextColor(Pal.TEXT)
        v.setOnLongClickListener(null)
        v.setPadding(v.dp(12), v.dp(8), v.dp(12), v.dp(8))
        val st = session?.storage ?: return
        when (item) {
            is KV -> {
                set(item.key, item.value.ifEmpty { "\"\"" }, w = bytes((item.key.length + item.value.length).toLong()))
                v.setOnClickListener { editItem(item) }
                v.setOnLongClickListener { ctx.copyText(item.value, "Value copied"); true }
            }
            is Cookie -> {
                val flags = listOfNotNull(if (item.httpOnly) "HttpOnly" else null, if (item.secure) "Secure" else null,
                    item.sameSite.takeIf { it.isNotEmpty() })
                val expires = if (item.session || item.expires <= 0) "Session" else DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date((item.expires * 1000).toLong()))
                set(item.name, item.value, "${item.domain}${item.path}  ·  $expires" + (if (flags.isNotEmpty()) "  ·  " + flags.joinToString(" ") else ""), bytes(item.size.toLong()))
                v.setOnClickListener { editCookie(item) }
                v.setOnLongClickListener { ctx.copyText(item.value, "Value copied"); true }
            }
            is DbHead -> {
                set(SpannableStringBuilder().colored(item.db.name, Pal.TEXT), z = "version ${item.db.version.toLong()}  ·  ${item.db.stores.size} object stores")
                v.setOnClickListener(null)
                v.setOnLongClickListener {
                    ctx.actions(item.db.name, listOf(SheetAction("Delete database", destructive = true) { st.deleteDatabase(item.db) })); true
                }
            }
            is StoreRow -> {
                v.setPadding(v.dp(28), v.dp(8), v.dp(12), v.dp(8))
                set(item.store.name, z = listOfNotNull(item.store.keyPath.takeIf { it.isNotEmpty() }?.let { "keyPath: $it" },
                    if (item.store.autoIncrement) "autoIncrement" else null).joinToString("  ·  "), w = "›")
                v.setOnClickListener { openStore = item; tree.clear(); loadStore(reset = true) }
                v.setOnLongClickListener {
                    ctx.actions(item.store.name, listOf(SheetAction("Clear object store", destructive = true) { st.clearStore(item.db, item.store) })); true
                }
            }
            is IdbEntry -> {
                val open = tree.isOpen("e${item.index}")
                set(SpannableStringBuilder().colored(if (item.value.expandable) (if (open) "▾ " else "▸ ") else "", Pal.FAINT)
                    .colored(item.key.format(), valueColor(item.key)), item.value.format())
                v.setOnClickListener { if (item.value.expandable) tree.toggle("e${item.index}", item.value) }
            }
            is MoreRow -> {
                set("Load more"); a.setTextColor(Pal.ACCENT)
                v.setOnClickListener { loadStore(reset = false) }
            }
            is CacheInfo -> {
                set(item.name, w = "›")
                v.setOnClickListener { openCache = item; st.cacheEntries(item) { cacheEntries = it; render() }; render() }
                v.setOnLongClickListener { ctx.actions(item.name, listOf(SheetAction("Delete cache", destructive = true) { st.deleteCache(item) })); true }
            }
            is CacheEntry -> {
                set(item.url.substringAfter("://"), z = "${item.method}  ·  ${item.status}  ·  ${item.type}")
                v.setOnClickListener { ctx.copyText(item.url, "URL copied") }
            }
            is Worker -> {
                set(item.scope, item.scriptUrl.substringAfterLast('/'), "${item.status}  ·  ${item.running}")
                v.setOnClickListener {
                    ctx.actions(item.scope, listOf(
                        SheetAction("Update") { st.updateWorker(item) },
                        SheetAction("Open script") { host.openSource(item.scriptUrl, 0) },
                        SheetAction("Unregister", destructive = true) { st.unregisterWorker(item) },
                    ))
                }
            }
        }
    }

    private fun loadStore(reset: Boolean) {
        val st = session?.storage ?: return
        val os = openStore ?: return
        if (reset) { storeEntries.clear(); tree.clear() }
        val skip = storeEntries.size
        st.idbData(os.db, os.store, skip) { rows, more ->
            if (openStore !== os) return@idbData
            rows.forEachIndexed { i, (k, value) -> storeEntries += IdbEntry(k, value, skip + i) }
            storeHasMore = more
            render()
        }
        render()
    }

    private fun editItem(item: KV) {
        val st = session?.storage ?: return
        ctx.form(if (item.local) "localStorage" else "sessionStorage", listOf(Triple("Key", item.key, false), Triple("Value", item.value, true)),
            extra = SheetAction("Delete", destructive = true) { st.removeItem(item.local, item.key) }) { v ->
            if (v[0] != item.key) st.removeItem(item.local, item.key)
            if (v[0].isNotEmpty()) st.setItem(item.local, v[0], v[1])
        }
    }

    private fun editCookie(c: Cookie?) {
        val st = session?.storage ?: return
        ctx.form(if (c == null) "New cookie" else "Cookie", listOf(
            Triple("Name", c?.name ?: "", false), Triple("Value", c?.value ?: "", true),
            Triple("Path", c?.path ?: "/", false)),
            extra = c?.let { SheetAction("Delete", destructive = true) { st.deleteCookie(it) } }) { v ->
            if (v[0].isBlank()) return@form
            if (c != null && (c.name != v[0] || c.path != v[2])) st.deleteCookie(c)
            st.setCookie((c ?: Cookie("", "", "", "/", 0.0, 0, false, false, true, "")).copy(name = v[0], value = v[1], path = v[2]))
        }
    }

    private fun add() {
        val st = session?.storage ?: return
        when (section) {
            0, 1 -> ctx.form("New item", listOf(Triple("Key", "", false), Triple("Value", "", true))) { v ->
                if (v[0].isNotEmpty()) st.setItem(section == 0, v[0], v[1])
            }
            2 -> editCookie(null)
            else -> ctx.toast("Add items from the page for this storage type")
        }
    }

    private fun options() {
        val st = session?.storage ?: return
        val clearCurrent = when (section) {
            0 -> SheetAction("Clear localStorage", destructive = true) { st.clearItems(true) }
            1 -> SheetAction("Clear sessionStorage", destructive = true) { st.clearItems(false) }
            2 -> SheetAction("Clear cookies", destructive = true) { st.clearCookies() }
            else -> null
        }
        ctx.actions(st.origin, listOfNotNull(clearCurrent,
            SheetAction("Clear all site data", destructive = true) {
                st.clearSiteData { ctx.toast("Cleared storage for ${st.origin}") }
            }))
    }
}

