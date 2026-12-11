package com.unixshells.devbrowser.inspector

import org.json.JSONObject

/** A file shown in Sources: a loaded script, or an original file from its source map. */
class SourceFile(
    val url: String,
    val scriptId: String?,
    val map: SourceMap?,
    val mapIndex: Int,
    val generatedUrl: String?,
    val generatedScriptId: String?,
) {
    val isOriginal get() = map != null
    val name get() = url.substringBefore('?').substringAfterLast('/').ifEmpty { url }
    val folder: String get() {
        val noScheme = url.substringAfter("://", url)
        return noScheme.substringBeforeLast('/', "")
    }
}

class Scope(val type: String, val name: String?, val obj: RemoteObj)
class Frame(val id: String, val functionName: String, val scriptId: String, val line: Int, val column: Int,
            val url: String, val scopes: List<Scope>, val thisObj: RemoteObj?)
class Breakpoint(val file: SourceFile, val line: Int, val column: Int?, var cdpId: String?, var resolved: Boolean)

/** Scripts, source maps, breakpoints and pause state for one tab. */
class DebuggerModel(private val session: InspectorSession) {
    private val scripts = HashMap<String, JSONObject>() // scriptId -> scriptParsed params
    private val maps = HashMap<String, SourceMap>()     // script url -> map
    val files = LinkedHashMap<String, SourceFile>()
    val breakpoints = mutableListOf<Breakpoint>()
    var paused = false
        private set
    var frames: List<Frame> = emptyList()
        private set
    var pauseReason = ""
        private set
    var selectedFrameIndex = 0
    var pauseOnExceptions = "none"
        private set
    var breakpointsActive = true
        private set
    val changed = Signal()
    val pauseChanged = Signal()
    private var enabled = false
    private val sourceCache = HashMap<String, String>()

    val selectedFrame: Frame? get() = if (paused) frames.getOrNull(selectedFrameIndex) else null

    fun enable() {
        if (enabled) return
        enabled = true
        session.send("Debugger.enable", jsonOf("maxScriptsCacheSize" to 50_000_000))
        session.send("Debugger.setPauseOnExceptions", jsonOf("state" to pauseOnExceptions))
    }

    fun onEvent(method: String, p: JSONObject) {
        when (method) {
            "Debugger.scriptParsed" -> {
                val url = p.optString("url")
                if (url.isEmpty() || url.startsWith("chrome") || url.startsWith("devtools")) return
                val id = p.optString("scriptId")
                scripts[id] = p
                files[url] = SourceFile(url, id, null, 0, null, null)
                sourceCache.remove(url)
                p.str("sourceMapURL")?.takeIf { it.isNotEmpty() }?.let { loadMap(url, id, it) }
                changed.emit()
            }
            "Debugger.paused" -> {
                paused = true
                pauseReason = p.optString("reason")
                selectedFrameIndex = 0
                frames = p.arr("callFrames").objects().map { f ->
                    val loc = f.obj("location") ?: JSONObject()
                    Frame(f.optString("callFrameId"), f.optString("functionName").ifEmpty { "(anonymous)" },
                        loc.optString("scriptId"), loc.optInt("lineNumber"), loc.optInt("columnNumber"),
                        f.optString("url").ifEmpty { scripts[loc.optString("scriptId")]?.optString("url") ?: "" },
                        f.arr("scopeChain").objects().map { s ->
                            Scope(s.optString("type"), s.str("name"), RemoteObj.parse(s.obj("object")))
                        }, f.obj("this")?.let(RemoteObj::parse))
                }
                session.send("Overlay.setPausedInDebuggerMessage", jsonOf("message" to "Paused in Loupe"))
                pauseChanged.emit()
            }
            "Debugger.resumed" -> {
                paused = false
                frames = emptyList()
                session.send("Overlay.setPausedInDebuggerMessage", JSONObject())
                pauseChanged.emit()
            }
            "Debugger.breakpointResolved" -> {
                breakpoints.firstOrNull { it.cdpId == p.optString("breakpointId") }?.resolved = true
                changed.emit()
            }
        }
    }

    private fun loadMap(scriptUrl: String, scriptId: String, mapUrlRaw: String) {
        val mapUrl = SourceMap.resolve(scriptUrl, mapUrlRaw)
        val onText = { text: String? ->
            if (text != null) try {
                val map = SourceMap(JSONObject(text), if (mapUrl.startsWith("data:")) scriptUrl else mapUrl)
                maps[scriptUrl] = map
                map.sources.forEachIndexed { i, src ->
                    files[src] = SourceFile(src, null, map, i, scriptUrl, scriptId)
                }
                changed.emit()
            } catch (e: Exception) { }
        }
        if (mapUrl.startsWith("data:")) {
            val comma = mapUrl.indexOf(',')
            val meta = mapUrl.substring(0, comma.coerceAtLeast(0))
            val payload = mapUrl.substring(comma + 1)
            onText(if (meta.contains("base64")) String(java.util.Base64.getDecoder().decode(payload)) else java.net.URLDecoder.decode(payload, "UTF-8"))
        } else {
            fetchText(mapUrl, onText)
        }
    }

    /**
     * Loads a source map or original source the way DevTools does: through the browser's
     * network stack on behalf of the frame, without showing up in the page's Network log.
     * Falls back to fetching from the page.
     */
    private fun fetchText(url: String, cb: (String?) -> Unit) {
        val frame = session.mainFrameId ?: return fetchViaPage(url, cb)
        session.send("Network.loadNetworkResource", jsonOf("frameId" to frame, "url" to url,
            "options" to jsonOf("disableCache" to false, "includeCredentials" to true))) { r ->
            val res = r.result().obj("resource")
            val stream = res?.str("stream")
            if (r.cdpError() != null || res?.optBoolean("success") != true || stream == null) return@send fetchViaPage(url, cb)
            val bytes = java.io.ByteArrayOutputStream()
            fun readMore() {
                session.send("IO.read", jsonOf("handle" to stream, "size" to 1_048_576)) { c ->
                    if (c.cdpError() != null) { session.send("IO.close", jsonOf("handle" to stream)); return@send cb(null) }
                    val d = c.result()
                    val data = d.optString("data")
                    if (d.optBoolean("base64Encoded")) bytes.write(java.util.Base64.getDecoder().decode(data))
                    else bytes.write(data.toByteArray())
                    if (d.optBoolean("eof")) {
                        session.send("IO.close", jsonOf("handle" to stream))
                        cb(bytes.toString("UTF-8"))
                    } else readMore()
                }
            }
            readMore()
        }
    }

    private fun fetchViaPage(url: String, cb: (String?) -> Unit) {
        session.send("Runtime.evaluate", jsonOf("expression" to "fetch(" + JSONObject.quote(url) +
            ").then(function(r){return r.ok?r.text():null})", "awaitPromise" to true, "returnByValue" to true,
            "silent" to true)) { r -> cb(r.result().obj("result")?.str("value")) }
    }

    fun source(file: SourceFile, cb: (String?) -> Unit) {
        sourceCache[file.url]?.let { return cb(it) }
        val done = { s: String? -> if (s != null) sourceCache[file.url] = s; cb(s) }
        when {
            file.map != null -> file.map.contents.getOrNull(file.mapIndex)?.let(done) ?: fetchText(file.url, done)
            file.scriptId != null -> session.send("Debugger.getScriptSource", jsonOf("scriptId" to file.scriptId)) {
                done(it.result().str("scriptSource"))
            }
            else -> cb(null)
        }
    }

    /** The file and line to show for a paused frame, using source maps when present. */
    fun locate(frame: Frame): Triple<SourceFile, Int, Int>? {
        val url = scripts[frame.scriptId]?.optString("url") ?: frame.url
        maps[url]?.let { map ->
            map.toOriginal(frame.line, frame.column)?.let { seg ->
                files[map.sources.getOrNull(seg.src) ?: ""]?.let { return Triple(it, seg.line, seg.col) }
            }
        }
        return files[url]?.let { Triple(it, frame.line, frame.column) }
    }

    fun breakpointAt(file: SourceFile, line: Int, column: Int? = null) =
        breakpoints.firstOrNull { it.file.url == file.url && it.line == line && (column == null || it.column == column) }

    /** Toggles a breakpoint at [line] (0-based) of [file]; [column] for pretty-printed code. */
    fun toggleBreakpoint(file: SourceFile, line: Int, column: Int? = null) {
        enable()
        breakpointAt(file, line, column)?.let { removeBreakpoint(it); return }
        val bp = Breakpoint(file, line, column, null, false)
        breakpoints += bp
        val params = if (file.map != null && file.generatedUrl != null) {
            val gen = file.map.toGenerated(file.mapIndex, line)
            if (gen == null) { breakpoints -= bp; changed.emit(); return }
            jsonOf("url" to file.generatedUrl, "lineNumber" to gen.genLine, "columnNumber" to gen.genCol)
        } else {
            jsonOf("url" to file.url, "lineNumber" to line).also { if (column != null) it.put("columnNumber", column) }
        }
        session.send("Debugger.setBreakpointByUrl", params) { r ->
            bp.cdpId = r.result().str("breakpointId")
            bp.resolved = r.result().arr("locations").length() > 0
            changed.emit()
        }
        changed.emit()
    }

    fun removeBreakpoint(bp: Breakpoint) {
        breakpoints -= bp
        bp.cdpId?.let { session.send("Debugger.removeBreakpoint", jsonOf("breakpointId" to it)) }
        changed.emit()
    }

    fun setPauseOnExceptions(state: String) {
        enable()
        pauseOnExceptions = state
        session.send("Debugger.setPauseOnExceptions", jsonOf("state" to state))
        changed.emit()
    }

    fun setBreakpointsActive(active: Boolean) {
        breakpointsActive = active
        session.send("Debugger.setBreakpointsActive", jsonOf("active" to active))
        changed.emit()
    }

    fun resume() = session.send("Debugger.resume")
    fun pause() { enable(); session.send("Debugger.pause") }
    fun stepOver() = session.send("Debugger.stepOver")
    fun stepInto() = session.send("Debugger.stepInto")
    fun stepOut() = session.send("Debugger.stepOut")

    fun selectFrame(i: Int) { selectedFrameIndex = i; pauseChanged.emit() }
}
