package com.unixshells.devbrowser.inspector.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.unixshells.devbrowser.R
import com.unixshells.devbrowser.inspector.Chrome
import com.unixshells.devbrowser.inspector.InspectorSession
import com.unixshells.devbrowser.inspector.TestPages
import com.unixshells.devbrowser.inspector.jsonOf
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * Draws each native panel, connected to a live headless-Chromium page, into
 * PNGs under build/screens so the UI can be reviewed without a device.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xxhdpi")
class PanelScreenshotTest {
    private val out = File("build/screens").apply { mkdirs() }

    private fun pump(ms: Long) {
        val end = System.currentTimeMillis() + ms
        val looper = shadowOf(Looper.getMainLooper())
        while (System.currentTimeMillis() < end) {
            looper.idleFor(Duration.ofMillis(16))
            Thread.sleep(16)
        }
    }

    private fun waitUntil(ms: Long = 6000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && !cond()) pump(50)
        pump(150)
    }

    private fun shot(view: View, name: String) {
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        FileOutputStream(File(out, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun findText(root: View, match: (String) -> Boolean): View? {
        if (root is TextView && match(root.text.toString())) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) findText(root.getChildAt(i), match)?.let { return it }
        return null
    }

    @Test fun panels() {
        val chrome = Chrome.start(9343, "--ignore-certificate-errors")
        assumeTrue("Chromium not installed", chrome != null)
        val server = TestPages.startServer()
        try {
            val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
            activity.setTheme(R.style.Theme_DevBrowser)
            val main = Handler(Looper.getMainLooper())
            val session = InspectorSession(chrome!!.pageWs) { block -> main.post(block) }
            session.start()
            session.debugger.enable()
            session.send("Page.navigate", jsonOf("url" to "http://127.0.0.1:${server.port}/demo"))
            waitUntil { session.pageUrl.endsWith("/demo") }
            pump(1500)

            val host = object : InspectorHost {
                override fun showPanel(id: String) {}
                override fun openSource(url: String, line: Int) {}
                override fun reloadPage() {}
                override fun openInNewTab(url: String) {}
            }
            val inspector = InspectorView(activity, host)
            // About the size of the DevTools sheet on a phone.
            val frame = FrameLayout(activity).apply { addView(inspector, FrameLayout.LayoutParams(-1, (activity.resources.displayMetrics.density * 560).toInt())) }
            activity.setContentView(frame)
            inspector.bind(session)

            inspector.show("console"); waitUntil { session.console.messages.size >= 5 }; pump(500)
            shot(inspector, "1-console")

            inspector.show("network"); waitUntil { session.network.requests.count { it.finished } >= 4 }; pump(300)
            shot(inspector, "2-network")
            findText(inspector) { it == "users" }?.let { row ->
                (generateSequence(row) { it.parent as? View }.first { it.parent is RecyclerView }).performClick()
                pump(300)
                findText(inspector) { it == "Preview" }?.performClick()
                pump(1200)
                shot(inspector, "3-network-detail")
                inspector.back(); pump(100)
            }

            inspector.show("elements")
            waitUntil { session.dom.rows().size > 3 }
            session.dom.search("#revenue") { ids -> ids.firstOrNull { session.dom.node(it)?.attr("id") == "revenue" }?.let { session.dom.reveal(it) } }
            waitUntil { session.dom.selected?.attr("id") == "revenue" && session.css.rules.isNotEmpty() }
            pump(600)
            shot(inspector, "4-elements")

            inspector.show("sources")
            waitUntil { session.debugger.files.keys.any { it.endsWith("src/app.ts") } }
            val original = session.debugger.files.values.first { it.url.endsWith("src/app.ts") }
            session.debugger.toggleBreakpoint(original, 1)
            pump(400)
            session.send("Runtime.evaluate", jsonOf("expression" to "setTimeout(() => add(2, 3))"))
            waitUntil { session.debugger.paused }
            pump(900)
            shot(inspector, "5-sources-paused")
            session.debugger.resume(); pump(300)

            inspector.show("application"); waitUntil { session.storage.local.size >= 3 }; pump(300)
            shot(inspector, "6-application")
            findText(inspector) { it == "IndexedDB" }?.performClick(); pump(800)
            shot(inspector, "7-application-idb")
            inspector.show("timeline"); waitUntil { session.performance.samples.size >= 4 }; pump(300)
            shot(inspector, "9-performance-monitor")
            findText(inspector) { it == "Page load" }?.performClick()
            waitUntil { session.performance.timings != null }
            shot(inspector, "10-performance-load")
            findText(inspector) { it == "CPU profile" }?.performClick(); pump(200)
            session.performance.startProfile(); pump(200)
            session.send("Runtime.evaluate", jsonOf("expression" to
                "function renderChart(){var x=0;var end=performance.now()+250;while(performance.now()<end){x+=Math.sqrt(x+1)}return x} function onTick(){ return renderChart() } onTick()"))
            pump(700)
            session.performance.stopProfile()
            waitUntil { session.performance.profile != null }
            shot(inspector, "11-performance-profile")

            inspector.show("heap-profiler"); waitUntil { session.memory.totalSize > 0 }
            session.memory.takeSnapshot(); waitUntil(30000) { session.memory.snapshot != null }
            session.send("Runtime.evaluate", jsonOf("expression" to
                "class CartItem { constructor(i){ this.sku = 'sku-' + i; this.qty = i } } window.cart = Array.from({length: 4000}, (_, i) => new CartItem(i)); 1"))
            pump(300)
            session.memory.takeSnapshot(); waitUntil(30000) { session.memory.previous != null && !session.memory.taking }
            findText(inspector) { it == "By growth" }?.performClick(); pump(400)
            shot(inspector, "12-memory")

            inspector.show("audit"); pump(200)
            session.audit.run(); waitUntil(40000) { session.audit.report != null && !session.audit.running }
            shot(inspector, "13-audit")

            val tls = TestPages.startServer(https = true)
            try {
                session.send("Page.navigate", jsonOf("url" to "https://127.0.0.1:" + tls.port + "/demo"))
                waitUntil { session.pageUrl.startsWith("https://") }
                inspector.show("security"); waitUntil { session.security.summary().page?.cert != null }; pump(500)
                shot(inspector, "8-security")
            } finally {
                tls.shutdown()
            }
            // The whole browser chrome: page area, DevTools sheet, bottom bar (layout only).
            val root = activity.layoutInflater.inflate(R.layout.activity_main, null)
            activity.setContentView(root)
            root.findViewById<TextView>(R.id.urlBar).text = "127.0.0.1:3000/dashboard"
            root.findViewById<TextView>(R.id.tabCount).text = "3"
            root.findViewById<TextView>(R.id.consoleBadge).apply { text = "2"; visibility = View.VISIBLE }
            root.findViewById<View>(R.id.browserContainer).setBackgroundColor(0xFFF5F7FB.toInt())
            root.findViewById<View>(R.id.devtoolsPane).apply {
                visibility = View.VISIBLE
                (layoutParams as android.widget.LinearLayout.LayoutParams).apply { weight = 1.2f; height = 0 }
            }
            val chips = root.findViewById<android.widget.LinearLayout>(R.id.panelChips)
            listOf("Elements", "Console", "Network", "Sources", "Application").forEachIndexed { i, l ->
                chips.addView(TextView(activity).apply {
                    text = l; textSize = 13f; setBackgroundResource(R.drawable.chip_bg); isSelected = i == 1
                    setTextColor(if (i == 1) 0xFF5AB0FF.toInt() else 0xFF9AA0A6.toInt())
                    gravity = android.view.Gravity.CENTER; setPadding(30, 0, 30, 0)
                }, android.widget.LinearLayout.LayoutParams(-2, (activity.resources.displayMetrics.density * 28).toInt()))
            }
            (inspector.parent as? ViewGroup)?.removeView(inspector)
            root.findViewById<FrameLayout>(R.id.inspectorHost).addView(inspector, FrameLayout.LayoutParams(-1, -1))
            inspector.show("console")
            pump(800)
            shot(root, "0-browser")
            session.close()
        } finally {
            chrome?.stop()
            server.shutdown()
        }
    }
}
