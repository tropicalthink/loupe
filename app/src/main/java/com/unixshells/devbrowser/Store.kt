package com.unixshells.devbrowser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

data class Entry(val url: String, val title: String, val time: Long = System.currentTimeMillis())

/** Persists history, bookmarks and saved dev servers as small JSON files. */
class Store private constructor(context: Context) {
    companion object {
        private const val HISTORY_LIMIT = 1000
        @Volatile private var instance: Store? = null
        fun get(context: Context): Store = instance ?: synchronized(this) {
            instance ?: Store(context.applicationContext).also { instance = it }
        }
    }

    private val dir = context.filesDir
    private val io = Executors.newSingleThreadExecutor()

    val history = load("history.json").toMutableList()
    val bookmarks = load("bookmarks.json").toMutableList()
    val devServers = load("dev_servers.json").toMutableList()

    fun recordVisit(url: String, title: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        val oldTitle = history.firstOrNull { it.url == url }?.title.orEmpty()
        history.removeAll { it.url == url }
        history.add(0, Entry(url, title.ifBlank { oldTitle }))
        while (history.size > HISTORY_LIMIT) history.removeAt(history.size - 1)
        persist("history.json", history)
    }

    fun clearHistory() {
        history.clear()
        persist("history.json", history)
    }

    fun removeHistory(url: String) {
        history.removeAll { it.url == url }
        persist("history.json", history)
    }

    fun isBookmarked(url: String) = bookmarks.any { it.url == url }

    /** Adds the bookmark, or removes it if present. Returns true when now bookmarked. */
    fun toggleBookmark(url: String, title: String): Boolean {
        val had = bookmarks.removeAll { it.url == url }
        if (!had) bookmarks.add(0, Entry(url, title))
        persist("bookmarks.json", bookmarks)
        return !had
    }

    fun removeBookmark(url: String) {
        bookmarks.removeAll { it.url == url }
        persist("bookmarks.json", bookmarks)
    }

    fun clearBookmarks() {
        bookmarks.clear()
        persist("bookmarks.json", bookmarks)
    }

    fun exportBookmarks(): String = JSONArray(bookmarks.map {
        JSONObject().put("url", it.url).put("title", it.title)
    }).toString(2)

    /** Merges bookmarks from [json] by URL. Returns how many were added. */
    fun importBookmarks(json: String): Int {
        val arr = JSONArray(json)
        var added = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (url.isBlank()) continue
            if (bookmarks.none { it.url == url }) {
                bookmarks.add(Entry(url, o.optString("title")))
                added++
            }
        }
        if (added > 0) persist("bookmarks.json", bookmarks)
        return added
    }

    fun addDevServer(url: String, title: String) {
        devServers.removeAll { it.url == url }
        devServers.add(0, Entry(url, title))
        persist("dev_servers.json", devServers)
    }

    fun removeDevServer(url: String) {
        devServers.removeAll { it.url == url }
        persist("dev_servers.json", devServers)
    }

    /** Bare hostnames of saved dev servers, so typing "ira" resolves to http://ira. */
    fun devServerHosts(): Set<String> = devServers.mapNotNull {
        android.net.Uri.parse(it.url).host?.lowercase()
    }.toSet()

    private fun load(name: String): List<Entry> = try {
        val f = File(dir, name)
        if (!f.exists()) emptyList() else {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Entry(o.getString("url"), o.optString("title"), o.optLong("time"))
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun persist(name: String, list: List<Entry>) {
        val snapshot = list.toList()
        io.execute {
            val arr = JSONArray()
            snapshot.forEach {
                arr.put(JSONObject().put("url", it.url).put("title", it.title).put("time", it.time))
            }
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(arr.toString())
            tmp.renameTo(File(dir, name))
        }
    }
}
