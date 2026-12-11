package com.unixshells.devbrowser.inspector

/**
 * Reformats minified JavaScript or CSS for reading and stepping. Each output line remembers
 * the original (line, column) it starts at, so breakpoints and pause locations map across.
 */
class Pretty(val lines: List<String>, private val origins: List<Pair<Int, Int>>) {
    fun originOf(line: Int): Pair<Int, Int> = origins.getOrElse(line) { origins.lastOrNull() ?: (0 to 0) }

    /** The formatted line containing original position (line, col). */
    fun lineFor(line: Int, col: Int): Int {
        var best = 0
        for (i in origins.indices) {
            val (l, c) = origins[i]
            if (l < line || (l == line && c <= col)) best = i else break
        }
        return best
    }
}

object PrettyPrinter {
    /** Heuristic: minified when the average line is very long. */
    fun looksMinified(text: String): Boolean {
        val lines = text.count { it == '\n' } + 1
        return text.length > 2000 && text.length / lines > 250
    }

    fun format(text: String): Pretty {
        val out = ArrayList<String>()
        val origins = ArrayList<Pair<Int, Int>>()
        val cur = StringBuilder()
        var indent = 0
        var paren = 0
        var line = 0; var col = 0
        var startLine = 0; var startCol = 0
        var i = 0
        val n = text.length
        var lastSignificant = ' '

        fun advance(c: Char) { if (c == '\n') { line++; col = 0 } else col++ }
        fun flush() {
            val s = cur.toString().trim()
            if (s.isNotEmpty()) { out += "  ".repeat(indent.coerceAtLeast(0)) + s; origins += startLine to startCol }
            cur.setLength(0)
        }
        fun startIfEmpty() { if (cur.isBlank()) { startLine = line; startCol = col } }
        fun take(len: Int) {
            startIfEmpty()
            for (k in 0 until len) { val c = text[i + k]; cur.append(if (c == '\n') ' ' else c); advance(c) }
            i += len
        }

        while (i < n) {
            val c = text[i]
            when {
                c == '/' && i + 1 < n && text[i + 1] == '/' -> {
                    val end = text.indexOf('\n', i).let { if (it < 0) n else it }
                    take(end - i); flush()
                }
                c == '/' && i + 1 < n && text[i + 1] == '*' -> {
                    val end = text.indexOf("*/", i + 2).let { if (it < 0) n else it + 2 }
                    take(end - i)
                }
                c == '"' || c == '\'' || c == '`' -> {
                    var j = i + 1
                    while (j < n && text[j] != c) { if (text[j] == '\\') j++; j++ }
                    take((j + 1).coerceAtMost(n) - i)
                    lastSignificant = c
                }
                c == '/' && lastSignificant in "(,=:[!&|?{};+-*%<>~^" -> {
                    // Regex literal.
                    var j = i + 1; var inClass = false
                    while (j < n && (text[j] != '/' || inClass) && text[j] != '\n') {
                        if (text[j] == '\\') j++ else if (text[j] == '[') inClass = true else if (text[j] == ']') inClass = false
                        j++
                    }
                    j++
                    while (j < n && text[j].isLetter()) j++
                    take(j.coerceAtMost(n) - i)
                    lastSignificant = 'a'
                }
                c == '{' -> { take(1); flush(); indent++; lastSignificant = c }
                c == '}' -> { flush(); indent--; take(1); lastSignificant = c
                    val next = text.getOrNull(i)
                    if (next != ';' && next != ',' && next != ')' && next != '.') flush() }
                c == ';' -> { take(1); if (paren == 0) flush(); lastSignificant = c }
                c == '(' -> { paren++; take(1); lastSignificant = c }
                c == ')' -> { paren = (paren - 1).coerceAtLeast(0); take(1); lastSignificant = c }
                c == '\n' -> { advance(c); i++; if (paren == 0) flush() else cur.append(' ') }
                c.isWhitespace() -> { if (cur.isNotEmpty() && cur.last() != ' ') cur.append(' '); advance(c); i++ }
                else -> { take(1); lastSignificant = c }
            }
        }
        flush()
        if (out.isEmpty()) { out += ""; origins += 0 to 0 }
        return Pretty(out, origins)
    }
}
