package com.unixshells.devbrowser.inspector

import org.json.JSONObject
import java.util.concurrent.Executors

class ClassStat(val name: String, val count: Int, val size: Long)

/** A heap snapshot reduced to what the Memory panel shows: objects grouped by constructor. */
class HeapSummary(val totalSize: Long, val nodeCount: Int, val detachedNodes: Int, val classes: List<ClassStat>)

/**
 * Reads a V8 heap snapshot as it streams in, keeping only node records and the string table.
 * A snapshot is tens of megabytes of JSON, far too much to build as a tree on a phone, so the
 * chunks are scanned once and dropped: the header is parsed, the "nodes" integers are collected,
 * everything up to "strings" (edges, locations, samples) is skipped.
 */
class HeapSnapshotParser {
    private enum class State { HEADER, NODES, SKIP, STRINGS, DONE }
    private var state = State.HEADER
    private val header = StringBuilder()
    private var meta = JSONObject()
    private var ints = IntArray(1 shl 16)
    private var intCount = 0
    private var number = 0L
    private var inNumber = false
    private var tail = ""
    private val strings = ArrayList<String>()
    private val current = StringBuilder()
    private var inString = false
    private var escape = false
    private var unicode = -1
    private var unicodeValue = 0

    fun feed(chunk: String) {
        var text = chunk
        var from = 0
        if (state == State.HEADER) {
            header.append(chunk)
            val at = header.indexOf("\"nodes\":[")
            if (at < 0) return
            meta = JSONObject(header.substring(0, at).trimEnd().trimEnd(',') + "}").obj("snapshot")?.obj("meta") ?: JSONObject()
            text = header.substring(at + 9)
            header.setLength(0)
            state = State.NODES
        }
        if (state == State.NODES) from = readInts(text, from)
        if (state == State.SKIP) {
            val joined = tail + text.substring(from)
            val at = joined.indexOf("\"strings\":[")
            if (at < 0) { tail = joined.takeLast(12); return }
            text = joined; from = at + 11; tail = ""
            state = State.STRINGS
        }
        if (state == State.STRINGS) readStrings(text, from)
    }

    private fun readInts(text: String, start: Int): Int {
        var i = start
        while (i < text.length) {
            val c = text[i++]
            if (c in '0'..'9') { number = number * 10 + (c - '0'); inNumber = true; continue }
            if (inNumber) {
                if (intCount == ints.size) ints = ints.copyOf(ints.size * 2)
                ints[intCount++] = number.toInt()
                number = 0; inNumber = false
            }
            if (c == ']') { state = State.SKIP; return i }
        }
        return i
    }

    private fun readStrings(text: String, start: Int) {
        var i = start
        while (i < text.length) {
            val c = text[i++]
            when {
                !inString -> if (c == '"') inString = true else if (c == ']') { state = State.DONE; return }
                unicode >= 0 -> {
                    unicodeValue = unicodeValue * 16 + Character.digit(c, 16).coerceAtLeast(0)
                    if (++unicode == 4) { current.append(unicodeValue.toChar()); unicode = -1 }
                }
                escape -> {
                    escape = false
                    when (c) {
                        'n' -> current.append('\n'); 't' -> current.append('\t'); 'r' -> current.append('\r')
                        'b' -> current.append('\b'); 'f' -> current.append(12.toChar())
                        'u' -> { unicode = 0; unicodeValue = 0 }
                        else -> current.append(c)
                    }
                }
                c == '\\' -> escape = true
                c == '"' -> { strings += current.toString(); current.setLength(0); inString = false }
                else -> current.append(c)
            }
        }
    }

    fun finish(): HeapSummary {
        val fields = meta.arr("node_fields").strings()
        val types = meta.optJSONArray("node_types")?.optJSONArray(0)?.strings() ?: emptyList()
        val width = fields.size
        val typeAt = fields.indexOf("type"); val nameAt = fields.indexOf("name"); val sizeAt = fields.indexOf("self_size")
        val detachedAt = fields.indexOf("detachedness")
        if (width == 0 || typeAt < 0 || nameAt < 0 || sizeAt < 0) return HeapSummary(0, 0, 0, emptyList())
        class Agg { var count = 0; var size = 0L }
        val byName = HashMap<String, Agg>()
        var total = 0L
        var detached = 0
        val count = intCount / width
        for (n in 0 until count) {
            val base = n * width
            val size = ints[base + sizeAt].toLong()
            val name = when (val type = types.getOrNull(ints[base + typeAt]) ?: "") {
                "object", "native" -> (strings.getOrNull(ints[base + nameAt]) ?: "(unknown)").let { if (it.startsWith("system / ")) "(system)" else it }
                "string", "concatenated string", "sliced string" -> "(string)"
                "code" -> "(compiled code)"
                "hidden", "synthetic", "object shape", "symbol" -> "(system)"
                "number", "bigint" -> "(number)"
                "" -> "(unknown)"
                else -> "($type)"
            }
            val a = byName.getOrPut(name) { Agg() }
            a.count++; a.size += size
            total += size
            if (detachedAt >= 0 && ints[base + detachedAt] == 2) detached++
        }
        return HeapSummary(total, count, detached, byName.map { ClassStat(it.key, it.value.count, it.value.size) }.sortedByDescending { it.size })
    }
}

/** JS heap usage, garbage collection and heap snapshots for the native Memory panel. */
class MemoryModel(private val session: InspectorSession) {
    val changed = Signal()
    var usedSize = 0L
        private set
    var totalSize = 0L
        private set
    var snapshot: HeapSummary? = null
        private set
    /** The snapshot before [snapshot], for showing what grew in between. */
    var previous: HeapSummary? = null
        private set
    var taking = false
        private set
    /** 0..1 while a snapshot is being taken. */
    var progress = 0f
        private set
    var error: String? = null
        private set
    private var parser: HeapSnapshotParser? = null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "heap-snapshot").apply { isDaemon = true } }

    fun refreshUsage() {
        session.send("Runtime.getHeapUsage") { r ->
            if (r.cdpError() != null) return@send
            usedSize = r.result().optLong("usedSize"); totalSize = r.result().optLong("totalSize")
            changed.emit()
        }
    }

    fun collectGarbage(done: () -> Unit = {}) {
        session.send("HeapProfiler.collectGarbage") { refreshUsage(); done() }
    }

    fun takeSnapshot() {
        if (taking) return
        taking = true; progress = 0f; error = null
        val p = HeapSnapshotParser()
        parser = p
        changed.emit()
        session.send("HeapProfiler.enable")
        session.send("HeapProfiler.takeHeapSnapshot", jsonOf("reportProgress" to true)) { r ->
            parser = null
            val failed = r.cdpError()
            // Chunks were queued on the worker in arrival order, so this runs after the last one.
            worker.execute {
                val result = try { if (failed == null) p.finish() else null } catch (e: Exception) { null }
                session.runOnUi {
                    taking = false
                    if (result == null || result.nodeCount == 0) error = failed ?: "Couldn't read the snapshot"
                    else { previous = snapshot; snapshot = result }
                    changed.emit()
                    refreshUsage()
                }
            }
        }
    }

    fun onEvent(method: String, p: JSONObject) {
        when (method) {
            "HeapProfiler.addHeapSnapshotChunk" -> {
                val target = parser ?: return
                val chunk = p.optString("chunk")
                worker.execute { try { target.feed(chunk) } catch (e: Exception) { /* finish() reports the failure */ } }
            }
            "HeapProfiler.reportHeapSnapshotProgress" -> {
                val total = p.optInt("total")
                if (total > 0) { progress = p.optInt("done").toFloat() / total; changed.emit() }
            }
        }
    }

    fun close() { worker.shutdown() }
}
