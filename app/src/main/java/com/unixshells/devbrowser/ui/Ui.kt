package com.unixshells.devbrowser.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog

/** Loupe's palette: neutral graphite surfaces, one blue accent, semantic reds/ambers/greens. */
object Pal {
    val BG = 0xFF0E0F12.toInt()
    val SURFACE = 0xFF17191E.toInt()
    val SURFACE2 = 0xFF1F2228.toInt()
    val SURFACE3 = 0xFF272B33.toInt()
    val BORDER = 0xFF2A2E36.toInt()
    val TEXT = 0xFFE8EAED.toInt()
    val MUTED = 0xFF9AA0A6.toInt()
    val FAINT = 0xFF6B7078.toInt()
    val ACCENT = 0xFF5AB0FF.toInt()
    val ACCENT_BG = 0x2E5AB0FF
    val ERROR = 0xFFFF6B6B.toInt()
    val ERROR_BG = 0x1CFF6B6B
    val WARN = 0xFFFFB547.toInt()
    val WARN_BG = 0x1CFFB547
    val OK = 0xFF4ADE80.toInt()
    val RIPPLE = 0x22FFFFFF

    // Syntax
    val TAG = 0xFF6CB6FF.toInt()
    val ATTR = 0xFF9CDCFE.toInt()
    val ATTR_VALUE = 0xFFF2B482.toInt()
    val KEYWORD = 0xFFC792EA.toInt()
    val STRING = 0xFFECC48D.toInt()
    val NUMBER = 0xFFF78C6C.toInt()
    val COMMENT = 0xFF6B7078.toInt()
    val PROP = 0xFFB4A7FF.toInt()
    val FUNC = 0xFF7FDBCA.toInt()

    val MONO: Typeface = Typeface.MONOSPACE
}

fun Context.dp(v: Number): Int = (v.toFloat() * resources.displayMetrics.density + 0.5f).toInt()
fun View.dp(v: Number): Int = context.dp(v)

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color); cornerRadius = radius
        if (strokeWidth > 0) setStroke(strokeWidth, stroke)
    }

fun ripple(content: Drawable?, radius: Float = 0f): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(Pal.RIPPLE), content, rounded(Color.WHITE, radius))

/** A pressable background for list rows. */
fun rowBg(selected: Boolean = false) = ripple(if (selected) ColorDrawable(Pal.ACCENT_BG) else null)

fun Context.text(s: CharSequence = "", size: Float = 13f, color: Int = Pal.TEXT, bold: Boolean = false,
                 mono: Boolean = false, lines: Int = 0): TextView = TextView(this).apply {
    text = s; textSize = size; setTextColor(color)
    typeface = if (mono) (if (bold) Typeface.create(Pal.MONO, Typeface.BOLD) else Pal.MONO)
               else if (bold) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
    if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
    includeFontPadding = false
}

fun Context.icon(res: Int, desc: String, size: Int = 36, tint: Int = Pal.MUTED, onClick: ((View) -> Unit)? = null): ImageView =
    ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        contentDescription = desc
        scaleType = ImageView.ScaleType.CENTER
        val pad = dp((size - 20) / 2)
        setPadding(pad, pad, pad, pad)
        background = ripple(null, dp(size).toFloat())
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        if (onClick != null) setOnClickListener(onClick)
        tooltipText = desc
    }

fun ImageView.tint(color: Int) { imageTintList = ColorStateList.valueOf(color) }

fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
    LinearLayout.LayoutParams(w, h, weight)

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.hbox(gravity: Int = Gravity.CENTER_VERTICAL, block: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL; this.gravity = gravity; block()
}

fun Context.vbox(block: LinearLayout.() -> Unit = {}) = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL; block()
}

fun Context.spacer() = View(this).apply { layoutParams = lp(0, 1, 1f) }

fun Context.divider() = View(this).apply { setBackgroundColor(Pal.BORDER); layoutParams = lp(MATCH, 1) }

/** A compact rounded search/filter field. */
fun Context.field(hint: String, mono: Boolean = false, onChange: ((String) -> Unit)? = null): EditText = EditText(this).apply {
    this.hint = hint
    textSize = 13f
    setTextColor(Pal.TEXT); setHintTextColor(Pal.FAINT)
    if (mono) typeface = Pal.MONO
    background = rounded(Pal.SURFACE2, dp(10).toFloat())
    setPadding(dp(12), dp(7), dp(12), dp(7))
    isSingleLine = true
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    imeOptions = EditorInfo.IME_ACTION_DONE
    if (onChange != null) addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = onChange(s?.toString() ?: "")
    })
}

/** A pill. */
fun Context.pill(label: String, selected: Boolean = false, onClick: (() -> Unit)? = null): TextView =
    text(label, 12.5f, if (selected) Pal.TEXT else Pal.MUTED, bold = selected).apply {
        gravity = Gravity.CENTER
        setPadding(dp(12), 0, dp(12), 0)
        background = ripple(rounded(if (selected) Pal.SURFACE3 else Color.TRANSPARENT, dp(14).toFloat()), dp(14).toFloat())
        layoutParams = LinearLayout.LayoutParams(WRAP, dp(28)).apply { marginEnd = dp(4) }
        if (onClick != null) setOnClickListener { onClick() }
    }

/** A scrolling row of pills where one is selected. */
class Segmented(context: Context, private var labels: List<String>, var selected: Int = 0,
                private val onSelect: (Int) -> Unit) : HorizontalScrollView(context) {
    private val row = context.hbox()
    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        addView(row)
        setPadding(dp(8), 0, dp(8), 0)
        clipToPadding = false
        render()
    }
    fun setLabels(l: List<String>) { if (l != labels) { labels = l; render() } }
    fun select(i: Int) { selected = i; render() }
    private fun render() {
        row.removeAllViews()
        labels.forEachIndexed { i, s -> row.addView(context.pill(s, i == selected) { selected = i; render(); onSelect(i) }) }
    }
}

/** Generic RecyclerView adapter over a list of rows of mixed kinds. */
class Rows(
    private val create: (ViewGroup, Int) -> View,
    private val bind: (View, Any, Int) -> Unit,
    private val kind: (Any) -> Int = { 0 },
) : RecyclerView.Adapter<Rows.Holder>() {
    class Holder(v: View) : RecyclerView.ViewHolder(v)
    var items: List<Any> = emptyList()
        private set
    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<Any>) { items = list; notifyDataSetChanged() }
    override fun getItemViewType(position: Int) = kind(items[position])
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(create(parent, viewType))
    override fun onBindViewHolder(holder: Holder, position: Int) = bind(holder.itemView, items[position], position)
    override fun getItemCount() = items.size
}

fun Context.recycler(adapter: Rows): RecyclerView = RecyclerView(this).apply {
    layoutManager = LinearLayoutManager(context)
    this.adapter = adapter
    itemAnimator = null
    isVerticalScrollBarEnabled = true
    overScrollMode = View.OVER_SCROLL_NEVER
}

/** Coalesces bursts of model updates into one render per frame. */
class Throttle(private val view: View, private val block: () -> Unit) {
    private var pending = false
    fun request() {
        if (pending) return
        pending = true
        view.postOnAnimation { pending = false; block() }
    }
}

fun Context.copyText(text: String, what: String = "Copied") {
    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(what, text))
    Toast.makeText(this, what, Toast.LENGTH_SHORT).show()
}

fun Context.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

/** A rounded bottom sheet holding [content]. */
fun Context.sheet(content: View, fullHeight: Boolean = false): BottomSheetDialog {
    val dialog = BottomSheetDialog(this)
    val frame = FrameLayout(this).apply {
        background = GradientDrawable().apply {
            setColor(Pal.SURFACE)
            val r = dp(16).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        val grab = View(context).apply { background = rounded(Pal.BORDER, dp(2).toFloat()) }
        addView(grab, FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(8) })
        addView(content, FrameLayout.LayoutParams(MATCH, if (fullHeight) MATCH else WRAP).apply { topMargin = dp(18) })
    }
    dialog.setContentView(frame)
    dialog.setOnShowListener {
        dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheetView ->
            sheetView.setBackgroundColor(Color.TRANSPARENT)
            if (fullHeight) sheetView.layoutParams.height = (resources.displayMetrics.heightPixels * 0.85).toInt()
            BottomSheetBehavior.from(sheetView).apply { state = BottomSheetBehavior.STATE_EXPANDED; skipCollapsed = true }
        }
    }
    dialog.show()
    return dialog
}

data class SheetAction(val label: String, val destructive: Boolean = false, val run: () -> Unit)

/** A list of actions in a bottom sheet, like a context menu. */
fun Context.actions(title: String?, items: List<SheetAction>) {
    lateinit var d: BottomSheetDialog
    val box = vbox {
        setPadding(0, 0, 0, dp(12))
        if (title != null) addView(text(title, 12f, Pal.MUTED, mono = true, lines = 2).apply {
            setPadding(dp(20), dp(4), dp(20), dp(10))
        })
        items.forEach { a ->
            addView(text(a.label, 15f, if (a.destructive) Pal.ERROR else Pal.TEXT).apply {
                setPadding(dp(20), dp(14), dp(20), dp(14))
                background = rowBg()
                setOnClickListener { d.dismiss(); a.run() }
            }, lp())
        }
    }
    d = sheet(box)
}

/** Sheet with labelled text fields and a primary button; [onOk] gets the values. */
fun Context.form(title: String, fields: List<Triple<String, String, Boolean>>, ok: String = "Save",
                 extra: SheetAction? = null, onOk: (List<String>) -> Unit) {
    lateinit var d: BottomSheetDialog
    val edits = mutableListOf<EditText>()
    val box = vbox {
        setPadding(dp(20), dp(4), dp(20), dp(16))
        addView(text(title, 16f, Pal.TEXT, bold = true), lp().apply { bottomMargin = dp(12) })
        fields.forEach { (label, value, multi) ->
            addView(text(label, 12f, Pal.MUTED), lp().apply { bottomMargin = dp(4) })
            val e = field(label, mono = true).apply {
                setText(value)
                if (multi) {
                    isSingleLine = false; minLines = 3; maxLines = 12; gravity = Gravity.TOP
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
            }
            edits += e
            addView(e, lp().apply { bottomMargin = dp(12) })
        }
        addView(hbox(Gravity.END or Gravity.CENTER_VERTICAL) {
            if (extra != null) {
                addView(text(extra.label, 14f, if (extra.destructive) Pal.ERROR else Pal.MUTED, bold = true).apply {
                    setPadding(dp(14), dp(10), dp(14), dp(10)); background = ripple(null, dp(18).toFloat())
                    setOnClickListener { d.dismiss(); extra.run() }
                })
            }
            addView(spacer())
            addView(text(ok, 14f, Pal.BG, bold = true).apply {
                setPadding(dp(20), dp(10), dp(20), dp(10))
                background = ripple(rounded(Pal.ACCENT, dp(18).toFloat()), dp(18).toFloat())
                setOnClickListener { d.dismiss(); onOk(edits.map { it.text.toString() }) }
            })
        })
    }
    d = sheet(box)
    edits.firstOrNull()?.requestFocus()
    d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
        android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
}

/** A centered empty-state message with an optional action. */
fun Context.emptyState(msg: String, action: String? = null, onAction: (() -> Unit)? = null): View = vbox {
    gravity = Gravity.CENTER
    setPadding(dp(32), dp(24), dp(32), dp(24))
    addView(text(msg, 13f, Pal.FAINT).apply { gravity = Gravity.CENTER })
    if (action != null) addView(text(action, 13f, Pal.ACCENT, bold = true).apply {
        setPadding(dp(14), dp(10), dp(14), dp(10)); background = ripple(null, dp(16).toFloat())
        setOnClickListener { onAction?.invoke() }
    }, lp(WRAP).apply { topMargin = dp(6) })
}

/** Formats a byte count like DevTools (1.2 kB). */
fun bytes(n: Long): String = when {
    n < 0 -> "–"
    n < 1000 -> "$n B"
    n < 1_000_000 -> String.format("%.1f kB", n / 1000.0)
    else -> String.format("%.1f MB", n / 1_000_000.0)
}

fun millis(ms: Double): String = when {
    ms < 0 -> "–"
    ms < 1000 -> "${ms.toInt()} ms"
    else -> String.format("%.2f s", ms / 1000)
}

/** Parses CSS colors we can show as swatches: #rgb, #rrggbb(aa), rgb(a)(). */
fun cssColor(v: String): Int? {
    val s = v.trim()
    try {
        if (s.startsWith("#")) {
            val h = s.substring(1)
            return when (h.length) {
                3 -> Color.parseColor("#" + h.map { "$it$it" }.joinToString(""))
                6 -> Color.parseColor(s)
                8 -> Color.parseColor("#" + h.substring(6) + h.substring(0, 6))
                else -> null
            }
        }
        val m = Regex("^rgba?\\(([^)]*)\\)$").find(s) ?: return null
        val parts = m.groupValues[1].split(Regex("[,/\\s]+")).filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val (r, g, b) = parts.take(3).map { it.removeSuffix("%").toFloat().toInt().coerceIn(0, 255) }
        val a = parts.getOrNull(3)?.let { if (it.endsWith("%")) it.removeSuffix("%").toFloat() / 100 else it.toFloat() } ?: 1f
        return Color.argb((a * 255).toInt().coerceIn(0, 255), r, g, b)
    } catch (e: Exception) { return null }
}
