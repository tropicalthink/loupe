package com.unixshells.devbrowser.ext

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Installed extensions under [root], their on/off state, and the rules they contribute. */
class ExtensionRegistry(private val root: File) {
    class Installed(val pkg: ExtensionPackage, var enabled: Boolean, var enabledRulesets: Set<String>) {
        val id get() = pkg.id
    }

    private val stateFile = File(root, "state.json")
    private val items = LinkedHashMap<String, Installed>()

    val installed: List<Installed> @Synchronized get() = items.values.toList()

    @Synchronized fun get(id: String) = items[id]

    @Synchronized fun load() {
        items.clear()
        val state = try { JSONObject(stateFile.readText()) } catch (e: Exception) { JSONObject() }
        root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.lastModified() }?.forEach { dir ->
            val pkg = try { ExtensionPackage(dir) } catch (e: Exception) { return@forEach }
            val s = state.optJSONObject(pkg.id)
            val rulesets = s?.optJSONArray("rulesets")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }
                ?: pkg.rulesets.filter { it.third }.map { it.first }.toSet()
            items[pkg.id] = Installed(pkg, s?.optBoolean("enabled", true) ?: true, rulesets)
        }
    }

    @Synchronized private fun save() {
        val o = JSONObject()
        items.values.forEach { o.put(it.id, JSONObject().put("enabled", it.enabled).put("rulesets", JSONArray(it.enabledRulesets.toList()))) }
        root.mkdirs()
        stateFile.writeText(o.toString())
    }

    /** Installs (or updates) an extension from .zip or .crx bytes. */
    @Synchronized fun install(bytes: ByteArray): Installed {
        val zip = ExtensionPackage.crxToZip(bytes)
        val tmp = File(root, ".incoming-${System.nanoTime()}")
        try {
            val dir = ExtensionPackage.unzip(zip, tmp)
            // Keep Chrome's id for store packages: record the signing key the way unpacked extensions do.
            ExtensionPackage.crxPublicKey(bytes)?.let { key ->
                val mf = java.io.File(dir, "manifest.json")
                val json = org.json.JSONObject(mf.readText().trimStart(65279.toChar()))
                if (!json.has("key")) mf.writeText(json.put("key", java.util.Base64.getEncoder().encodeToString(key)).toString())
            }
            val pkg = ExtensionPackage(dir)
            val dest = File(root, pkg.id)
            val previous = items[pkg.id]
            dest.deleteRecursively()
            if (!dir.renameTo(dest)) throw IllegalStateException("Couldn't move the extension into place")
            val installed = Installed(ExtensionPackage(dest), previous?.enabled ?: true,
                previous?.enabledRulesets ?: pkg.rulesets.filter { it.third }.map { it.first }.toSet())
            items[pkg.id] = installed
            save()
            return installed
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Synchronized fun uninstall(id: String) {
        items.remove(id)?.pkg?.dir?.deleteRecursively()
        save()
    }

    @Synchronized fun setEnabled(id: String, enabled: Boolean) { items[id]?.enabled = enabled; save() }

    @Synchronized fun setRulesets(id: String, rulesets: Set<String>) { items[id]?.enabledRulesets = rulesets; save() }

    /** Parses the enabled rulesets of enabled extensions into a fresh engine. */
    fun buildEngine(extra: List<DnrRule> = emptyList()): DnrEngine {
        val rules = ArrayList<DnrRule>(extra)
        for (ext in installed.filter { it.enabled }) {
            for ((rid, path, _) in ext.pkg.rulesets) {
                if (rid !in ext.enabledRulesets) continue
                val f = ext.pkg.file(path) ?: continue
                try { rules += DnrEngine.parseRules(f.readText(), ext.id, rid) } catch (e: Exception) { }
            }
        }
        return DnrEngine(rules)
    }
}
