package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.TextView
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.PropertyNode
import com.unixshells.devbrowser.inspector.RemoteObj
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.dp
import com.unixshells.devbrowser.ui.lp
import com.unixshells.devbrowser.ui.rowBg
import com.unixshells.devbrowser.ui.text

/** One line in an expanded object: a property at some depth, or a loading placeholder. */
data class TreeRow(val key: String, val depth: Int, val prop: PropertyNode?)

/** Expansion state for object trees; children are fetched on demand and cached by path. */
class ObjTree(private val onChange: () -> Unit) {
    var session: InspectorSession? = null
    private val expanded = HashMap<String, List<PropertyNode>?>()

    fun isOpen(key: String) = expanded.containsKey(key)

    fun toggle(key: String, obj: RemoteObj?) {
        if (expanded.containsKey(key)) {
            expanded.keys.removeAll { it == key || it.startsWith("$key/") }
            onChange(); return
        }
        val id = obj?.objectId ?: return
        val s = session ?: return
        expanded[key] = null
        onChange()
        s.getProperties(id) { props -> if (expanded.containsKey(key)) { expanded[key] = props; onChange() } }
    }

    /** Appends the visible children of [key] (and their open descendants) to [out]. */
    fun emit(out: MutableList<Any>, key: String, depth: Int) {
        if (!expanded.containsKey(key)) return
        val kids = expanded[key]
        if (kids == null) { out += TreeRow("$key/…", depth, null); return }
        for (k in kids) {
            val ck = "$key/${k.name}"
            out += TreeRow(ck, depth, k)
            if (k.value?.expandable == true) emit(out, ck, depth + 1)
        }
    }

    fun clear() = expanded.clear()
}

fun valueColor(o: RemoteObj?): Int = when (o?.type) {
    "string" -> Pal.STRING
    "number", "bigint" -> Pal.NUMBER
    "boolean", "undefined", "symbol" -> Pal.KEYWORD
    "function" -> Pal.FUNC
    "object" -> if (o.subtype == "null") Pal.KEYWORD else Pal.TEXT
    else -> Pal.TEXT
}

fun SpannableStringBuilder.colored(s: String, c: Int): SpannableStringBuilder {
    val start = length
    append(s)
    setSpan(ForegroundColorSpan(c), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return this
}

fun Context.treeRowView(): TextView = text("", 12f, Pal.TEXT, mono = true).apply {
    layoutParams = androidx.recyclerview.widget.RecyclerView.LayoutParams(lp())
    background = rowBg()
    maxLines = 3
}

fun bindTreeRow(v: TextView, r: TreeRow, open: Boolean, onToggle: () -> Unit) {
    v.setPadding(v.dp(14 + r.depth * 14), v.dp(3), v.dp(12), v.dp(3))
    val p = r.prop
    val b = SpannableStringBuilder()
    if (p == null) {
        b.colored("  loading…", Pal.FAINT)
        v.text = b; v.setOnClickListener(null); return
    }
    val canOpen = p.value?.expandable == true
    b.colored(if (canOpen) (if (open) "▾ " else "▸ ") else "  ", Pal.FAINT)
    b.colored(p.name, if (p.internal || !p.enumerable) Pal.FAINT else Pal.PROP)
    b.colored(": ", Pal.FAINT)
    when {
        p.value == null && p.isGetter -> b.colored("(…)", Pal.FAINT)
        else -> b.colored(p.value?.format(false) ?: "undefined", valueColor(p.value))
    }
    v.text = b
    v.setOnClickListener(if (canOpen) ({ _ -> onToggle() }) else null)
}
