package com.unixshells.devbrowser.ext

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** One chrome.storage area. Values are JSON; [file] makes it persistent. */
class ExtStorage(private val file: File?) {
    private var data: JSONObject = file?.takeIf { it.isFile }?.let { f -> try { JSONObject(f.readText()) } catch (e: Exception) { null } } ?: JSONObject()
    private var dirty = false

    fun get(keys: Any?): JSONObject {
        val out = JSONObject()
        when (keys) {
            null, JSONObject.NULL -> data.keys().forEach { out.put(it, data.get(it)) }
            is String -> if (data.has(keys)) out.put(keys, data.get(keys))
            is JSONArray -> for (i in 0 until keys.length()) { val k = keys.optString(i); if (data.has(k)) out.put(k, data.get(k)) }
            is JSONObject -> keys.keys().forEach { k -> out.put(k, if (data.has(k)) data.get(k) else keys.get(k)) }
        }
        return out
    }

    fun keys(): JSONArray = JSONArray(data.keys().asSequence().toList())

    fun bytesInUse(keys: Any?): Int = get(keys).toString().length

    /** Applies [items]; returns the chrome.storage change record, or null when nothing changed. */
    fun set(items: JSONObject): JSONObject? {
        val changes = JSONObject()
        items.keys().forEach { k ->
            val nv = items.get(k)
            val old = data.opt(k)
            if (old != null && old.toString() == nv.toString()) return@forEach
            val c = JSONObject().put("newValue", nv)
            if (old != null) c.put("oldValue", old)
            changes.put(k, c)
            data.put(k, nv)
        }
        return finish(changes)
    }

    fun remove(keys: Any?): JSONObject? {
        val list = when (keys) { is String -> listOf(keys); is JSONArray -> (0 until keys.length()).map { keys.optString(it) }; else -> emptyList() }
        val changes = JSONObject()
        for (k in list) data.opt(k)?.let { changes.put(k, JSONObject().put("oldValue", it)); data.remove(k) }
        return finish(changes)
    }

    fun clear(): JSONObject? {
        val changes = JSONObject()
        data.keys().forEach { changes.put(it, JSONObject().put("oldValue", data.get(it))) }
        data = JSONObject()
        return finish(changes)
    }

    private fun finish(changes: JSONObject): JSONObject? {
        if (changes.length() == 0) return null
        if (file != null) dirty = true
        return changes
    }

    /** Writes pending changes off the calling thread. */
    fun flush() {
        if (!dirty || file == null) return
        dirty = false
        val text = data.toString()
        io.execute {
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(file)
        }
    }

    companion object {
        val io = Executors.newSingleThreadExecutor { r -> Thread(r, "loupe-ext-io").apply { isDaemon = true } }
    }
}
