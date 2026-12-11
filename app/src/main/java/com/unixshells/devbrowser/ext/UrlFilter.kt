package com.unixshells.devbrowser.ext

/**
 * Chrome's declarativeNetRequest `urlFilter` syntax: `||` domain anchor, `|` start/end
 * anchors, `*` wildcard and `^` separator. Compiled to a regex on first use.
 */
class UrlFilter(val pattern: String, private val caseSensitive: Boolean = false) {
    private val regex: Regex by lazy {
        Regex(toRegex(pattern), if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
    }

    fun matches(url: String): Boolean = regex.containsMatchIn(url)

    companion object {
        private const val SEPARATOR = "(?:[^a-zA-Z0-9_\\-.%]|$)"
        private val COMMON = setOf("http", "https", "www", "com", "net", "org", "js", "html", "php", "cdn", "static")

        fun isTokenChar(c: Char) = c in 'a'..'z' || c in '0'..'9' || c == '%'

        fun toRegex(p: String): String {
            var s = p
            var left = false; var domain = false; var right = false
            if (s.startsWith("||")) { domain = true; s = s.substring(2) }
            else if (s.startsWith("|")) { left = true; s = s.substring(1) }
            if (s.endsWith("|")) { right = true; s = s.dropLast(1) }
            val sb = StringBuilder()
            if (domain) sb.append("^[a-zA-Z][a-zA-Z0-9+.\\-]*://(?:[^/?#@]*@)?(?:[^/?#]*\\.)?")
            else if (left) sb.append('^')
            for (c in s) when {
                c == '*' -> sb.append(".*")
                c == '^' -> sb.append(SEPARATOR)
                c.isLetterOrDigit() -> sb.append(c)
                else -> sb.append('\\').append(c)
            }
            if (right) sb.append('$')
            return sb.toString()
        }

        /**
         * The best literal token in [p] that must appear as a whole token in any URL it
         * matches, for indexing. Null when no token is bounded on both sides.
         */
        fun indexToken(p: String): String? {
            var s = p.lowercase()
            var leftAnchored = false; var rightAnchored = false
            if (s.startsWith("||")) { leftAnchored = true; s = s.substring(2) }
            else if (s.startsWith("|")) { leftAnchored = true; s = s.substring(1) }
            if (s.endsWith("|")) { rightAnchored = true; s = s.dropLast(1) }
            var best: String? = null
            var i = 0
            while (i < s.length) {
                if (!isTokenChar(s[i])) { i++; continue }
                val start = i
                while (i < s.length && isTokenChar(s[i])) i++
                val leftOk = if (start == 0) leftAnchored else s[start - 1] != '*'
                val rightOk = if (i == s.length) rightAnchored else s[i] != '*'
                if (!leftOk || !rightOk) continue
                val tok = s.substring(start, i)
                if (best == null || score(tok) > score(best)) best = tok
            }
            return best
        }

        private fun score(t: String) = (if (t in COMMON) 0 else 100) + t.length

        /** Splits a URL into the same tokens [indexToken] produces. */
        fun tokens(url: String): Set<String> {
            val out = HashSet<String>()
            val s = url.lowercase()
            var i = 0
            while (i < s.length) {
                if (!isTokenChar(s[i])) { i++; continue }
                val start = i
                while (i < s.length && isTokenChar(s[i])) i++
                out += s.substring(start, i)
            }
            return out
        }
    }
}
