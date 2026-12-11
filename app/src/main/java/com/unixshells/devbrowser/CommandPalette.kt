package com.unixshells.devbrowser

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

data class PaletteAction(val title: String, val keywords: String = "", val run: () -> Unit)

/**
 * The omnibox: one search box over open tabs, dev servers, bookmarks, history and
 * commands. Prefix the query with ">" to list commands only.
 */
class CommandPalette(
    private val context: Context,
    private val store: Store,
    private val currentUrl: String,
    private val tabs: List<Tab>,
    private val actions: List<PaletteAction>,
    private val onNavigate: (String) -> Unit,
    private val onSwitchTab: (Int) -> Unit,
    /** Runs "$ command" queries; null hides the option. */
    private val onShell: ((String) -> Unit)? = null,
    /** Text to start with instead of the current URL, e.g. ">" for the command list. */
    private val initialText: String? = null,
) {
    private class Item(
        val badge: String,
        val badgeColor: Int,
        val title: String,
        val subtitle: String,
        val keepOpen: Boolean = false,
        val onLongPress: (() -> Unit)? = null,
        val onPick: () -> Unit,
    )

    private val accent = Color.parseColor("#5AB0FF")
    private val green = Color.parseColor("#4ADE80")
    private val yellow = Color.parseColor("#FFB547")
    private val purple = Color.parseColor("#C792EA")
    private val grey = Color.parseColor("#8A9099")

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private fun dpOf(v: Int) = dp(v)

    private val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_NoActionBar)
    private val input = EditText(context)
    private val items = mutableListOf<Item>()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[items.size - 1 - position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = items[items.size - 1 - position]
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            row.addView(TextView(context).apply {
                text = item.badge
                textSize = 10f
                setTextColor(item.badgeColor)
                gravity = Gravity.CENTER
                typeface = android.graphics.Typeface.MONOSPACE
            }, LinearLayout.LayoutParams(dp(40), ViewGroup.LayoutParams.WRAP_CONTENT))
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = item.title.ifBlank { item.subtitle }
                textSize = 14f
                setTextColor(Color.parseColor("#E8EAED"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (item.subtitle.isNotBlank() && item.title.isNotBlank()) {
                col.addView(TextView(context).apply {
                    text = item.subtitle
                    textSize = 11f
                    setTextColor(grey)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            return row
        }
    }

    fun show() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0E0F12"))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        input.apply {
            setText(initialText ?: currentUrl.takeUnless { it == "about:blank" }.orEmpty())
            setSelectAllOnFocus(true)
            hint = "Search or URL · > commands · $ Termux"
            setHintTextColor(Color.parseColor("#6B7078"))
            setTextColor(Color.parseColor("#E8EAED"))
            textSize = 15f
            isSingleLine = true
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI or
                android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_GO
            setBackgroundResource(R.drawable.url_bar_bg)
            setPadding(dp(18), 0, dp(18), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = refresh()
            })
            setOnEditorActionListener { _, actionId, event ->
                val enter = actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (enter) {
                    if (query().isEmpty()) dialog.dismiss() else items.firstOrNull()?.let { pick(it) }
                }
                enter
            }
        }
        // Results stack up from the input at the bottom, best match nearest the thumb.
        val list = ListView(context).apply {
            adapter = this@CommandPalette.adapter
            divider = null
            isStackFromBottom = true
            transcriptMode = ListView.TRANSCRIPT_MODE_ALWAYS_SCROLL
            setOnItemClickListener { _, _, pos, _ -> pick(items[items.size - 1 - pos]) }
            setOnItemLongClickListener { _, _, pos, _ ->
                val lp = items[items.size - 1 - pos].onLongPress ?: return@setOnItemLongClickListener false
                lp(); refresh(); true
            }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(input, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dpOf(48)
        ).apply { setMargins(dp(10), dp(6), dp(10), dp(10)) })

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
        refresh()
        dialog.show()
        input.requestFocus()
        if (initialText != null) input.setSelection(input.text.length) else input.selectAll()
    }

    private fun pick(item: Item) {
        if (!item.keepOpen) dialog.dismiss()
        item.onPick()
    }

    /** The prefilled current URL counts as an empty query until it is edited. */
    private fun query(): String {
        val raw = input.text.toString()
        return if (raw == currentUrl) "" else raw.trim()
    }

    private fun matches(q: String, haystack: String): Boolean {
        if (q.isEmpty()) return true
        val h = haystack.lowercase()
        return q.lowercase().split(' ').filter { it.isNotEmpty() }.all { h.contains(it) }
    }

    private fun actionItem(a: PaletteAction) = Item(">", purple, a.title, "") { a.run() }

    private fun refresh() {
        val q = query()
        items.clear()

        if (q.startsWith("$") && onShell != null) {
            val cmd = q.drop(1).trim()
            if (cmd.isNotEmpty()) {
                items += Item("$", green, "Run in Termux: $cmd", "Opens a Termux session") { onShell.invoke(cmd) }
            }
            adapter.notifyDataSetChanged()
            return
        }

        if (q.startsWith(">")) {
            val aq = q.drop(1).trim()
            actions.filter { matches(aq, it.title + " " + it.keywords) }.forEach { items += actionItem(it) }
            adapter.notifyDataSetChanged()
            return
        }

        val shown = mutableSetOf<String>()
        if (q.isNotEmpty()) {
            val target = UrlInput.resolve(q, store.devServerHosts())
            if (UrlInput.isSearch(target)) {
                items += Item("FIND", accent, "Search “$q”", "") { onNavigate(target) }
            } else {
                items += Item("GO", accent, target, "") { onNavigate(target) }
                if (store.devServers.none { it.url == target }) {
                    items += Item("+DEV", green, "Save as dev server", target) {
                        store.addDevServer(target, "")
                        toast("Saved dev server")
                        onNavigate(target)
                    }
                }
            }
        }

        tabs.forEachIndexed { i, t ->
            if (matches(q, t.title + " " + t.url)) {
                items += Item("TAB", accent, t.title, t.url) { onSwitchTab(i) }
            }
        }
        store.devServers.filter { matches(q, it.title + " " + it.url) }.forEach { e ->
            shown += e.url
            items += Item("DEV", green, e.title.ifBlank { e.url }, if (e.title.isBlank()) "" else e.url,
                onLongPress = { store.removeDevServer(e.url); toast("Removed dev server") }) {
                onNavigate(e.url)
            }
        }
        store.bookmarks.filter { matches(q, it.title + " " + it.url) }.forEach { e ->
            shown += e.url
            items += Item("★", yellow, e.title, e.url,
                onLongPress = { store.toggleBookmark(e.url, e.title); toast("Removed bookmark") }) {
                onNavigate(e.url)
            }
        }

        if (q.isEmpty()) {
            items += Item(">", purple, "Commands", "Or type > to search commands", keepOpen = true) {
                input.setText(">")
                input.setSelection(1)
            }
        } else {
            actions.filter { matches(q, it.title + " " + it.keywords) }.take(5).forEach { items += actionItem(it) }
        }

        store.history.asSequence()
            .filter { it.url !in shown && matches(q, it.title + " " + it.url) }
            .take(if (q.isEmpty()) 20 else 50)
            .forEach { e ->
                items += Item("HIST", grey, e.title, e.url,
                    onLongPress = { store.removeHistory(e.url); toast("Removed from history") }) {
                    onNavigate(e.url)
                }
            }

        adapter.notifyDataSetChanged()
    }

    private fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}
