package com.unixshells.devbrowser

import android.app.Activity
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup

/** Bottom sheet with one-tap device, media, network and CPU presets plus request rules. */
class DevControlsSheet(
    private val activity: Activity,
    private val session: DevSession,
    private val onChanged: () -> Unit,
    private val isDesktopMode: () -> Boolean,
    private val onDesktopToggle: () -> Unit,
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val dialog = BottomSheetDialog(
        activity, com.google.android.material.R.style.Theme_MaterialComponents_BottomSheetDialog
    )
    private val ctx = dialog.context

    fun show() {
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
            setBackgroundColor(Color.parseColor("#17191E"))
        }
        render(col)
        dialog.setContentView(ScrollView(ctx).apply { addView(col) })
        dialog.behavior.peekHeight = (activity.resources.displayMetrics.heightPixels * 0.6).toInt()
        dialog.show()
    }

    private fun render(col: LinearLayout) {
        col.removeAllViews()
        val s = session.state

        header(col, "Device")
        chips(col, listOf("" to "Native") + DevSession.DEVICES.map {
            it.key to "${it.label} ${it.width}×${it.height}"
        }, s.device) { v -> change(col) { it.device = v } }

        header(col, "Color scheme")
        chips(col, listOf("" to "System", "dark" to "Dark", "light" to "Light"), s.colorScheme) { v ->
            change(col) { it.colorScheme = v }
        }

        header(col, "Network")
        chips(col, listOf("" to "No throttling") + DevSession.NETWORKS.map { it.key to it.label }, s.network) { v ->
            change(col) { it.network = v }
        }

        header(col, "CPU")
        chips(col, listOf("1" to "No throttling", "4" to "4× slower", "6" to "6× slower"), s.cpu.toString()) { v ->
            change(col) { it.cpu = v.toInt() }
        }

        header(col, "Options")
        toggles(col, listOf(
            Triple("Disable cache", s.cacheDisabled) { on: Boolean -> change(col) { it.cacheDisabled = on } },
            Triple("Reduced motion", s.reducedMotion) { on: Boolean -> change(col) { it.reducedMotion = on } },
            Triple("Desktop user agent", isDesktopMode()) { _: Boolean -> onDesktopToggle(); render(col) },
        ))

        header(col, "Requests")
        button(col, "Blocked URLs (${s.blocked.size})") {
            editLines("Blocked URLs", "One pattern per line, * is a wildcard\ne.g. *google-analytics.com*",
                s.blocked.joinToString("\n")) { text ->
                change(col) { it.blocked = text.lines().map { l -> l.trim() }.filter { l -> l.isNotEmpty() } }
            }
        }
        button(col, "Extra headers (${s.headers.size})") {
            editLines("Extra request headers", "One per line\nAuthorization: Bearer abc",
                s.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }) { text ->
                change(col) {
                    it.headers = text.lines().mapNotNull { l ->
                        val i = l.indexOf(':')
                        if (i <= 0) null else l.substring(0, i).trim() to l.substring(i + 1).trim()
                    }.toMap()
                }
            }
        }
        button(col, "Overrides (${s.rules.size})") {
            editLines("Request overrides",
                "One rule per line, * is a wildcard\n" +
                    "pattern -> URL   (redirect, e.g. *app.min.js -> http://ira:3000/app.js)\n" +
                    "pattern => body  (respond with this text/JSON)",
                s.rules.joinToString("\n") {
                    if (it.redirectTo != null) "${it.pattern} -> ${it.redirectTo}" else "${it.pattern} => ${it.body}"
                }) { text ->
                change(col) { it.rules = parseRules(text) }
            }
        }

        if (s.isActive) {
            button(col, "Reset everything") { change(col) { st ->
                st.device = ""; st.colorScheme = ""; st.reducedMotion = false; st.network = ""
                st.cpu = 1; st.cacheDisabled = false; st.blocked = emptyList()
                st.headers = emptyMap(); st.rules = emptyList()
            } }
        }
    }

    private fun parseRules(text: String): List<OverrideRule> = text.lines().mapNotNull { line ->
        val l = line.trim()
        val body = l.indexOf("=>")
        val redirect = l.indexOf("->")
        when {
            body > 0 && (redirect < 0 || body < redirect) ->
                OverrideRule(l.substring(0, body).trim(), null, l.substring(body + 2).trim())
            redirect > 0 -> OverrideRule(l.substring(0, redirect).trim(), l.substring(redirect + 2).trim(), null)
            else -> null
        }
    }.filter { it.pattern.isNotEmpty() }

    private fun change(col: LinearLayout, block: (DevState) -> Unit) {
        session.update(block)
        onChanged()
        render(col)
    }

    private fun header(col: LinearLayout, text: String) {
        col.addView(TextView(ctx).apply {
            this.text = text
            textSize = 12f
            setTextColor(Color.parseColor("#5AB0FF"))
            setPadding(0, dp(12), 0, dp(4))
        })
    }

    private fun chips(col: LinearLayout, options: List<Pair<String, String>>, selected: String,
                      onPick: (String) -> Unit) {
        val group = ChipGroup(ctx).apply { isSingleSelection = true }
        options.forEach { (value, label) ->
            group.addView(Chip(ctx).apply {
                text = label
                isCheckable = true
                isChecked = value == selected
                setOnClickListener { if (value != selected) onPick(value) else isChecked = true }
            })
        }
        col.addView(group)
    }

    private fun toggles(col: LinearLayout, items: List<Triple<String, Boolean, (Boolean) -> Unit>>) {
        val group = ChipGroup(ctx)
        items.forEach { (label, on, set) ->
            group.addView(Chip(ctx).apply {
                text = label
                isCheckable = true
                isChecked = on
                setOnClickListener { set(isChecked) }
            })
        }
        col.addView(group)
    }

    private fun button(col: LinearLayout, text: String, onClick: () -> Unit) {
        col.addView(Button(ctx).apply {
            this.text = text
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setOnClickListener { onClick() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun editLines(title: String, hint: String, value: String, onSave: (String) -> Unit) {
        val input = EditText(activity).apply {
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            gravity = Gravity.TOP
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
        }
        val help = TextView(activity).apply {
            text = hint
            textSize = 11f
            setTextColor(Color.parseColor("#8A9099"))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(help)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Save") { _, _ -> onSave(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
