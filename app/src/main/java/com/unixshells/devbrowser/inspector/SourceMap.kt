package com.unixshells.devbrowser.inspector

import org.json.JSONObject

/** A decoded source map (v3, no index maps): original files and position mapping. */
class SourceMap(json: JSONObject, mapUrl: String) {
    class Segment(val genLine: Int, val genCol: Int, val src: Int, val line: Int, val col: Int)

    val sources: List<String>
    val contents: List<String?>
    /** Segments sorted by generated position. */
    private val segments = ArrayList<Segment>()

    init {
        val root = json.optString("sourceRoot", "")
        val srcs = json.arr("sources").strings()
        sources = srcs.map { resolve(mapUrl, if (root.isNotEmpty() && !it.contains("://")) root.trimEnd('/') + "/" + it else it) }
        val sc = json.optJSONArray("sourcesContent")
        contents = srcs.indices.map { i -> sc?.let { if (it.isNull(i)) null else it.optString(i) } }
        decode(json.optString("mappings"))
    }

    private fun decode(mappings: String) {
        var genLine = 0; var src = 0; var line = 0; var col = 0
        var i = 0
        val n = mappings.length
        while (i < n) {
            var genCol = 0
            while (i < n && mappings[i] != ';') {
                val fields = IntArray(5); var count = 0
                while (i < n && mappings[i] != ',' && mappings[i] != ';') {
                    var value = 0; var shift = 0; var cont: Boolean
                    do {
                        val digit = B64.indexOf(mappings[i++])
                        cont = digit and 32 != 0
                        value += (digit and 31) shl shift
                        shift += 5
                    } while (cont && i < n)
                    val v = if (value and 1 == 1) -(value shr 1) else value shr 1
                    if (count < 5) fields[count] = v
                    count++
                }
                if (count > 0) {
                    genCol += fields[0]
                    if (count >= 4) {
                        src += fields[1]; line += fields[2]; col += fields[3]
                        segments += Segment(genLine, genCol, src, line, col)
                    }
                }
                if (i < n && mappings[i] == ',') i++
            }
            if (i < n && mappings[i] == ';') { i++; genLine++ }
        }
    }

    /** Original (source index, line, col) for a generated position. */
    fun toOriginal(genLine: Int, genCol: Int): Segment? {
        var best: Segment? = null
        var lo = 0; var hi = segments.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = segments[mid]
            if (s.genLine < genLine || (s.genLine == genLine && s.genCol <= genCol)) { best = s; lo = mid + 1 } else hi = mid - 1
        }
        return if (best?.genLine == genLine) best else segments.firstOrNull { it.genLine == genLine } ?: best
    }

    /** First generated position for an original line, for setting breakpoints. */
    fun toGenerated(src: Int, line: Int): Segment? =
        segments.filter { it.src == src && it.line == line }.minWithOrNull(compareBy({ it.genLine }, { it.genCol }))
            ?: segments.filter { it.src == src && it.line > line }.minWithOrNull(compareBy({ it.line }, { it.genLine }, { it.genCol }))

    companion object {
        private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        fun resolve(base: String, rel: String): String = try {
            if (rel.startsWith("webpack://") || rel.contains("://")) rel else java.net.URI(base).resolve(rel.replace(" ", "%20")).toString()
        } catch (e: Exception) { rel }
    }
}
