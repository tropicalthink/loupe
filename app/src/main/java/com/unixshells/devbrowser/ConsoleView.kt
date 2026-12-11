package com.unixshells.devbrowser

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.ConsoleMessage
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

data class ConsoleEntry(val level: ConsoleMessage.MessageLevel, val text: String, val source: String)

/** A quick console for when the DevTools pane is closed: recent messages plus a JS prompt. */
class ConsoleView(
    private val activity: Activity,
    private val tab: Tab,
    private val webView: WebView,
    private val onCleared: () -> Unit,
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    fun show() {
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        val scroll = ScrollView(activity).apply { addView(list) }
        tab.console.toList().forEach { addLine(list, it) }
        if (tab.console.isEmpty()) addLine(list, ConsoleEntry(ConsoleMessage.MessageLevel.LOG, "No messages", ""))

        val prompt = EditText(activity).apply {
            hint = "> JavaScript"
            typeface = Typeface.MONOSPACE
            textSize = 13f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ ->
                val code = text.toString()
                if (code.isNotBlank()) {
                    addLine(list, ConsoleEntry(ConsoleMessage.MessageLevel.DEBUG, "> $code", ""))
                    webView.evaluateJavascript(
                        "(function(){try{var r=(0,eval)(" + org.json.JSONObject.quote(code) + ");" +
                            "return typeof r==='object'?JSON.stringify(r,null,1):String(r)}" +
                            "catch(e){return 'Uncaught '+e}})()"
                    ) { result ->
                        val out = try { org.json.JSONTokener(result).nextValue().toString() } catch (e: Exception) { result }
                        addLine(list, ConsoleEntry(ConsoleMessage.MessageLevel.LOG, "< $out", ""))
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                    setText("")
                }
                true
            }
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)))
            addView(prompt)
        }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        AlertDialog.Builder(activity)
            .setTitle("Console")
            .setView(root)
            .setPositiveButton("Close", null)
            .setNeutralButton("Clear") { _, _ -> tab.console.clear(); onCleared() }
            .setNegativeButton("Copy") { _, _ ->
                val text = tab.console.joinToString("\n") { "[${it.level}] ${it.text} ${it.source}" }
                (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("console", text))
            }
            .show()
    }

    private fun addLine(list: LinearLayout, e: ConsoleEntry) {
        list.addView(TextView(activity).apply {
            text = if (e.source.isNotEmpty()) "${e.text}\n  ${e.source}" else e.text
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
            setPadding(0, dp(3), 0, dp(3))
            gravity = Gravity.START
            setTextColor(when (e.level) {
                ConsoleMessage.MessageLevel.ERROR -> Color.parseColor("#FF6B6B")
                ConsoleMessage.MessageLevel.WARNING -> Color.parseColor("#FFB547")
                ConsoleMessage.MessageLevel.DEBUG -> Color.parseColor("#5AB0FF")
                else -> Color.parseColor("#9AA0A6")
            })
        })
    }
}
