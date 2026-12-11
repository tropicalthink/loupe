package com.unixshells.devbrowser.inspector

import org.json.JSONArray
import org.json.JSONObject

data class Cookie(val name: String, val value: String, val domain: String, val path: String, val expires: Double,
                  val size: Int, val httpOnly: Boolean, val secure: Boolean, val session: Boolean, val sameSite: String)
data class IdbStore(val name: String, val keyPath: String, val autoIncrement: Boolean)
data class IdbDatabase(val name: String, val version: Double, val stores: List<IdbStore>)
data class CacheInfo(val id: String, val name: String)
data class CacheEntry(val url: String, val method: String, val status: Int, val type: String)
data class Worker(val registrationId: String, val scope: String, var scriptUrl: String = "", var status: String = "",
                  var running: String = "")

/** Web storage, cookies, IndexedDB, Cache Storage and service workers for the page's origin. */
class StorageModel(private val session: InspectorSession) {
    var local: List<Pair<String, String>> = emptyList(); private set
    var sessionItems: List<Pair<String, String>> = emptyList(); private set
    var cookies: List<Cookie> = emptyList(); private set
    var databases: List<IdbDatabase> = emptyList(); private set
    var caches: List<CacheInfo> = emptyList(); private set
    val workers = LinkedHashMap<String, Worker>()
    val changed = Signal()
    private var enabled = false
    private var storageKey: String? = null

    val origin: String get() = try {
        val u = java.net.URI(session.pageUrl)
        "${u.scheme}://${u.authority}"
    } catch (e: Exception) { "" }

    fun enable() {
        if (enabled) { load(); return }
        enabled = true
        session.send("DOMStorage.enable")
        session.send("IndexedDB.enable")
        session.send("ServiceWorker.enable")
        load()
    }

    fun onNavigated() { storageKey = null; if (enabled) load() }

    fun onEvent(method: String, p: JSONObject) {
        when (method) {
            "DOMStorage.domStorageItemAdded", "DOMStorage.domStorageItemRemoved", "DOMStorage.domStorageItemUpdated",
            "DOMStorage.domStorageItemsCleared" -> loadWebStorage()
            "ServiceWorker.workerRegistrationUpdated" -> {
                p.arr("registrations").objects().forEach { r ->
                    val id = r.optString("registrationId")
                    if (r.optBoolean("isDeleted")) workers.remove(id)
                    else workers.getOrPut(id) { Worker(id, r.optString("scopeURL")) }
                }
                changed.emit()
            }
            "ServiceWorker.workerVersionUpdated" -> {
                p.arr("versions").objects().forEach { v ->
                    workers[v.optString("registrationId")]?.apply {
                        scriptUrl = v.optString("scriptURL"); status = v.optString("status"); running = v.optString("runningStatus")
                    }
                }
                changed.emit()
            }
        }
    }

    private fun withKey(cb: (JSONObject) -> Unit) {
        val k = storageKey
        if (k != null) return cb(jsonOf("storageKey" to k))
        val frame = session.mainFrameId
        if (frame == null) return cb(jsonOf("securityOrigin" to origin))
        session.send("Storage.getStorageKeyForFrame", jsonOf("frameId" to frame)) { r ->
            storageKey = r.result().str("storageKey")
            cb(if (storageKey != null) jsonOf("storageKey" to storageKey) else jsonOf("securityOrigin" to origin))
        }
    }

    fun load() {
        loadWebStorage()
        loadCookies()
        loadDatabases()
        loadCaches()
    }

    private fun storageId(local: Boolean, cb: (JSONObject) -> Unit) = withKey { k ->
        val id = jsonOf("isLocalStorage" to local, "securityOrigin" to origin)
        k.str("storageKey")?.let { id.put("storageKey", it) }
        cb(id)
    }

    private fun loadWebStorage() {
        for (isLocal in listOf(true, false)) storageId(isLocal) { id ->
            session.send("DOMStorage.getDOMStorageItems", jsonOf("storageId" to id)) { r ->
                val items = r.result().arr("entries").let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONArray(it) }.map { it.optString(0) to it.optString(1) }
                }.sortedBy { it.first }
                if (isLocal) local = items else sessionItems = items
                changed.emit()
            }
        }
    }

    fun setItem(isLocal: Boolean, key: String, value: String) = storageId(isLocal) { id ->
        session.send("DOMStorage.setDOMStorageItem", jsonOf("storageId" to id, "key" to key, "value" to value)) { loadWebStorage() }
    }

    fun removeItem(isLocal: Boolean, key: String) = storageId(isLocal) { id ->
        session.send("DOMStorage.removeDOMStorageItem", jsonOf("storageId" to id, "key" to key)) { loadWebStorage() }
    }

    fun clearItems(isLocal: Boolean) = storageId(isLocal) { id ->
        session.send("DOMStorage.clear", jsonOf("storageId" to id)) { loadWebStorage() }
    }

    fun loadCookies() {
        session.send("Network.getCookies", jsonOf("urls" to JSONArray().put(session.pageUrl))) { r ->
            cookies = r.result().arr("cookies").objects().map {
                Cookie(it.optString("name"), it.optString("value"), it.optString("domain"), it.optString("path"),
                    it.optDouble("expires"), it.optInt("size"), it.optBoolean("httpOnly"), it.optBoolean("secure"),
                    it.optBoolean("session"), it.optString("sameSite"))
            }.sortedBy { it.name }
            changed.emit()
        }
    }

    fun setCookie(c: Cookie) {
        val p = jsonOf("name" to c.name, "value" to c.value, "url" to session.pageUrl, "path" to c.path.ifEmpty { "/" },
            "secure" to c.secure, "httpOnly" to c.httpOnly)
        if (c.domain.isNotEmpty()) p.put("domain", c.domain)
        if (!c.session && c.expires > 0) p.put("expires", c.expires)
        if (c.sameSite.isNotEmpty()) p.put("sameSite", c.sameSite)
        session.send("Network.setCookie", p) { loadCookies() }
    }

    fun deleteCookie(c: Cookie) =
        session.send("Network.deleteCookies", jsonOf("name" to c.name, "domain" to c.domain, "path" to c.path)) { loadCookies() }

    fun clearCookies() { cookies.forEach { deleteCookie(it) } }

    fun loadDatabases() = withKey { k ->
        session.send("IndexedDB.requestDatabaseNames", k) { r ->
            val names = r.result().arr("databaseNames").strings()
            if (names.isEmpty()) { databases = emptyList(); changed.emit() }
            val found = mutableListOf<IdbDatabase>()
            names.forEach { name ->
                val q = JSONObject(k.toString()).put("databaseName", name)
                session.send("IndexedDB.requestDatabase", q) { d ->
                    d.result().obj("databaseWithObjectStores")?.let { db ->
                        found += IdbDatabase(db.optString("name"), db.optDouble("version"),
                            db.arr("objectStores").objects().map { s ->
                                IdbStore(s.optString("name"), s.obj("keyPath")?.let { kp ->
                                    kp.str("string") ?: kp.optJSONArray("array")?.strings()?.joinToString(", ") ?: ""
                                } ?: "", s.optBoolean("autoIncrement"))
                            })
                    }
                    databases = found.sortedBy { it.name }
                    changed.emit()
                }
            }
        }
    }

    /** One page of an object store: (key, value) pairs and whether more remain. */
    fun idbData(db: IdbDatabase, store: IdbStore, skip: Int, cb: (List<Pair<RemoteObj, RemoteObj>>, Boolean) -> Unit) = withKey { k ->
        val q = JSONObject(k.toString()).put("databaseName", db.name).put("objectStoreName", store.name)
            .put("skipCount", skip).put("pageSize", 50)
        session.send("IndexedDB.requestData", q) { r ->
            val res = r.result()
            cb(res.arr("objectStoreDataEntries").objects().map {
                RemoteObj.parse(it.obj("primaryKey") ?: it.obj("key")) to RemoteObj.parse(it.obj("value"))
            }, res.optBoolean("hasMore"))
        }
    }

    fun clearStore(db: IdbDatabase, store: IdbStore) = withKey { k ->
        session.send("IndexedDB.clearObjectStore", JSONObject(k.toString()).put("databaseName", db.name)
            .put("objectStoreName", store.name)) { changed.emit() }
    }

    fun deleteDatabase(db: IdbDatabase) = withKey { k ->
        session.send("IndexedDB.deleteDatabase", JSONObject(k.toString()).put("databaseName", db.name)) { loadDatabases() }
    }

    fun loadCaches() = withKey { k ->
        session.send("CacheStorage.requestCacheNames", k) { r ->
            caches = r.result().arr("caches").objects().map { CacheInfo(it.optString("cacheId"), it.optString("cacheName")) }
            changed.emit()
        }
    }

    fun cacheEntries(c: CacheInfo, cb: (List<CacheEntry>) -> Unit) {
        session.send("CacheStorage.requestEntries", jsonOf("cacheId" to c.id, "skipCount" to 0, "pageSize" to 200)) { r ->
            cb(r.result().arr("cacheDataEntries").objects().map {
                CacheEntry(it.optString("requestURL"), it.optString("requestMethod"), it.optInt("responseStatus"),
                    it.optString("responseType"))
            })
        }
    }

    fun deleteCache(c: CacheInfo) = session.send("CacheStorage.deleteCache", jsonOf("cacheId" to c.id)) { loadCaches() }

    fun unregisterWorker(w: Worker) = session.send("ServiceWorker.unregister", jsonOf("scopeURL" to w.scope))
    fun updateWorker(w: Worker) = session.send("ServiceWorker.updateRegistration", jsonOf("scopeURL" to w.scope))

    /** Clears everything the origin stores: cookies, storage, IndexedDB, caches, service workers. */
    fun clearSiteData(cb: () -> Unit) {
        session.send("Storage.clearDataForOrigin", jsonOf("origin" to origin, "storageTypes" to "all")) {
            load(); cb()
        }
    }
}
