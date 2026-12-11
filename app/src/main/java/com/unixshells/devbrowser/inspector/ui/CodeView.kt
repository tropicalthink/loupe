package com.unixshells.devbrowser.inspector.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.dp
import com.unixshells.devbrowser.ui.rounded

/**
 * A read-only code viewer: virtualised lines, a gutter that toggles breakpoints, syntax
 * colours, and a highlighted current line. Scrolls both ways without wrapping.
 */
class CodeView(context: Context) : FrameLayout(context) {
    companion object { private const val MAX_LINE = 4000 }

    var onGutterTap: ((Int) -> Unit)? = null
    var onLineLongPress: ((Int) -> Unit)? = null
    private var lines: List<String> = emptyList()
    private var lang = Lang.PLAIN
    private var comments = BooleanArray(0)
    private val cache = HashMap<Int, CharSequence>()
    private var gutterWidth = 0

    var markers: Set<Int> = emptySet()
        @SuppressLint("NotifyDataSetChanged") set(v) { if (field != v) { field = v; adapter.notifyDataSetChanged() } }
    var current: Int = -1
        @SuppressLint("NotifyDataSetChanged") set(v) { if (field != v) { field = v; adapter.notifyDataSetChanged() } }

    private val textSizeSp = 12f
    private val charWidth: Float = TextPaint().apply {
        typeface = Pal.MONO
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, textSizeSp, resources.displayMetrics)
    }.measureText("m")

    private inner class Holder(val row: LinearLayout, val gutter: TextView, val code: TextView) : RecyclerView.ViewHolder(row)

    private val adapter = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = lines.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val gutter = TextView(context).apply {
                typeface = Pal.MONO; textSize = textSizeSp - 1; gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, 0, dp(8), 0); includeFontPadding = false
            }
            val code = TextView(context).apply {
                typeface = Pal.MONO; textSize = textSizeSp; setTextColor(Pal.TEXT); isSingleLine = true
                includeFontPadding = false; setPadding(dp(10), 0, dp(16), 0); gravity = Gravity.CENTER_VERTICAL
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(gutter, LinearLayout.LayoutParams(gutterWidth, dp(20)))
                addView(code, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20)))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(20))
            }
            return Holder(row, gutter, code)
        }
        override fun onBindViewHolder(h: Holder, position: Int) {
            h.gutter.layoutParams.width = gutterWidth
            h.gutter.text = (position + 1).toString()
            val bp = position in markers
            h.gutter.setTextColor(if (bp) Color.WHITE else Pal.FAINT)
            h.gutter.background = if (bp) rounded(Pal.ACCENT, dp(3).toFloat()) else null
            h.row.setBackgroundColor(if (position == current) 0x33FFB547 else Color.TRANSPARENT)
            h.code.text = cache.getOrPut(position) {
                Highlight.line(lines[position], lang, comments.getOrElse(position) { false })
            }
            h.gutter.setOnClickListener { onGutterTap?.invoke(h.bindingAdapterPosition) }
            h.code.setOnLongClickListener { onLineLongPress?.invoke(h.bindingAdapterPosition); onLineLongPress != null }
        }
    }

    private val list = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context)
        adapter = this@CodeView.adapter
        itemAnimator = null
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = true
    }

    private val hsv = HorizontalScrollView(context).apply {
        isFillViewport = true
        overScrollMode = OVER_SCROLL_NEVER
        addView(list, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    init {
        setBackgroundColor(Pal.BG)
        addView(hsv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    val lineCount get() = lines.size
    fun lineText(i: Int) = lines.getOrNull(i) ?: ""

    @SuppressLint("NotifyDataSetChanged")
    fun setText(text: String, language: Lang) {
        lines = text.split('\n').map { if (it.length > MAX_LINE) it.take(MAX_LINE) + " …" else it.trimEnd('\r') }
        lang = language
        comments = Highlight.commentStates(lines, lang)
        cache.clear()
        val digits = lines.size.toString().length.coerceAtLeast(2)
        gutterWidth = (digits * charWidth).toInt() + dp(18)
        val longest = lines.maxOfOrNull { it.length } ?: 0
        list.layoutParams.width = (gutterWidth + dp(26) + longest * charWidth).toInt()
        list.requestLayout()
        adapter.notifyDataSetChanged()
    }

    fun scrollToLine(line: Int) {
        if (line < 0 || line >= lines.size) return
        hsv.scrollTo(0, 0)
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(line, (height / 3).coerceAtLeast(0))
    }
}
