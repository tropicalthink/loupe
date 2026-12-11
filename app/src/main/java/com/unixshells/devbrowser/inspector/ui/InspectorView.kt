package com.unixshells.devbrowser.inspector.ui

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.ui.Pal
import com.unixshells.devbrowser.ui.emptyState

/** Hosts the native panels and points them at the active tab's session. */
class InspectorView(context: Context, private val host: InspectorHost) : FrameLayout(context) {
    companion object { val PANELS = listOf("elements", "console", "network", "sources", "application", "timeline", "heap-profiler", "security", "audit") }

    private val panels = LinkedHashMap<String, Panel>()
    var current: String = "elements"
        private set
    private var session: InspectorSession? = null
    private val connecting = context.emptyState("Connecting to the page…")

    init {
        setBackgroundColor(Pal.BG)
        addView(connecting, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun panel(id: String): Panel = panels.getOrPut(id) {
        val p = when (id) {
            "elements" -> ElementsPanel(context, host)
            "console" -> ConsolePanel(context, host)
            "network" -> NetworkPanel(context, host)
            "sources" -> SourcesPanel(context, host)
            "security" -> SecurityPanel(context, host)
            "timeline" -> PerformancePanel(context, host)
            "heap-profiler" -> MemoryPanel(context, host)
            "audit" -> AuditPanel(context, host)
            else -> ApplicationPanel(context, host)
        }
        p.bind(session)
        p.view.visibility = View.GONE
        addView(p.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        p
    }

    fun show(id: String) {
        current = id
        panels.forEach { (pid, p) -> if (pid != id) { p.hide(); p.view.visibility = View.GONE } }
        val p = panel(id)
        p.view.visibility = View.VISIBLE
        if (isShown || visibility == VISIBLE) p.show()
        connecting.visibility = if (session == null) View.VISIBLE else View.GONE
        connecting.bringToFront()
    }

    /** Panels stop listening while the inspector is hidden. */
    fun setActive(active: Boolean) {
        val p = panels[current] ?: return
        if (active) p.show() else p.hide()
    }

    fun bind(s: InspectorSession?) {
        session = s
        panels.values.forEach { it.bind(s) }
        connecting.visibility = if (s == null) View.VISIBLE else View.GONE
    }

    fun sources(): SourcesPanel = panel("sources") as SourcesPanel

    fun back(): Boolean = panels[current]?.back() == true
}
