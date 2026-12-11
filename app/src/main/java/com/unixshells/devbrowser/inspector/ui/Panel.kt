package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.Signal
import com.unixshells.devbrowser.ui.Pal

/** What panels can ask of the app around them. */
interface InspectorHost {
    fun showPanel(id: String)
    fun openSource(url: String, line: Int)
    fun reloadPage()
    fun openInNewTab(url: String)
}

/** A native DevTools panel bound to the active tab's [InspectorSession]. */
abstract class Panel(val ctx: Context, val host: InspectorHost) {
    abstract val view: View
    var session: InspectorSession? = null
        private set
    var visible = false
        private set
    private val subs = mutableListOf<Pair<Signal, () -> Unit>>()

    fun bind(s: InspectorSession?) {
        if (s === session) return
        if (visible) detach()
        session = s
        onBind()
        if (visible) attach()
    }

    fun show() { if (!visible) { visible = true; attach() } }
    fun hide() { if (visible) { detach(); visible = false } }

    private fun attach() { session?.let { onAttach(it) }; render() }
    private fun detach() {
        subs.forEach { (sig, l) -> sig.remove(l) }
        subs.clear()
        session?.let { onDetach(it) }
    }

    protected fun listen(signal: Signal, l: () -> Unit) { signal.add(l); subs += signal to l }

    /** Called when the session changes (also to null); reset per-page state here. */
    protected open fun onBind() {}
    protected open fun onAttach(s: InspectorSession) {}
    protected open fun onDetach(s: InspectorSession) {}
    abstract fun render()
    /** Back gesture inside the panel (e.g. leaving a detail view). True if handled. */
    open fun back(): Boolean = false
}

/** Hairline separators between list rows. */
fun RecyclerView.hairlines(inset: Int = 0) {
    val paint = Paint().apply { color = Pal.BORDER }
    addItemDecoration(object : RecyclerView.ItemDecoration() {
        override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            for (i in 0 until parent.childCount) {
                val v = parent.getChildAt(i)
                val y = v.bottom.toFloat() - 1 + v.translationY
                c.drawRect(inset.toFloat(), y, parent.width.toFloat(), y + 1, paint)
            }
        }
    })
}

fun RecyclerView.atBottom() = !canScrollVertically(1)
