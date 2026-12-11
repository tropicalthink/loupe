package com.unixshells.devbrowser

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.unixshells.devbrowser.ext.ExtensionRegistry
import com.unixshells.devbrowser.ext.Extensions
import com.unixshells.devbrowser.ui.*

/** Installed extensions, the recommended blocker, and ways to add more. */
class ExtensionsSheet(
    private val ctx: Activity,
    private val ext: Extensions,
    private val currentUrl: String,
    private val tabId: Int,
    private val pickFile: () -> Unit,
) {
    private lateinit var dialog: BottomSheetDialog
    private val list = ctx.vbox()
    private var busy: String? = null

    fun show() {
        val box = ctx.vbox {
            setPadding(0, 0, 0, dp(16))
            addView(ctx.hbox {
                setPadding(dp(20), 0, dp(12), dp(6))
                addView(ctx.text("Extensions", 17f, Pal.TEXT, bold = true), lp(0, WRAP, 1f))
                if (ext.supported) addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_add); tint(Pal.BG); scaleType = ImageView.ScaleType.CENTER
                    background = ripple(rounded(Pal.ACCENT, dp(20).toFloat()), dp(20).toFloat())
                    contentDescription = "Add an extension"
                    setOnClickListener { addMenu() }
                }, lp(dp(40), dp(40)))
            })
            addView(list)
        }
        render()
        dialog = ctx.sheet(ScrollView(ctx).apply { addView(box) })
    }

    private fun render() {
        list.removeAllViews()
        if (!ext.supported) {
            list.addView(ctx.emptyState("Extensions need a newer Android System WebView. Update it from the Play Store, then reopen Loupe."))
            return
        }
        val installed = ext.host.installed()
        val ids = installed.map { it.id }.toSet()
        busy?.let { list.addView(card(it, "Downloading and unpacking…", null, null)) }
        val storeId = if (ext.isStorePage(currentUrl)) ext.storeId(currentUrl) else null
        if (storeId != null && storeId !in ids && busy == null) {
            list.addView(card("Add this extension", "Install the extension on this Chrome Web Store page", "Add") { install(storeId, "this extension") })
        }
        if (Extensions.UBO_LITE !in ids && busy == null) {
            list.addView(card("uBlock Origin Lite", "Adds cosmetic filtering on top of Loupe's built-in ad blocking.", "Install") {
                install(Extensions.UBO_LITE, "uBlock Origin Lite")
            })
        }
        if (installed.isEmpty()) {
            list.addView(ctx.text("Loupe runs Chrome extensions: content blockers, page tweaks, dark modes, translators and more. " +
                "Open an extension's page on the Chrome Web Store and use Add from the menu, or tap +.", 13f, Pal.FAINT).apply {
                setPadding(dp(20), dp(12), dp(20), dp(8))
            })
            return
        }
        list.addView(ctx.text("INSTALLED", 11f, Pal.FAINT, bold = true).apply { setPadding(dp(20), dp(14), dp(20), dp(6)) })
        val actions = ext.host.actions(tabId).associateBy { it.extId }
        installed.forEach { inst -> list.addView(row(inst, actions[inst.id]?.badge.orEmpty())) }
        list.addView(ctx.text("Loupe emulates the Chrome extension APIs. Content blockers and extensions that change pages work best; " +
            "ones that need Chrome's internals may not.", 12f, Pal.FAINT).apply { setPadding(dp(20), dp(14), dp(20), 0) })
    }

    private fun card(title: String, sub: String, button: String?, run: (() -> Unit)?): View = ctx.hbox {
        setPadding(dp(16), dp(14), dp(14), dp(14))
        background = rounded(Pal.SURFACE2, dp(16).toFloat())
        addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_extension); tint(Pal.ACCENT) }, lp(dp(26), dp(26)))
        addView(ctx.vbox {
            addView(ctx.text(title, 15f, Pal.TEXT, bold = true))
            addView(ctx.text(sub, 12.5f, Pal.MUTED).apply { setPadding(0, dp(2), 0, 0) })
        }, lp(0, WRAP, 1f).apply { marginStart = dp(14); marginEnd = dp(10) })
        if (button != null && run != null) addView(ctx.text(button, 13.5f, Pal.BG, bold = true).apply {
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = ripple(rounded(Pal.ACCENT, dp(18).toFloat()), dp(18).toFloat())
            setOnClickListener { run() }
        })
        layoutParams = lp().apply { setMargins(dp(14), dp(6), dp(14), dp(6)) }
    }

    private fun row(inst: ExtensionRegistry.Installed, badge: String): View = ctx.hbox {
        setPadding(dp(20), dp(12), dp(16), dp(12))
        background = rowBg()
        alpha = if (inst.enabled) 1f else 0.55f
        addView(ImageView(ctx).also { ext.setIcon(it, inst.pkg.iconFile()) }, lp(dp(30), dp(30)))
        addView(ctx.vbox {
            addView(ctx.text(inst.pkg.name, 15f, Pal.TEXT, lines = 1))
            val meta = listOfNotNull("v" + inst.pkg.version, badge.takeIf { it.isNotEmpty() && inst.enabled }?.let { "$it on this page" })
            addView(ctx.text(meta.joinToString("  ·  "), 12f, Pal.FAINT, lines = 1).apply { setPadding(0, dp(2), 0, 0) })
        }, lp(0, WRAP, 1f).apply { marginStart = dp(16) })
        addView(ctx.text(if (inst.enabled) "On" else "Off", 12f, if (inst.enabled) Pal.ACCENT else Pal.FAINT, bold = true).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = ripple(rounded(if (inst.enabled) Pal.ACCENT_BG else Pal.SURFACE2, dp(14).toFloat()), dp(14).toFloat())
            setOnClickListener { ext.host.setEnabled(inst.id, !inst.enabled); render() }
        })
        setOnClickListener {
            val items = mutableListOf<SheetAction>()
            if (inst.enabled && ext.host.popupUrl(inst.id) != null) items += SheetAction("Open") { dialog.dismiss(); ext.openAction(inst.id, tabId) }
            if (inst.enabled) ext.host.optionsUrl(inst.id)?.let { url -> items += SheetAction("Settings") { dialog.dismiss(); ext.openPage(inst.id, url) } }
            items += SheetAction(if (inst.enabled) "Turn off" else "Turn on") { ext.host.setEnabled(inst.id, !inst.enabled); render() }
            items += SheetAction("Remove", destructive = true) {
                ctx.actions("Remove " + inst.pkg.name + "? Its settings are deleted too.", listOf(SheetAction("Remove", destructive = true) {
                    ext.host.uninstall(inst.id); render()
                }))
            }
            ctx.actions(inst.pkg.name, items)
        }
    }

    private fun addMenu() {
        ctx.actions("Add an extension", listOf(
            SheetAction("From the Chrome Web Store") {
                ctx.form("Chrome Web Store", listOf(Triple("Extension page link or ID", "", false)), ok = "Add") { v ->
                    val id = ext.storeId(v[0])
                    if (id == null) ctx.toast("That isn't a Chrome Web Store link") else install(id, "the extension")
                }
            },
            SheetAction("Browse the Chrome Web Store") { dialog.dismiss(); browse() },
            SheetAction("From a file (.crx or .zip)") { dialog.dismiss(); pickFile() },
        ))
    }

    var browse: () -> Unit = {}

    private fun install(id: String, label: String) {
        if (busy != null) return
        busy = "Installing " + label
        render()
        ext.installFromStore(id) { inst, err ->
            busy = null
            if (inst == null) ctx.toast("Couldn't install: " + (err ?: "unknown error"))
            else ctx.toast("Added " + inst.pkg.name)
            if (dialog.isShowing) render()
        }
    }
}
