package com.unixshells.devbrowser.inspector.ui

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import com.unixshells.devbrowser.ui.Pal

enum class Lang { JS, CSS, HTML, PLAIN }

/** Line-at-a-time syntax colouring, carrying block-comment state between lines. */
object Highlight {
    fun langFor(nameOrMime: String): Lang {
        val s = nameOrMime.lowercase().substringBefore('?')
        return when {
            s.contains("javascript") || s.contains("json") || s.contains("typescript") ||
                Regex("\\.(m?js|cjs|jsx|tsx?|json|map)$").containsMatchIn(s) -> Lang.JS
            s.contains("css") || Regex("\\.(s?css|less)$").containsMatchIn(s) -> Lang.CSS
            s.contains("html") || s.contains("xml") || s.contains("svg") ||
                Regex("\\.(html?|vue|svelte|xml|svg)$").containsMatchIn(s) -> Lang.HTML
            else -> Lang.PLAIN
        }
    }

    private val KEYWORDS = setOf("var", "let", "const", "function", "return", "if", "else", "for", "while", "do",
        "switch", "case", "break", "continue", "new", "delete", "typeof", "instanceof", "in", "of", "class",
        "extends", "super", "this", "null", "undefined", "true", "false", "try", "catch", "finally", "throw",
        "async", "await", "yield", "import", "export", "from", "default", "void", "static", "get", "set",
        "interface", "type", "enum", "implements", "private", "public", "protected", "readonly", "as", "debugger")

    /** Whether each line starts inside a block comment. */
    fun commentStates(lines: List<String>, lang: Lang): BooleanArray {
        val out = BooleanArray(lines.size)
        if (lang != Lang.JS && lang != Lang.CSS && lang != Lang.HTML) return out
        val open = if (lang == Lang.HTML) "<!--" else "/*"
        val close = if (lang == Lang.HTML) "-->" else "*/"
        var inC = false
        for (i in lines.indices) {
            out[i] = inC
            val l = lines[i]
            var p = 0
            while (true) {
                if (inC) { val e = l.indexOf(close, p); if (e < 0) break; inC = false; p = e + close.length }
                else { val s = l.indexOf(open, p); if (s < 0) break; inC = true; p = s + open.length }
            }
        }
        return out
    }

    fun line(text: String, lang: Lang, inComment: Boolean): CharSequence = when (lang) {
        Lang.JS -> js(text, inComment)
        Lang.CSS -> css(text, inComment)
        Lang.HTML -> html(text, inComment)
        Lang.PLAIN -> text
    }

    private fun SpannableStringBuilder.color(start: Int, end: Int, c: Int) {
        if (end > start) setSpan(ForegroundColorSpan(c), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun stringEnd(s: String, from: Int, q: Char): Int {
        var j = from + 1
        while (j < s.length && s[j] != q) { if (s[j] == '\\') j++; j++ }
        return (j + 1).coerceAtMost(s.length)
    }

    fun js(s: String, inComment: Boolean): CharSequence {
        val b = SpannableStringBuilder(s)
        var i = 0
        if (inComment) {
            val e = s.indexOf("*/")
            i = if (e < 0) s.length else e + 2
            b.color(0, i, Pal.COMMENT)
        }
        while (i < s.length) {
            val c = s[i]
            when {
                c == '/' && s.startsWith("//", i) -> { b.color(i, s.length, Pal.COMMENT); return b }
                c == '/' && s.startsWith("/*", i) -> {
                    val e = s.indexOf("*/", i + 2).let { if (it < 0) s.length else it + 2 }
                    b.color(i, e, Pal.COMMENT); i = e
                }
                c == '"' || c == '\'' || c == '`' -> { val e = stringEnd(s, i, c); b.color(i, e, Pal.STRING); i = e }
                c.isDigit() && (i == 0 || !(s[i - 1].isLetterOrDigit() || s[i - 1] == '_' || s[i - 1] == '$')) -> {
                    var e = i + 1
                    while (e < s.length && (s[e].isLetterOrDigit() || s[e] == '.' || s[e] == '_')) e++
                    b.color(i, e, Pal.NUMBER); i = e
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    var e = i + 1
                    while (e < s.length && (s[e].isLetterOrDigit() || s[e] == '_' || s[e] == '$')) e++
                    val word = s.substring(i, e)
                    var k = e
                    while (k < s.length && s[k] == ' ') k++
                    when {
                        word in KEYWORDS && (i == 0 || s[i - 1] != '.') -> b.color(i, e, Pal.KEYWORD)
                        k < s.length && s[k] == '(' -> b.color(i, e, Pal.FUNC)
                        i > 0 && s[i - 1] == '.' -> b.color(i, e, Pal.ATTR)
                    }
                    i = e
                }
                else -> i++
            }
        }
        return b
    }

    fun css(s: String, inComment: Boolean): CharSequence {
        val b = SpannableStringBuilder(s)
        var i = 0
        if (inComment) {
            val e = s.indexOf("*/")
            i = if (e < 0) s.length else e + 2
            b.color(0, i, Pal.COMMENT)
        }
        val colon = s.indexOf(':', i)
        val brace = s.indexOf('{', i)
        val isDecl = colon >= 0 && (brace < 0 || colon < brace) && !s.trimStart().startsWith("@") &&
            !(s.substring(i).trimStart().let { it.startsWith("&") || it.startsWith(":") || it.startsWith("a:") })
        if (!isDecl && brace >= 0) {
            val start = s.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(i)
            b.color(start, brace, if (s.trimStart().startsWith("@")) Pal.KEYWORD else Pal.TAG)
        } else if (isDecl) {
            val start = s.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(i)
            b.color(start, colon, Pal.PROP)
            var j = colon + 1
            while (j < s.length) {
                val c = s[j]
                when {
                    s.startsWith("/*", j) -> { val e = s.indexOf("*/", j).let { if (it < 0) s.length else it + 2 }; b.color(j, e, Pal.COMMENT); j = e }
                    c == '"' || c == '\'' -> { val e = stringEnd(s, j, c); b.color(j, e, Pal.STRING); j = e }
                    c == '#' || c.isDigit() || (c == '-' && j + 1 < s.length && s[j + 1].isDigit()) -> {
                        var e = j + 1
                        while (e < s.length && (s[e].isLetterOrDigit() || s[e] == '.' || s[e] == '%')) e++
                        b.color(j, e, Pal.NUMBER); j = e
                    }
                    s.startsWith("!important", j) -> { b.color(j, j + 10, Pal.KEYWORD); j += 10 }
                    else -> j++
                }
            }
        } else if (s.trimStart().startsWith("@")) {
            b.color(0, s.length, Pal.KEYWORD)
        }
        return b
    }

    private val TAG_RE = Regex("</?[A-Za-z][\\w:-]*|/?>")
    private val ATTR_RE = Regex("([\\w:@.#-]+)(\\s*=\\s*)(\"[^\"]*\"?|'[^']*'?|[^\\s>]+)?")

    fun html(s: String, inComment: Boolean): CharSequence {
        val b = SpannableStringBuilder(s)
        var i = 0
        if (inComment) {
            val e = s.indexOf("-->")
            i = if (e < 0) s.length else e + 3
            b.color(0, i, Pal.COMMENT)
        }
        while (i < s.length) {
            val lt = s.indexOf('<', i)
            if (lt < 0) break
            if (s.startsWith("<!--", lt)) {
                val e = s.indexOf("-->", lt).let { if (it < 0) s.length else it + 3 }
                b.color(lt, e, Pal.COMMENT); i = e; continue
            }
            val gt = s.indexOf('>', lt).let { if (it < 0) s.length else it + 1 }
            val m = TAG_RE.find(s, lt)
            if (m == null || m.range.first != lt) { i = lt + 1; continue }
            b.color(lt, m.range.last + 1, Pal.TAG)
            ATTR_RE.findAll(s.substring(m.range.last + 1, gt)).forEach { a ->
                val off = m.range.last + 1
                b.color(off + a.groups[1]!!.range.first, off + a.groups[1]!!.range.last + 1, Pal.ATTR)
                a.groups[3]?.let { v -> b.color(off + v.range.first, off + v.range.last + 1, Pal.ATTR_VALUE) }
            }
            val close = s.lastIndexOf('>', gt - 1)
            if (close >= lt && gt <= s.length) b.color(if (gt >= 2 && s[gt - 2] == '/') gt - 2 else close, gt, Pal.TAG)
            i = gt
        }
        return b
    }
}
