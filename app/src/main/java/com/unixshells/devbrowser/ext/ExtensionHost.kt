package com.unixshells.devbrowser.ext

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The main-thread scheduler the host runs on. */
interface ExtLoop {
    fun post(r: () -> Unit)
    fun postDelayed(ms: Long, r: () -> Unit): () -> Unit
}

data class ExtTab(val id: Int, val index: Int, val url: String, val title: String, val active: Boolean, val loading: Boolean, val favIconUrl: String? = null)

/** What the host needs from the browser around it. */
interface ExtBrowser {
    fun tabs(): List<ExtTab>
    fun createTab(url: String, active: Boolean): Int
    fun updateTab(id: Int, url: String?, active: Boolean)
    fun reloadTab(id: Int, bypassCache: Boolean)
    fun removeTab(id: Int)
    fun startBackground(extId: String, url: String)
    fun stopBackground(extId: String)
    fun openExtensionPage(extId: String, url: String, kind: String)
    fun notify(extId: String, title: String, message: String)
}

/** A WebView (or a test page) whose documents run the extension runtime. */
class ExtChannel internal constructor(val kind: Kind, val tabId: Int, val extId: String?) {
    enum class Kind { TAB, BACKGROUND, POPUP, PAGE }
    /** Runs JavaScript in the top document, bypassing page CSP (WebView.evaluateJavascript). */
    var evaluate: ((String, (String?) -> Unit) -> Unit)? = null
    /** The URL of the top document, as last seen by the network layer. */
    @Volatile var topUrl: String = ""
    internal val frames = HashMap<Int, ExtFrame>()
    internal var closed = false
}

internal class ExtFrame(val channel: ExtChannel, val id: Int) {
    var url = ""
    var origin = ""
    var top = false
    var page: String? = null
    var ready = false
    var sink: ((String) -> Unit)? = null
    val queue = ArrayList<String>()
    fun reply(json: String) { sink?.invoke(json) }
    fun deliver(json: String) { if (page != null && !ready) queue += json else sink?.invoke(json) }
}

/** What to do with one network request. */
sealed class Intercept {
    class Serve(val mime: String, val body: ByteArray, val status: Int = 200, val headers: Map<String, String> = emptyMap()) : Intercept()
    object Block : Intercept()
    object Pass : Intercept()
}

/** Per-extension runtime state. */
internal class ExtState(val installed: ExtensionRegistry.Installed, val dataDir: File) {
    val id get() = installed.id
    val pkg get() = installed.pkg
    val base = ExtensionHost.baseUrl(installed.id)
    val local = ExtStorage(File(dataDir, "local.json"))
    val sync = ExtStorage(File(dataDir, "sync.json"))
    val session = ExtStorage(null)
    val managed = ExtStorage(null)
    private val dnrFile = File(dataDir, "dnr.json")
    private val scriptsFile = File(dataDir, "scripts.json")
    val metaFile = File(dataDir, "meta.json")
    var dynamicRules = JSONArray()
    var sessionRules = JSONArray()
    val scripts = LinkedHashMap<String, JSONObject>()
    @Volatile var staticEngine = DnrEngine(emptyList())
    @Volatile var dynEngine = DnrEngine(emptyList())
    @Volatile var countAsBadge = false
    val blocked = ConcurrentHashMap<Int, AtomicInteger>()
    val matched = ConcurrentLinkedDeque<JSONObject>()
    val alarms = HashMap<String, Pair<JSONObject, () -> Unit>>()
    val menus = LinkedHashMap<String, JSONObject>()
    var bgReady = false
    val bgQueue = ArrayList<String>()
    val war: List<Regex>
    val manifestScripts: List<JSONObject>

    // chrome.action state; per-tab values override the global ones.
    var icon: String? = null
    val tabIcon = HashMap<Int, String>()
    var badge = ""
    val tabBadge = HashMap<Int, String>()
    var badgeColor = "#5AB0FF"
    var title: String
    var popup: String
    var actionEnabled = true

    init {
        val m = pkg.manifest
        val action = m.optJSONObject("action") ?: m.optJSONObject("browser_action") ?: m.optJSONObject("page_action")
        title = action?.optString("default_title")?.ifEmpty { null }?.let { pkg.localize(it) } ?: pkg.name
        popup = action?.optString("default_popup") ?: ""
        war = buildList {
            val w = m.optJSONArray("web_accessible_resources") ?: JSONArray()
            for (i in 0 until w.length()) {
                val e = w.get(i)
                val globs = if (e is JSONObject) e.optJSONArray("resources") ?: JSONArray() else JSONArray().put(e)
                for (j in 0 until globs.length()) add(globRegex(globs.optString(j).removePrefix("/")))
            }
        }
        manifestScripts = buildList {
            val cs = m.optJSONArray("content_scripts") ?: JSONArray()
            for (i in 0 until cs.length()) {
                val s = cs.getJSONObject(i)
                add(JSONObject().put("id", "manifest:" + i)
                    .put("matches", s.optJSONArray("matches") ?: JSONArray())
                    .put("excludeMatches", s.optJSONArray("exclude_matches") ?: JSONArray())
                    .put("include_globs", s.optJSONArray("include_globs") ?: JSONArray())
                    .put("exclude_globs", s.optJSONArray("exclude_globs") ?: JSONArray())
                    .put("js", s.optJSONArray("js") ?: JSONArray())
                    .put("css", s.optJSONArray("css") ?: JSONArray())
                    .put("allFrames", s.optBoolean("all_frames"))
                    .put("matchOriginAsFallback", s.optBoolean("match_origin_as_fallback") || s.optBoolean("match_about_blank"))
                    .put("runAt", s.optString("run_at", "document_idle"))
                    .put("world", s.optString("world", "ISOLATED")))
            }
        }
        try {
            val d = JSONObject(dnrFile.readText())
            dynamicRules = d.optJSONArray("dynamic") ?: JSONArray()
        } catch (e: Exception) { }
        try {
            val a = JSONArray(scriptsFile.readText())
            for (i in 0 until a.length()) a.getJSONObject(i).let { scripts[it.getString("id")] = it }
        } catch (e: Exception) { }
    }

    val hasBackground get() = pkg.manifest.optJSONObject("background") != null

    fun saveDnr() { val t = JSONObject().put("dynamic", dynamicRules).toString(); ExtStorage.io.execute { dataDir.mkdirs(); dnrFile.writeText(t) } }

    fun saveScripts() {
        val t = JSONArray(scripts.values.filter { it.optBoolean("persistAcrossSessions", true) }).toString()
        ExtStorage.io.execute { dataDir.mkdirs(); scriptsFile.writeText(t) }
    }

    fun rebuildDynamic() {
        val rules = ArrayList<DnrRule>()
        for (i in 0 until dynamicRules.length()) DnrEngine.parseRule(dynamicRules.getJSONObject(i), id, "_dynamic")?.let { rules += it }
        for (i in 0 until sessionRules.length()) DnrEngine.parseRule(sessionRules.getJSONObject(i), id, "_session")?.let { rules += it }
        dynEngine = DnrEngine(rules)
    }

    companion object {
        fun globRegex(g: String) = Regex("^" + g.split('*').joinToString(".*") { Regex.escape(it) } + "$")
    }
}

/**
 * Runs WebExtensions on top of any web view: holds their state, routes messages between
 * content scripts and extension pages, implements chrome.* and decides what happens to
 * each network request. All methods except [intercept] run on [loop]'s thread.
 */
class ExtensionHost(
    val root: File,
    private val browser: ExtBrowser,
    private val loop: ExtLoop,
    private val runtimeJs: String,
) {
    val registry = ExtensionRegistry(File(root, "packages"))
    private val dataRoot = File(root, "data")
    private val states = ConcurrentHashMap<String, ExtState>()
    @Volatile private var enabled: List<ExtState> = emptyList()
    private val channels = ArrayList<ExtChannel>()
    private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private var bootstrapCache: String? = null
    private val tabAllowAll = ConcurrentHashMap<Int, Map<String, DnrRule>>()
    private val builder = Executors.newSingleThreadExecutor { r -> Thread(r, "loupe-dnr").apply { isDaemon = true } }
    private val pendingMsgs = HashMap<Int, PendingMsg>()
    private val portGroups = HashMap<String, PortGroup>()
    private val execCallbacks = HashMap<Int, (Any?, String?) -> Unit>()
    private var msgSeq = 0
    private var actionPosted = false
    private var flushPosted = false

    var lang = "en-US"
    /** Called when the injected script changes; views re-register it for the next navigation. */
    var onBootstrapChanged: (() -> Unit)? = null
    /** Called when an extension's toolbar state (icon, badge, popup) changes. */
    var onActionChanged: (() -> Unit)? = null
    /** Called when the installed set or an extension's enabled state changes. */
    var onExtensionsChanged: (() -> Unit)? = null

    private class PendingMsg(var remaining: Int, val done: (Any?, String?) -> Unit) { var finished = false }
    private class PortGroup(val ext: String, val opener: ExtFrame, val members: MutableSet<ExtFrame> = HashSet())

    // ---------------------------------------------------------------- lifecycle

    fun start() {
        registry.load()
        for (inst in registry.installed) states[inst.id] = ExtState(inst, File(dataRoot, inst.id)).also { it.rebuildDynamic() }
        refreshEnabled()
        for (st in states.values) rebuildStatic(st)
        for (st in enabled) startBackground(st)
    }

    fun installed(): List<ExtensionRegistry.Installed> = registry.installed

    val hasEnabled get() = enabled.isNotEmpty()

    fun install(bytes: ByteArray): ExtensionRegistry.Installed = adopt(registry.install(bytes))

    /** Starts an extension that [registry] has just installed (possibly on another thread). */
    fun adopt(inst: ExtensionRegistry.Installed): ExtensionRegistry.Installed {
        states.remove(inst.id)?.let { stopBackground(it) }
        val st = ExtState(inst, File(dataRoot, inst.id)).also { it.rebuildDynamic() }
        states[inst.id] = st
        refreshEnabled()
        rebuildStatic(st)
        if (inst.enabled) startBackground(st)
        changed()
        return inst
    }

    fun uninstall(id: String) {
        states.remove(id)?.let { stopBackground(it); it.alarms.values.forEach { a -> a.second() } }
        registry.uninstall(id)
        File(dataRoot, id).deleteRecursively()
        refreshEnabled()
        changed()
    }

    fun setEnabled(id: String, on: Boolean) {
        val st = states[id] ?: return
        registry.setEnabled(id, on)
        refreshEnabled()
        if (on) startBackground(st) else stopBackground(st)
        changed()
    }

    private fun changed() {
        bootstrapCache = null
        onBootstrapChanged?.invoke()
        onExtensionsChanged?.invoke()
        onActionChanged?.invoke()
    }

    private fun refreshEnabled() { enabled = states.values.filter { it.installed.enabled } }

    private fun rebuildStatic(st: ExtState) {
        val inst = st.installed
        builder.execute {
            val rules = ArrayList<DnrRule>()
            for ((rid, path, _) in inst.pkg.rulesets) {
                if (rid !in inst.enabledRulesets) continue
                val f = inst.pkg.file(path) ?: continue
                try { rules += DnrEngine.parseRules(f.readText(), inst.id, rid) } catch (e: Exception) { }
            }
            st.staticEngine = DnrEngine(rules)
        }
    }

    /** Runs [r] on the loop once every pending static ruleset rebuild has finished. */
    fun afterRebuild(r: () -> Unit) { builder.execute { loop.post(r) } }

    fun backgroundUrl(id: String): String? {
        val bg = states[id]?.pkg?.manifest?.optJSONObject("background") ?: return null
        val page = bg.optString("page")
        return baseUrl(id) + (page.ifEmpty { "_generated_background_page.html" }).removePrefix("/")
    }

    private fun startBackground(st: ExtState) {
        st.bgReady = false
        backgroundUrl(st.id)?.let { browser.startBackground(st.id, it) }
    }

    private fun stopBackground(st: ExtState) {
        st.bgReady = false
        st.bgQueue.clear()
        browser.stopBackground(st.id)
        channels.filter { it.kind == ExtChannel.Kind.BACKGROUND && it.extId == st.id }.forEach { closeChannel(it) }
    }

    // ---------------------------------------------------------------- channels

    fun openChannel(kind: ExtChannel.Kind, tabId: Int = -1, extId: String? = null): ExtChannel =
        ExtChannel(kind, tabId, extId).also { channels += it }

    fun closeChannel(ch: ExtChannel) {
        if (ch.closed) return
        ch.closed = true
        channels.remove(ch)
        ch.frames.values.toList().forEach { dropFrame(it) }
        ch.frames.clear()
        if (ch.kind == ExtChannel.Kind.TAB) {
            tabAllowAll.remove(ch.tabId)
            states.values.forEach { it.blocked.remove(ch.tabId); it.tabBadge.remove(ch.tabId); it.tabIcon.remove(ch.tabId) }
        }
    }

    private fun dropFrame(f: ExtFrame) {
        f.sink = null
        for ((pid, g) in portGroups.toList()) {
            if (g.opener === f) { portGroups.remove(pid); g.members.forEach { it.deliver(pdis(g.ext, pid)) } }
            else if (g.members.remove(f) && g.members.isEmpty()) { portGroups.remove(pid); g.opener.deliver(pdis(g.ext, pid)) }
        }
    }

    private fun pdis(x: String, pid: String) = JSONObject().put("t", "pdis").put("x", x).put("pid", pid).toString()

    /** A message from the runtime in one of [ch]'s frames; [sink] posts back to that frame. */
    fun onMessage(ch: ExtChannel, sourceOrigin: String, json: String, sink: (String) -> Unit) {
        if (ch.closed) return
        val m = try { JSONObject(json) } catch (e: Exception) { return }
        if (m.optString("k") != token) return
        val fid = m.optInt("f")
        if (m.optString("t") == "hello") {
            if (m.optBoolean("top")) { ch.frames.values.toList().forEach { dropFrame(it) }; ch.frames.clear() }
            val f = ExtFrame(ch, fid)
            f.url = m.optString("u"); f.origin = sourceOrigin.trimEnd('/'); f.top = m.optBoolean("top"); f.sink = sink
            val claimed = m.optString("page").ifEmpty { null }
            f.page = claimed?.takeIf { states.containsKey(it) && f.origin + "/" == baseUrl(it) }
            ch.frames.put(fid, f)?.let { if (it !== f) dropFrame(it) }
            return
        }
        val f = ch.frames[fid] ?: return
        f.sink = sink
        m.optString("u").ifEmpty { null }?.let { f.url = it }
        when (m.optString("t")) {
            "ready" -> {
                val x = f.page ?: return
                f.ready = true
                f.queue.toList().also { f.queue.clear() }.forEach { sink(it) }
                val st = states[x] ?: return
                if (ch.kind == ExtChannel.Kind.BACKGROUND && f.top && !st.bgReady) {
                    st.bgReady = true
                    st.bgQueue.toList().also { st.bgQueue.clear() }.forEach { sink(it) }
                    lifecycleEvents(st)
                }
            }
            "call" -> {
                val id = m.optInt("id")
                val x = m.optString("x")
                val st = states[x]
                val done = { r: Any?, e: String? ->
                    val o = JSONObject().put("t", "ret").put("id", id)
                    if (e != null) o.put("e", e) else if (r != null) o.put("r", r)
                    f.reply(o.toString())
                }
                if (st == null || !st.installed.enabled) { done(null, "Extension context invalidated."); return }
                val method = m.optString("m")
                if (f.page != x && !contentAllowed(method)) { done(null, "chrome.$method isn't available to content scripts."); return }
                try {
                    call(f, st, method, m.optJSONArray("a") ?: JSONArray(), done)
                } catch (e: Exception) {
                    done(null, e.message ?: e.toString())
                }
            }
            "msgret" -> {
                val p = pendingMsgs[m.optInt("id")] ?: return
                if (p.finished) return
                if (m.optBoolean("handled")) {
                    p.finished = true
                    pendingMsgs.remove(m.optInt("id"))
                    p.done(if (m.has("r")) m.get("r") else null, m.optString("e").ifEmpty { null })
                } else if (--p.remaining <= 0) {
                    p.finished = true
                    pendingMsgs.remove(m.optInt("id"))
                    p.done(null, null)
                }
            }
            "pconn" -> openPort(f, m)
            "pmsg" -> {
                val g = portGroups[m.optString("pid")] ?: return
                val out = JSONObject().put("t", "pmsg").put("x", g.ext).put("pid", m.optString("pid")).put("m", m.opt("m") ?: JSONObject.NULL).toString()
                if (g.opener === f) g.members.forEach { it.deliver(out) } else g.opener.deliver(out)
            }
            "pdis" -> {
                val pid = m.optString("pid")
                val g = portGroups[pid] ?: return
                if (g.opener === f) { portGroups.remove(pid); g.members.forEach { it.deliver(pdis(g.ext, pid)) } }
                else { g.members.remove(f); if (g.members.isEmpty()) { portGroups.remove(pid); g.opener.deliver(pdis(g.ext, pid)) } }
            }
            "execret", "cssret" -> execCallbacks.remove(m.optInt("id"))?.invoke(if (m.has("r")) m.get("r") else null, m.optString("e").ifEmpty { null })
        }
    }

    private fun contentAllowed(m: String) = m == "runtime.sendMessage" || m.startsWith("storage.") || m.startsWith("i18n.")

    private fun lifecycleEvents(st: ExtState) {
        val meta = try { JSONObject(st.metaFile.readText()) } catch (e: Exception) { JSONObject() }
        val prev = meta.optString("version").ifEmpty { null }
        val now = st.pkg.version
        if (prev == null) fire(st, "runtime.onInstalled", JSONArray().put(JSONObject().put("reason", "install")))
        else if (prev != now) fire(st, "runtime.onInstalled", JSONArray().put(JSONObject().put("reason", "update").put("previousVersion", prev)))
        else fire(st, "runtime.onStartup", JSONArray())
        if (prev != now) ExtStorage.io.execute { st.dataDir.mkdirs(); st.metaFile.writeText(JSONObject().put("version", now).toString()) }
    }

    // ---------------------------------------------------------------- routing

    private fun pageFrames(x: String): List<ExtFrame> = channels.flatMap { it.frames.values }.filter { it.page == x }

    private fun frameFor(tabId: Int, frameId: Int = 0): ExtFrame? = tabChannel(tabId)?.frames?.get(frameId)

    private fun tabChannel(tabId: Int) = channels.firstOrNull { it.kind == ExtChannel.Kind.TAB && it.tabId == tabId }

    private fun backgroundUp(x: String) = pageFrames(x).any { it.channel.kind == ExtChannel.Kind.BACKGROUND && it.top && it.ready }

    private fun fire(st: ExtState, name: String, args: JSONArray, content: Boolean = false) {
        val json = JSONObject().put("t", "ev").put("x", st.id).put("n", name).put("a", args).toString()
        pageFrames(st.id).forEach { it.deliver(json) }
        if (st.hasBackground && !backgroundUp(st.id) && st.installed.enabled) st.bgQueue += json
        if (content) channels.filter { it.kind == ExtChannel.Kind.TAB }.flatMap { it.frames.values }.filter { it.page == null }.forEach { it.deliver(json) }
    }

    private fun fireAll(name: String, args: JSONArray) { enabled.forEach { fire(it, name, args) } }

    private fun senderOf(f: ExtFrame, x: String): JSONObject {
        val s = JSONObject().put("id", x).put("url", f.url).put("origin", f.origin)
        if (f.channel.kind == ExtChannel.Kind.TAB) {
            s.put("frameId", f.id)
            browser.tabs().firstOrNull { it.id == f.channel.tabId }?.let { s.put("tab", tabJson(it)) }
            s.put("documentLifecycle", "active")
        }
        return s
    }

    private fun sendToFrames(frames: List<ExtFrame>, x: String, message: Any?, sender: JSONObject, noReceiver: String, done: (Any?, String?) -> Unit, queueBackground: Boolean = false) {
        val id = ++msgSeq
        val count = frames.size + (if (queueBackground) 1 else 0)
        if (count == 0) { done(null, noReceiver); return }
        pendingMsgs[id] = PendingMsg(count, done)
        val json = JSONObject().put("t", "msg").put("id", id).put("x", x).put("message", message ?: JSONObject.NULL).put("sender", sender).toString()
        frames.forEach { it.deliver(json) }
        if (queueBackground) states[x]?.bgQueue?.add(json)
    }

    private fun runtimeSend(f: ExtFrame, st: ExtState, message: Any?, done: (Any?, String?) -> Unit) {
        val frames = pageFrames(st.id).filter { it !== f }
        val queueBg = st.hasBackground && !backgroundUp(st.id) && frames.none { it.channel.kind == ExtChannel.Kind.BACKGROUND && it.top }
        sendToFrames(frames, st.id, message, senderOf(f, st.id), "Could not establish connection. Receiving end does not exist.", done, queueBg)
    }

    private fun openPort(f: ExtFrame, m: JSONObject) {
        val x = m.optString("x")
        val st = states[x] ?: return
        val pid = m.optString("pid")
        val targets = if (m.optString("target") == "tab") {
            val ch = tabChannel(m.optInt("tab", -1))
            ch?.frames?.values?.filter { it.page == null && (!m.has("frame") || it.id == m.optInt("frame")) } ?: emptyList()
        } else pageFrames(x).filter { it !== f }
        if (targets.isEmpty() || !st.installed.enabled) { f.deliver(pdis(x, pid)); return }
        val g = PortGroup(x, f)
        g.members += targets
        portGroups[pid] = g
        val json = JSONObject().put("t", "pconn").put("x", x).put("pid", pid).put("name", m.optString("name")).put("sender", senderOf(f, x)).toString()
        targets.forEach { it.deliver(json) }
    }

    // ---------------------------------------------------------------- tab events from the browser

    fun tabCreated(tab: ExtTab) = fireAll("tabs.onCreated", JSONArray().put(tabJson(tab)))
    fun tabActivated(tabId: Int) = fireAll("tabs.onActivated", JSONArray().put(JSONObject().put("tabId", tabId).put("windowId", 1)))
    fun tabRemoved(tabId: Int) {
        channels.filter { it.kind == ExtChannel.Kind.TAB && it.tabId == tabId }.forEach { closeChannel(it) }
        fireAll("tabs.onRemoved", JSONArray().put(tabId).put(JSONObject().put("windowId", 1).put("isWindowClosing", false)))
    }
    fun tabUpdated(tabId: Int, changes: JSONObject) {
        val tab = browser.tabs().firstOrNull { it.id == tabId } ?: return
        fireAll("tabs.onUpdated", JSONArray().put(tabId).put(changes).put(tabJson(tab)))
        val nav = JSONObject().put("tabId", tabId).put("frameId", 0).put("parentFrameId", -1).put("url", tab.url).put("timeStamp", System.currentTimeMillis().toDouble())
        when (changes.optString("status")) {
            "loading" -> {
                fireAll("webNavigation.onBeforeNavigate", JSONArray().put(nav))
                fireAll("webNavigation.onCommitted", JSONArray().put(JSONObject(nav.toString()).put("transitionType", "link").put("transitionQualifiers", JSONArray())))
            }
            "complete" -> { fireAll("webNavigation.onDOMContentLoaded", JSONArray().put(nav)); fireAll("webNavigation.onCompleted", JSONArray().put(nav)) }
        }
        if (changes.optString("status") == "loading" && changes.has("url")) {
            states.values.forEach { st -> st.blocked.remove(tabId); st.tabBadge.remove(tabId) }
            postAction()
        }
    }

    private fun tabJson(t: ExtTab) = JSONObject().put("id", t.id).put("index", t.index).put("windowId", 1).put("active", t.active)
        .put("highlighted", t.active).put("selected", t.active).put("pinned", false).put("audible", false).put("discarded", false).put("autoDiscardable", true)
        .put("incognito", false).put("url", t.url).put("title", t.title).put("status", if (t.loading) "loading" else "complete").put("groupId", -1)
        .put("mutedInfo", JSONObject().put("muted", false)).apply { t.favIconUrl?.let { put("favIconUrl", it) } }

    private fun windowJson(populate: Boolean) = JSONObject().put("id", 1).put("focused", true).put("incognito", false).put("type", "normal")
        .put("state", "maximized").put("alwaysOnTop", false).put("top", 0).put("left", 0).put("width", 412).put("height", 900)
        .apply { if (populate) put("tabs", JSONArray(browser.tabs().map { tabJson(it) })) }

    // ---------------------------------------------------------------- toolbar state

    class ActionView(val extId: String, val name: String, val icon: Any?, val badge: String, val badgeColor: String, val title: String, val hasPopup: Boolean, val enabled: Boolean)

    /** What each enabled extension shows in the toolbar for [tabId]. Icon is a File or a data: URL. */
    fun actions(tabId: Int): List<ActionView> = enabled.map { st ->
        val iconRef = st.tabIcon[tabId] ?: st.icon
        val icon: Any? = when {
            iconRef == null -> st.pkg.iconFile()
            iconRef.startsWith("data:") -> iconRef
            else -> st.pkg.file(iconRef) ?: st.pkg.iconFile()
        }
        val count = st.blocked[tabId]?.get() ?: 0
        val badge = st.tabBadge[tabId] ?: st.badge.ifEmpty { if (st.countAsBadge && count > 0) count.toString() else "" }
        ActionView(st.id, st.pkg.shortName, icon, badge, st.badgeColor, st.title, st.popup.isNotEmpty(), st.actionEnabled)
    }

    fun blockedCount(tabId: Int): Int = enabled.sumOf { it.blocked[tabId]?.get() ?: 0 }

    fun popupUrl(extId: String): String? = states[extId]?.popup?.takeIf { it.isNotEmpty() }?.let { baseUrl(extId) + it.removePrefix("/") }

    fun optionsUrl(extId: String): String? {
        val m = states[extId]?.pkg?.manifest ?: return null
        val p = m.optJSONObject("options_ui")?.optString("page")?.ifEmpty { null } ?: m.optString("options_page").ifEmpty { null } ?: return null
        return baseUrl(extId) + p.removePrefix("/")
    }

    /** The toolbar button was tapped and the extension has no popup. */
    fun actionClicked(extId: String, tabId: Int) {
        val st = states[extId] ?: return
        browser.tabs().firstOrNull { it.id == tabId }?.let { fire(st, "action.onClicked", JSONArray().put(tabJson(it))) }
    }

    private fun postAction() {
        if (actionPosted) return
        actionPosted = true
        loop.postDelayed(250) { actionPosted = false; onActionChanged?.invoke() }
    }

    // ---------------------------------------------------------------- chrome.* implementation

    private fun call(f: ExtFrame, st: ExtState, m: String, a: JSONArray, done: (Any?, String?) -> Unit) {
        if (m.startsWith("storage.")) return storageCall(st, m.removePrefix("storage.").substringBefore('.'), m.substringAfterLast('.'), a, done)
        val tabs by lazy { browser.tabs() }
        fun activeTab() = tabs.firstOrNull { it.active }
        fun tabOrErr(id: Int, cb: (ExtTab) -> Unit) { tabs.firstOrNull { it.id == id }?.let(cb) ?: done(null, "No tab with id: $id.") }
        fun resolveUrl(u: String) = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(u)) u else st.base + u.removePrefix("/")
        fun intList(v: Any?): List<Int>? = when (v) { is JSONArray -> (0 until v.length()).map { v.optInt(it) }; is Number -> listOf(v.toInt()); else -> null }
        fun strList(v: Any?): List<String>? = when (v) { is JSONArray -> (0 until v.length()).map { v.optString(it) }; is String -> listOf(v); else -> null }
        when (m) {
            "runtime.sendMessage" -> runtimeSend(f, st, a.opt(0).let { if (it == JSONObject.NULL) null else it }, done)
            "runtime.getPlatformInfo" -> done(JSONObject().put("os", "android").put("arch", "arm64").put("nacl_arch", "arm"), null)
            "runtime.reload" -> { stopBackground(st); startBackground(st); done(null, null) }
            "runtime.openOptionsPage" -> { optionsUrl(st.id)?.let { browser.openExtensionPage(st.id, it, "options") }; done(null, null) }
            "runtime.setUninstallURL" -> done(null, null)
            "runtime.getContexts" -> done(JSONArray(), null)
            "runtime.requestUpdateCheck" -> done(JSONObject().put("status", "no_update"), null)
            "extension.isAllowedIncognitoAccess", "extension.isAllowedFileSchemeAccess" -> done(false, null)
            "i18n.getAcceptLanguages" -> done(JSONArray().put(lang).put(lang.substringBefore('-')), null)
            "i18n.detectLanguage" -> done(JSONObject().put("isReliable", false).put("languages", JSONArray()), null)
            "tabs.detectLanguage" -> done("und", null)

            "tabs.query" -> {
                val q = a.optJSONObject(0) ?: JSONObject()
                val urls = strList(q.opt("url"))
                val out = tabs.filter { t ->
                    (!q.has("active") || q.optBoolean("active") == t.active) &&
                        (!q.has("highlighted") || q.optBoolean("highlighted") == t.active) &&
                        (!q.has("status") || q.optString("status") == (if (t.loading) "loading" else "complete")) &&
                        (!q.has("index") || q.optInt("index") == t.index) &&
                        (urls == null || urls.any { matchPattern(it, t.url) }) &&
                        (!q.has("title") || ExtState.globRegex(q.optString("title")).matches(t.title)) &&
                        (!q.optBoolean("pinned") && !q.optBoolean("audible") && !q.optBoolean("discarded") && !q.optBoolean("muted"))
                }
                done(JSONArray(out.map { tabJson(it) }), null)
            }
            "tabs.get" -> tabOrErr(a.optInt(0)) { done(tabJson(it), null) }
            "tabs.getCurrent" -> done(if (f.channel.kind == ExtChannel.Kind.TAB) tabs.firstOrNull { it.id == f.channel.tabId }?.let { tabJson(it) } else null, null)
            "tabs.create", "windows.create" -> {
                val p = a.optJSONObject(0) ?: JSONObject()
                val urls = strList(p.opt("url")) ?: listOf("about:blank")
                val ids = urls.map { browser.createTab(resolveUrl(it), p.optBoolean(if (m == "tabs.create") "active" else "focused", true)) }
                val created = browser.tabs().filter { it.id in ids }
                done(if (m == "tabs.create") created.firstOrNull()?.let { tabJson(it) } else windowJson(false).put("tabs", JSONArray(created.map { tabJson(it) })), null)
            }
            "tabs.duplicate" -> tabOrErr(a.optInt(0)) { t -> val id = browser.createTab(t.url, true); done(browser.tabs().firstOrNull { it.id == id }?.let { tabJson(it) }, null) }
            "tabs.update" -> {
                val id = if (a.isNull(0)) (if (f.channel.kind == ExtChannel.Kind.TAB) f.channel.tabId else activeTab()?.id ?: -1) else a.optInt(0)
                val p = a.optJSONObject(1) ?: JSONObject()
                tabOrErr(id) { t ->
                    browser.updateTab(t.id, p.optString("url").ifEmpty { null }?.let(::resolveUrl), p.optBoolean("active") || p.optBoolean("highlighted"))
                    done(browser.tabs().firstOrNull { it.id == t.id }?.let { tabJson(it) }, null)
                }
            }
            "tabs.reload" -> {
                val id = if (a.isNull(0)) activeTab()?.id ?: -1 else a.optInt(0)
                tabOrErr(id) { browser.reloadTab(it.id, a.optJSONObject(1)?.optBoolean("bypassCache") == true); done(null, null) }
            }
            "tabs.remove" -> { intList(a.opt(0))?.forEach { browser.removeTab(it) }; done(null, null) }
            "tabs.sendMessage" -> {
                val opts = a.optJSONObject(2) ?: JSONObject()
                val ch = tabChannel(a.optInt(0, -1))
                val frames = ch?.frames?.values?.filter { it.page == null && (!opts.has("frameId") || it.id == opts.optInt("frameId")) } ?: emptyList()
                sendToFrames(frames, st.id, a.opt(1).let { if (it == JSONObject.NULL) null else it }, senderOf(f, st.id),
                    "Could not establish connection. Receiving end does not exist.", done)
            }
            "tabs.executeScript" -> {
                val d = a.optJSONObject(1) ?: JSONObject()
                val tabId = if (a.isNull(0)) activeTab()?.id ?: -1 else a.optInt(0)
                val src = d.optString("code").ifEmpty { null }?.let { "return eval(" + JSONObject.quote(it) + ");" }
                    ?: d.optString("file").ifEmpty { null }?.let { readCode(st, listOf(it)) } ?: ""
                execute(st, tabId, if (d.optBoolean("allFrames")) null else listOf(d.optInt("frameId", 0)), src, "ISOLATED") { r, e ->
                    if (e != null) done(null, e) else done(JSONArray((r as JSONArray).let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).opt("result") } }), null)
                }
            }
            "tabs.insertCSS", "tabs.removeCSS" -> {
                val d = a.optJSONObject(1) ?: JSONObject()
                val tabId = if (a.isNull(0)) activeTab()?.id ?: -1 else a.optInt(0)
                val css = d.optString("code").ifEmpty { null } ?: d.optString("file").ifEmpty { null }?.let { readText(st, it) } ?: ""
                css(st, tabId, if (d.optBoolean("allFrames")) null else listOf(d.optInt("frameId", 0)), css, if (m.endsWith("insertCSS")) "insert" else "remove", done)
            }
            "tabs.captureVisibleTab" -> done(null, "captureVisibleTab isn't supported in Loupe yet.")
            "tabs.getZoom" -> done(1, null)
            "tabs.setZoom", "tabs.highlight", "tabs.move", "tabs.discard" -> done(null, null)

            "windows.get", "windows.update" -> done(windowJson(a.optJSONObject(1)?.optBoolean("populate") == true), null)
            "windows.getCurrent", "windows.getLastFocused" -> done(windowJson(a.optJSONObject(0)?.optBoolean("populate") == true), null)
            "windows.getAll" -> done(JSONArray().put(windowJson(a.optJSONObject(0)?.optBoolean("populate") == true)), null)
            "windows.remove" -> done(null, null)

            "scripting.registerContentScripts" -> {
                val list = a.optJSONArray(0) ?: JSONArray()
                for (i in 0 until list.length()) {
                    val sid = list.getJSONObject(i).optString("id")
                    if (st.scripts.containsKey(sid)) { done(null, "Duplicate script ID '" + sid + "'"); return }
                }
                for (i in 0 until list.length()) list.getJSONObject(i).let { st.scripts[it.getString("id")] = it }
                st.saveScripts(); scriptsChanged(); done(null, null)
            }
            "scripting.updateContentScripts" -> {
                val list = a.optJSONArray(0) ?: JSONArray()
                for (i in 0 until list.length()) {
                    val s = list.getJSONObject(i)
                    val cur = st.scripts[s.optString("id")] ?: run { done(null, "Script with ID '" + s.optString("id") + "' does not exist."); return }
                    s.keys().forEach { k -> cur.put(k, s.get(k)) }
                }
                st.saveScripts(); scriptsChanged(); done(null, null)
            }
            "scripting.unregisterContentScripts" -> {
                val ids = strList(a.optJSONObject(0)?.opt("ids"))
                if (ids == null) st.scripts.clear() else ids.forEach { st.scripts.remove(it) }
                st.saveScripts(); scriptsChanged(); done(null, null)
            }
            "scripting.getRegisteredContentScripts" -> {
                val ids = strList(a.optJSONObject(0)?.opt("ids"))?.toSet()
                done(JSONArray(st.scripts.values.filter { ids == null || it.optString("id") in ids }), null)
            }
            "scripting.executeScript" -> {
                val inj = a.optJSONObject(0) ?: JSONObject()
                val target = inj.optJSONObject("target") ?: JSONObject()
                val frames = if (target.optBoolean("allFrames")) null else intList(target.opt("frameIds")) ?: listOf(0)
                val src = inj.optString("func").ifEmpty { null }?.let { "return (" + it + ").apply(this, " + (inj.optJSONArray("args") ?: JSONArray()) + ");" }
                    ?: readCode(st, strList(inj.opt("files")) ?: emptyList())
                execute(st, target.optInt("tabId", -1), frames, src, inj.optString("world", "ISOLATED"), done)
            }
            "scripting.insertCSS", "scripting.removeCSS" -> {
                val inj = a.optJSONObject(0) ?: JSONObject()
                val target = inj.optJSONObject("target") ?: JSONObject()
                val frames = if (target.optBoolean("allFrames")) null else intList(target.opt("frameIds")) ?: listOf(0)
                val css = inj.optString("css").ifEmpty { null } ?: (strList(inj.opt("files"))?.joinToString("\n") { readText(st, it) ?: "" } ?: "")
                css(st, target.optInt("tabId", -1), frames, css, if (m.endsWith("insertCSS")) "insert" else "remove", done)
            }

            "declarativeNetRequest.getDynamicRules", "declarativeNetRequest.getSessionRules" -> {
                val src = if (m.endsWith("DynamicRules")) st.dynamicRules else st.sessionRules
                val ids = intList(a.optJSONObject(0)?.opt("ruleIds"))?.toSet()
                done(JSONArray((0 until src.length()).map { src.getJSONObject(it) }.filter { ids == null || it.optInt("id") in ids }), null)
            }
            "declarativeNetRequest.updateDynamicRules", "declarativeNetRequest.updateSessionRules" -> {
                val dynamic = m.endsWith("DynamicRules")
                val o = a.optJSONObject(0) ?: JSONObject()
                val remove = intList(o.opt("removeRuleIds"))?.toSet() ?: emptySet()
                val add = o.optJSONArray("addRules") ?: JSONArray()
                val cur = (if (dynamic) st.dynamicRules else st.sessionRules).let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }.filter { it.optInt("id") !in remove }
                val ids = cur.map { it.optInt("id") }.toMutableSet()
                for (i in 0 until add.length()) {
                    val r = add.getJSONObject(i)
                    if (!ids.add(r.optInt("id"))) { done(null, "Rule with id " + r.optInt("id") + " does not have a unique ID."); return }
                    if (DnrEngine.parseRule(r, st.id, "_") == null) { done(null, "Rule with id " + r.optInt("id") + " is invalid."); return }
                }
                val next = JSONArray(cur).also { arr -> for (i in 0 until add.length()) arr.put(add.get(i)) }
                if (dynamic) { st.dynamicRules = next; st.saveDnr() } else st.sessionRules = next
                st.rebuildDynamic()
                done(null, null)
            }
            "declarativeNetRequest.getEnabledRulesets" -> done(JSONArray(st.installed.enabledRulesets.toList()), null)
            "declarativeNetRequest.updateEnabledRulesets" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                val known = st.pkg.rulesets.map { it.first }.toSet()
                val en = st.installed.enabledRulesets.toMutableSet()
                strList(o.opt("disableRulesetIds"))?.forEach { en.remove(it) }
                for (id in strList(o.opt("enableRulesetIds")) ?: emptyList()) { if (id !in known) { done(null, "Invalid ruleset id: $id."); return }; en.add(id) }
                registry.setRulesets(st.id, en)
                rebuildStatic(st)
                afterRebuild { done(null, null) }
            }
            "declarativeNetRequest.getAvailableStaticRuleCount" -> afterRebuild { done(maxOf(0, 330000 - st.staticEngine.size), null) }
            "declarativeNetRequest.setExtensionActionOptions" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                if (o.has("displayActionCountAsBadgeText")) st.countAsBadge = o.optBoolean("displayActionCountAsBadgeText")
                o.optJSONObject("tabUpdate")?.let { t -> st.blocked.getOrPut(t.optInt("tabId")) { AtomicInteger() }.addAndGet(t.optInt("increment")) }
                postAction(); done(null, null)
            }
            "declarativeNetRequest.isRegexSupported" -> {
                val ok = try { Regex(a.optJSONObject(0)?.optString("regex") ?: ""); true } catch (e: Exception) { false }
                done(JSONObject().put("isSupported", ok).apply { if (!ok) put("reason", "syntaxError") }, null)
            }
            "declarativeNetRequest.getMatchedRules" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                val list = st.matched.filter { (!o.has("tabId") || it.optInt("tabId") == o.optInt("tabId")) && it.optDouble("timeStamp") >= o.optDouble("minTimeStamp", 0.0) }
                done(JSONObject().put("rulesMatchedInfo", JSONArray(list)), null)
            }
            "declarativeNetRequest.getDisabledRuleIds" -> done(JSONArray(), null)
            "declarativeNetRequest.updateStaticRules" -> done(null, null)
            "declarativeNetRequest.testMatchOutcome" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                val rule = evaluateFor(st, DnrRequest(o.optString("url"), o.optString("type", "other"), o.optString("method", "get"), o.optString("initiator").ifEmpty { null }, o.optInt("tabId", -1)), null)
                done(JSONObject().put("matchedRules", JSONArray().apply { rule?.let { put(JSONObject().put("ruleId", it.id).put("rulesetId", it.rulesetId)) } }), null)
            }

            "action.setIcon" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                val ref = o.optString("dataUrl").ifEmpty { null } ?: when (val p = o.opt("path")) {
                    is String -> p
                    is JSONObject -> p.keys().asSequence().maxByOrNull { it.toIntOrNull() ?: 0 }?.let { p.optString(it) }
                    else -> null
                }
                if (o.has("tabId")) { if (ref == null) st.tabIcon.remove(o.optInt("tabId")) else st.tabIcon[o.optInt("tabId")] = ref } else st.icon = ref
                postAction(); done(null, null)
            }
            "action.setBadgeText" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                val text = if (o.isNull("text")) null else o.optString("text")
                if (o.has("tabId")) { if (text == null) st.tabBadge.remove(o.optInt("tabId")) else st.tabBadge[o.optInt("tabId")] = text } else st.badge = text ?: ""
                postAction(); done(null, null)
            }
            "action.getBadgeText" -> done(a.optJSONObject(0)?.takeIf { it.has("tabId") }?.let { st.tabBadge[it.optInt("tabId")] } ?: st.badge, null)
            "action.setBadgeBackgroundColor" -> { a.optJSONObject(0)?.opt("color")?.let { st.badgeColor = cssColor(it) }; postAction(); done(null, null) }
            "action.getBadgeBackgroundColor", "action.getBadgeTextColor" -> done(JSONArray().put(90).put(176).put(255).put(255), null)
            "action.setBadgeTextColor" -> done(null, null)
            "action.setTitle" -> { a.optJSONObject(0)?.optString("title")?.let { st.title = it }; postAction(); done(null, null) }
            "action.getTitle" -> done(st.title, null)
            "action.setPopup" -> { a.optJSONObject(0)?.optString("popup")?.let { st.popup = it }; postAction(); done(null, null) }
            "action.getPopup" -> done(popupUrl(st.id) ?: "", null)
            "action.enable", "action.disable" -> { st.actionEnabled = m.endsWith("enable"); postAction(); done(null, null) }
            "action.isEnabled" -> done(st.actionEnabled, null)
            "action.openPopup" -> { popupUrl(st.id)?.let { browser.openExtensionPage(st.id, it, "popup") }; done(null, null) }
            "action.getUserSettings" -> done(JSONObject().put("isOnToolbar", true), null)

            "permissions.getAll" -> {
                val mf = st.pkg.manifest
                val perms = JSONArray()
                val origins = JSONArray()
                listOfNotNull(mf.optJSONArray("permissions"), mf.optJSONArray("optional_permissions")).forEach { arr ->
                    for (i in 0 until arr.length()) arr.optString(i).let { p -> if (p.contains("://") || p == "<all_urls>") origins.put(p) else perms.put(p) }
                }
                listOfNotNull(mf.optJSONArray("host_permissions"), mf.optJSONArray("optional_host_permissions")).forEach { arr -> for (i in 0 until arr.length()) origins.put(arr.optString(i)) }
                done(JSONObject().put("permissions", perms).put("origins", origins), null)
            }
            "permissions.contains", "permissions.request" -> done(true, null)
            "permissions.remove" -> done(false, null)

            "alarms.create" -> {
                val name = a.optString(0)
                val info = a.optJSONObject(1) ?: JSONObject()
                st.alarms.remove(name)?.second?.invoke()
                val now = System.currentTimeMillis()
                val whenMs = if (info.has("when")) info.optDouble("when").toLong() else now + (info.optDouble("delayInMinutes", info.optDouble("periodInMinutes", 0.0)) * 60000).toLong()
                val period = if (info.has("periodInMinutes")) info.optDouble("periodInMinutes") else null
                scheduleAlarm(st, name, whenMs, period)
                done(null, null)
            }
            "alarms.get" -> done(st.alarms[a.optString(0)]?.first, null)
            "alarms.getAll" -> done(JSONArray(st.alarms.values.map { it.first }), null)
            "alarms.clear" -> done(st.alarms.remove(a.optString(0))?.let { it.second(); true } ?: false, null)
            "alarms.clearAll" -> { st.alarms.values.forEach { it.second() }; st.alarms.clear(); done(true, null) }

            "commands.getAll" -> {
                val c = st.pkg.manifest.optJSONObject("commands") ?: JSONObject()
                done(JSONArray(c.keys().asSequence().map { k -> JSONObject().put("name", k).put("description", st.pkg.localize(c.optJSONObject(k)?.optString("description") ?: "")).put("shortcut", "") }.toList()), null)
            }
            "contextMenus.create" -> { a.optJSONObject(0)?.let { st.menus[it.optString("id")] = it }; done(null, null) }
            "contextMenus.update" -> { st.menus[a.optString(0)]?.let { cur -> a.optJSONObject(1)?.let { u -> u.keys().forEach { k -> cur.put(k, u.get(k)) } } }; done(null, null) }
            "contextMenus.remove" -> { st.menus.remove(a.optString(0)); done(null, null) }
            "contextMenus.removeAll" -> { st.menus.clear(); done(null, null) }
            "notifications.create" -> {
                val id = a.optString(0).ifEmpty { "n" + System.nanoTime() }
                val o = a.optJSONObject(1) ?: JSONObject()
                browser.notify(st.id, o.optString("title"), o.optString("message"))
                done(id, null)
            }
            "notifications.clear", "notifications.update" -> done(true, null)
            "notifications.getAll" -> done(JSONObject(), null)
            "webNavigation.getFrame" -> {
                val o = a.optJSONObject(0) ?: JSONObject()
                done(frameFor(o.optInt("tabId"), o.optInt("frameId"))?.let { frameJson(it) }, null)
            }
            "webNavigation.getAllFrames" -> {
                val ch = tabChannel(a.optJSONObject(0)?.optInt("tabId") ?: -1)
                done(JSONArray(ch?.frames?.values?.map { frameJson(it) } ?: emptyList<JSONObject>()), null)
            }
            "management.getSelf" -> done(managementInfo(st), null)
            "management.getAll" -> done(JSONArray(enabled.map { managementInfo(it) }), null)
            "idle.queryState" -> done("active", null)
            "sidePanel.setOptions", "sidePanel.setPanelBehavior", "sidePanel.getOptions", "browsingData.remove", "browsingData.removeCache" -> done(null, null)
            "sidePanel.open" -> {
                st.pkg.manifest.optJSONObject("side_panel")?.optString("default_path")?.ifEmpty { null }?.let { browser.openExtensionPage(st.id, st.base + it.removePrefix("/"), "options") }
                done(null, null)
            }
            else -> done(null, "Loupe doesn't support chrome.$m yet.")
        }
    }

    private fun frameJson(f: ExtFrame) = JSONObject().put("url", f.url).put("frameId", f.id).put("parentFrameId", if (f.top) -1 else 0).put("errorOccurred", false)

    private fun managementInfo(st: ExtState) = JSONObject().put("id", st.id).put("name", st.pkg.name).put("shortName", st.pkg.shortName)
        .put("description", st.pkg.description).put("version", st.pkg.version).put("enabled", st.installed.enabled).put("type", "extension")
        .put("installType", "normal").put("mayDisable", true).put("offlineEnabled", false).put("optionsUrl", optionsUrl(st.id) ?: "")
        .put("permissions", st.pkg.manifest.optJSONArray("permissions") ?: JSONArray()).put("hostPermissions", st.pkg.manifest.optJSONArray("host_permissions") ?: JSONArray())

    private fun storageCall(st: ExtState, area: String, op: String, a: JSONArray, done: (Any?, String?) -> Unit) {
        val s = when (area) { "local" -> st.local; "sync" -> st.sync; "session" -> st.session; "managed" -> st.managed; else -> { done(null, "Unknown storage area"); return } }
        if (area == "managed" && op != "get" && op != "getKeys" && op != "getBytesInUse") { done(null, "This is a read-only store."); return }
        val changes: JSONObject? = when (op) {
            "get" -> { done(s.get(a.opt(0)), null); return }
            "getKeys" -> { done(s.keys(), null); return }
            "getBytesInUse" -> { done(s.bytesInUse(a.opt(0)), null); return }
            "setAccessLevel" -> { done(null, null); return }
            "set" -> s.set(a.optJSONObject(0) ?: JSONObject())
            "remove" -> s.remove(a.opt(0))
            "clear" -> s.clear()
            else -> { done(null, "Unknown storage call $op"); return }
        }
        done(null, null)
        if (changes != null) {
            fire(st, "storage.onChanged", JSONArray().put(changes).put(area), content = true)
            fire(st, "storage.$area.onChanged", JSONArray().put(changes), content = true)
            scheduleFlush()
        }
    }

    private fun scheduleFlush() {
        if (flushPosted) return
        flushPosted = true
        loop.postDelayed(800) { flushPosted = false; states.values.forEach { it.local.flush(); it.sync.flush() } }
    }

    private fun scheduleAlarm(st: ExtState, name: String, at: Long, periodMin: Double?) {
        val info = JSONObject().put("name", name).put("scheduledTime", at.toDouble()).apply { periodMin?.let { put("periodInMinutes", it) } }
        val cancel = loop.postDelayed(maxOf(0L, at - System.currentTimeMillis())) {
            if (st.alarms[name]?.first !== info) return@postDelayed
            st.alarms.remove(name)
            fire(st, "alarms.onAlarm", JSONArray().put(info))
            if (periodMin != null) scheduleAlarm(st, name, System.currentTimeMillis() + (periodMin * 60000).toLong(), periodMin)
        }
        st.alarms[name] = info to cancel
    }

    private fun cssColor(v: Any): String = when (v) {
        is String -> v
        is JSONArray -> "#%02X%02X%02X".format(v.optInt(0), v.optInt(1), v.optInt(2))
        else -> "#5AB0FF"
    }

    private fun readText(st: ExtState, path: String): String? = st.pkg.file(path)?.readText()

    private fun readCode(st: ExtState, files: List<String>) = files.joinToString("\n;\n") { readText(st, it) ?: "" }

    /** Runs [src] (a function body) in the given frames of [tabId]; results like scripting.executeScript. */
    private fun execute(st: ExtState, tabId: Int, frameIds: List<Int>?, src: String, world: String, done: (Any?, String?) -> Unit) {
        val ch = tabChannel(tabId) ?: run { done(null, "No tab with id: $tabId."); return }
        val frames = (if (frameIds == null) ch.frames.values.toList() else frameIds.mapNotNull { ch.frames[it] }).filter { it.page == null || it.page == st.id }
        if (frames.isEmpty()) { done(null, "Cannot access contents of the page."); return }
        val results = JSONArray()
        var remaining = frames.size
        var failed: String? = null
        fun finish() { if (--remaining == 0) { if (results.length() == 0 && failed != null) done(null, failed) else done(results, null) } }
        for (fr in frames) {
            val id = ++msgSeq
            execCallbacks[id] = { r, e ->
                if (e != null) failed = e else results.put(JSONObject().put("frameId", fr.id).put("documentId", "d" + fr.id).put("result", r ?: JSONObject.NULL))
                finish()
            }
            val msg = JSONObject().put("t", "exec").put("id", id).put("x", st.id).put("world", world)
            val eval = ch.evaluate
            if (fr.top && eval != null) {
                val nonce = "__lx" + token.take(8) + id
                eval("window[" + JSONObject.quote(nonce) + "]=function(chrome,browser){\n" + src + "\n};void 0") { _ ->
                    fr.reply(msg.put("nonce", nonce).toString())
                }
            } else fr.reply(msg.put("src", src).toString())
        }
    }

    private fun css(st: ExtState, tabId: Int, frameIds: List<Int>?, css: String, op: String, done: (Any?, String?) -> Unit) {
        val ch = tabChannel(tabId) ?: run { done(null, "No tab with id: $tabId."); return }
        val frames = if (frameIds == null) ch.frames.values.toList() else frameIds.mapNotNull { ch.frames[it] }
        if (frames.isEmpty()) { done(null, "Cannot access contents of the page."); return }
        var remaining = frames.size
        for (fr in frames) {
            val id = ++msgSeq
            execCallbacks[id] = { _, _ -> if (--remaining == 0) done(null, null) }
            fr.reply(JSONObject().put("t", "css").put("id", id).put("x", st.id).put("op", op).put("css", css).toString())
        }
    }

    private fun scriptsChanged() {
        bootstrapCache = null
        loop.postDelayed(50) { onBootstrapChanged?.invoke() }
    }

    // ---------------------------------------------------------------- injected script

    /** The script every frame runs at document start: the runtime plus all content scripts. */
    fun bootstrap(): String {
        bootstrapCache?.let { return it }
        val exts = JSONObject()
        for (st in enabled) {
            exts.put(st.id, JSONObject().put("base", st.base).put("name", st.pkg.name).put("manifest", st.pkg.manifest).put("messages", lowerMessages(st)))
        }
        val cfg = JSONObject().put("token", token).put("lang", lang).put("exts", exts)
        val sb = StringBuilder(1 shl 20)
        sb.append("(function(){var L=(").append(runtimeJs.trim().removeSuffix(";")).append(")(").append(cfg).append(");if(!L)return;\n")
        for (st in enabled) {
            val scripts = st.manifestScripts + st.scripts.values
            if (scripts.isEmpty()) continue
            val meta = JSONArray()
            val bodies = ArrayList<String>()
            for (s in scripts) {
                val o = JSONObject(s.toString())
                o.remove("js"); o.remove("css")
                val cssFiles = s.optJSONArray("css")
                if (cssFiles != null && cssFiles.length() > 0) o.put("cssText", JSONArray((0 until cssFiles.length()).mapNotNull { readText(st, cssFiles.optString(it)) }))
                meta.put(o)
                val js = s.optJSONArray("js")
                bodies += if (js == null || js.length() == 0) "null" else "function(chrome,browser){\n" + readCode(st, (0 until js.length()).map { js.optString(it) }) + "\n}"
            }
            sb.append("L.content(").append(JSONObject.quote(st.id)).append(",").append(meta).append(",[").append(bodies.joinToString(",\n")).append("]);\n")
        }
        sb.append("})();")
        return sb.toString().also { bootstrapCache = it }
    }

    private fun lowerMessages(st: ExtState): JSONObject {
        val src = try { JSONObject(st.pkg.messagesJson()) } catch (e: Exception) { JSONObject() }
        val out = JSONObject()
        src.keys().forEach { k ->
            val e = src.optJSONObject(k) ?: return@forEach
            val o = JSONObject().put("message", e.optString("message"))
            e.optJSONObject("placeholders")?.let { ph ->
                val p = JSONObject()
                ph.keys().forEach { pk -> p.put(pk.lowercase(), ph.get(pk)) }
                o.put("placeholders", p)
            }
            out.put(k.lowercase(), o)
        }
        return out
    }

    // ---------------------------------------------------------------- network

    private fun evaluateFor(st: ExtState, req: DnrRequest, allowAll: DnrRule?): DnrRule? {
        val a = st.staticEngine.evaluate(req, allowAll)?.rule
        val b = st.dynEngine.evaluate(req, allowAll)?.rule
        if (a == null) return b
        if (b == null) return a
        return if (b.priority > a.priority || (b.priority == a.priority && b.action.rank > a.action.rank)) b else a
    }

    /**
     * Decides a request from [ch] (null for requests outside any known view). Called on
     * WebView's network threads; touches only immutable or concurrent state.
     */
    fun intercept(url: String, method: String, isMainFrame: Boolean, accept: String?, secFetchDest: String?, ch: ExtChannel?): Intercept {
        val ext = extensionOf(url)
        if (ext != null) return serveExtension(ext, url, ch, isMainFrame)
        if (!url.startsWith("http://") && !url.startsWith("https://") && !url.startsWith("ws")) return Intercept.Pass
        val exts = enabled
        val tabId = if (ch?.kind == ExtChannel.Kind.TAB) ch.tabId else -1
        if (isMainFrame && ch != null) ch.topUrl = url
        if (exts.isEmpty()) return Intercept.Pass
        val initiator = if (isMainFrame) null else ch?.topUrl?.takeIf { it.startsWith("http") }
        val types = if (isMainFrame) listOf("main_frame") else classify(url, accept, secFetchDest)?.let { listOf(it) } ?: UNKNOWN_TYPES
        val m = method.lowercase()
        val allowAll = if (isMainFrame) null else tabAllowAll[tabId]
        val newAllowAll = if (isMainFrame) HashMap<String, DnrRule>() else null
        var block: DnrRule? = null
        var redirect: DnrRule? = null
        for (st in exts) {
            var best: DnrRule? = null
            for (t in types) {
                val r = evaluateFor(st, DnrRequest(url, t, m, initiator, tabId), allowAll?.get(st.id)) ?: continue
                if (best == null || r.action.rank > best.action.rank) best = r
                if (r.action is DnrAction.Block) break
            }
            if (best == null) continue
            when (best.action) {
                is DnrAction.Block -> if (block == null) block = best
                is DnrAction.Redirect, is DnrAction.UpgradeScheme -> if (redirect == null) redirect = best
                is DnrAction.AllowAllRequests -> newAllowAll?.put(st.id, best)
                else -> {}
            }
            record(st, best, tabId, isMainFrame)
        }
        if (newAllowAll != null) { if (newAllowAll.isEmpty()) tabAllowAll.remove(tabId) else tabAllowAll[tabId] = newAllowAll }
        if (block != null) return if (isMainFrame) blockedPage(url) else Intercept.Block
        val r = redirect ?: return Intercept.Pass
        val target = if (r.action is DnrAction.UpgradeScheme) url.replaceFirst("http://", "https://") else DnrEngine.redirectTarget(r, url) ?: return Intercept.Pass
        if (target.startsWith("extension:")) {
            val st = states[r.extensionId] ?: return Intercept.Pass
            val f = st.pkg.file(target.removePrefix("extension:")) ?: return Intercept.Pass
            return Intercept.Serve(mimeOf(f.name), f.readBytes(), headers = mapOf("Access-Control-Allow-Origin" to "*"))
        }
        if (target == url) return Intercept.Pass
        if (isMainFrame) {
            val html = "<!doctype html><meta name=referrer content=no-referrer><script>location.replace(" + JSONObject.quote(target) + ")</script>"
            return Intercept.Serve("text/html", html.toByteArray())
        }
        return Intercept.Pass
    }

    private fun record(st: ExtState, rule: DnrRule, tabId: Int, main: Boolean) {
        val now = System.currentTimeMillis()
        st.matched.addLast(JSONObject().put("tabId", tabId).put("timeStamp", now.toDouble()).put("rule", JSONObject().put("ruleId", rule.id).put("rulesetId", rule.rulesetId)))
        while (st.matched.size > 2000) st.matched.pollFirst()
        if (rule.action is DnrAction.Block || rule.action is DnrAction.Redirect) {
            if (!main) st.blocked.getOrPut(tabId) { AtomicInteger() }.incrementAndGet()
            loop.post { postAction() }
        }
    }

    private fun blockedPage(url: String): Intercept.Serve {
        val safe = url.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
        val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><title>Blocked</title>
<style>body{margin:0;font:16px/1.5 system-ui,sans-serif;background:#0E0F12;color:#E8EAED;display:flex;min-height:100vh;align-items:center;justify-content:center}
main{max-width:420px;padding:24px}h1{font-size:22px;margin:0 0 8px}p{color:#9AA0A6;word-break:break-all}a{color:#5AB0FF}</style></head>
<body><main><h1>Page blocked</h1><p>An extension blocked <b>$safe</b>.</p><p><a href="javascript:history.back()">Go back</a></p></main></body></html>"""
        return Intercept.Serve("text/html", html.toByteArray())
    }

    private fun serveExtension(id: String, url: String, ch: ExtChannel?, isMainFrame: Boolean): Intercept {
        val st = states[id] ?: return Intercept.Serve("text/plain", "Extension not installed".toByteArray(), 404)
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')
        val fromExtension = ch?.kind != ExtChannel.Kind.TAB || isMainFrame || extensionOf(ch.topUrl) == id
        val headers = HashMap<String, String>()
        headers["Cache-Control"] = "no-cache"
        if (!fromExtension) {
            if (st.war.none { it.matches(path) }) return Intercept.Serve("text/plain", "Not accessible".toByteArray(), 403)
            headers["Access-Control-Allow-Origin"] = "*"
        }
        if (isMainFrame && ch != null) ch.topUrl = url
        if (path == "_generated_background_page.html") return Intercept.Serve("text/html", backgroundPage(st).toByteArray(), headers = headers)
        val f = st.pkg.file(path.ifEmpty { "index.html" }) ?: return Intercept.Serve("text/plain", "Not found".toByteArray(), 404, headers)
        return Intercept.Serve(mimeOf(f.name), f.readBytes(), headers = headers)
    }

    private fun backgroundPage(st: ExtState): String {
        val bg = st.pkg.manifest.optJSONObject("background") ?: JSONObject()
        val sb = StringBuilder("<!doctype html><html><head><meta charset=\"utf-8\"></head><body>\n")
        sb.append("<script>self.importScripts=function(){for(var i=0;i<arguments.length;i++){var x=new XMLHttpRequest();x.open('GET',new URL(arguments[i],location.href).href,false);x.send();(0,eval)(x.responseText);}};")
        sb.append("self.skipWaiting=self.skipWaiting||function(){return Promise.resolve()};self.clients=self.clients||{claim:function(){return Promise.resolve()},matchAll:function(){return Promise.resolve([])}};</script>\n")
        val sw = bg.optString("service_worker")
        if (sw.isNotEmpty()) {
            val type = if (bg.optString("type") == "module") " type=\"module\"" else ""
            sb.append("<script").append(type).append(" src=\"/").append(sw.removePrefix("/")).append("\"></script>\n")
        }
        bg.optJSONArray("scripts")?.let { a -> for (i in 0 until a.length()) sb.append("<script src=\"/").append(a.optString(i).removePrefix("/")).append("\"></script>\n") }
        sb.append("</body></html>")
        return sb.toString()
    }

    companion object {
        const val HOST_SUFFIX = ".ext.loupe"
        private val UNKNOWN_TYPES = listOf("script", "xmlhttprequest", "image", "other")

        fun baseUrl(id: String) = "https://" + id + HOST_SUFFIX + "/"

        fun extensionOf(url: String): String? {
            if (!url.startsWith("https://")) return null
            val host = url.substring(8).substringBefore('/').substringBefore(':')
            return if (host.endsWith(HOST_SUFFIX)) host.removeSuffix(HOST_SUFFIX) else null
        }

        fun matchPattern(p: String, url: String): Boolean {
            if (p == "<all_urls>") return url.startsWith("http") || url.startsWith("ws") || url.startsWith("file")
            val m = Regex("^(\\*|https?|wss?|file|ftp)://([^/]*)(/.*)?$").find(p) ?: return false
            val scheme = if (m.groupValues[1] == "*") "https?|wss?" else m.groupValues[1]
            val host = m.groupValues[2]
            val h = when { host == "*" -> "[^/]*"; host.startsWith("*.") -> "(?:[^/]*\\.)?" + Regex.escape(host.substring(2)); else -> Regex.escape(host) }
            val path = (m.groupValues[3].ifEmpty { "/" }).split('*').joinToString(".*") { Regex.escape(it) }
            return Regex("^(?:" + scheme + ")://" + h + "(?::\\d+)?" + path + "$").matches(url)
        }

        /** The declarativeNetRequest resource type of a subresource, or null when it can't be told. */
        fun classify(url: String, accept: String?, secFetchDest: String?): String? {
            when (secFetchDest) {
                "document" -> return "main_frame"
                "iframe", "frame" -> return "sub_frame"
                "script", "worker", "sharedworker", "serviceworker" -> return "script"
                "style" -> return "stylesheet"
                "image" -> return "image"
                "font" -> return "font"
                "audio", "video", "track" -> return "media"
                "object", "embed" -> return "object"
                "report" -> return "ping"
                "empty" -> return "xmlhttprequest"
            }
            if (url.startsWith("ws")) return "websocket"
            val acc = accept ?: ""
            if (acc.startsWith("text/html")) return "sub_frame"
            if (acc.startsWith("text/css")) return "stylesheet"
            if (acc.startsWith("image/")) return "image"
            if (acc.startsWith("application/json")) return "xmlhttprequest"
            val path = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            return when (path.substringAfterLast('.', "").lowercase()) {
                "js", "mjs" -> "script"
                "css" -> "stylesheet"
                "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "avif", "bmp" -> "image"
                "woff", "woff2", "ttf", "otf", "eot" -> "font"
                "mp4", "webm", "mp3", "m4a", "ogg", "m3u8", "mpd", "wav", "aac", "m4s" -> "media"
                "json", "xml" -> "xmlhttprequest"
                "html", "htm" -> "sub_frame"
                else -> null
            }
        }

        fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
            "js", "mjs" -> "text/javascript"
            "json" -> "application/json"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "mp3" -> "audio/mpeg"
            "mp4" -> "video/mp4"
            "xml" -> "text/xml"
            "wasm" -> "application/wasm"
            else -> "text/plain"
        }
    }
}
