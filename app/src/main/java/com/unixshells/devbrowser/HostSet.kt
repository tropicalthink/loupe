package com.unixshells.devbrowser

/**
 * An immutable set of host names, stored as sorted 64-bit hashes so that a list of ~100k
 * domains costs under a megabyte and a lookup allocates nothing.
 */
class HostSet private constructor(private val hashes: LongArray) {
    val size: Int get() = hashes.size

    operator fun contains(host: String): Boolean = hashes.binarySearch(hash(host)) >= 0

    companion object {
        val EMPTY = HostSet(LongArray(0))

        fun of(hosts: Sequence<String>): HostSet {
            val sorted = hosts.map { hash(it) }.toList().toLongArray().also { it.sort() }
            var n = 0
            for (i in sorted.indices) if (i == 0 || sorted[i] != sorted[i - 1]) sorted[n++] = sorted[i]
            return HostSet(sorted.copyOf(n))
        }

        /**
         * Host names from a hosts file ("0.0.0.0 ads.example.com") or a plain domain list.
         * Comments, local names and anything that is not a dotted host name are skipped.
         */
        fun parse(lines: Sequence<String>): Sequence<String> = lines.mapNotNull { raw ->
            val parts = raw.substringBefore('#').trim().split(' ', '\t').filter { it.isNotEmpty() }
            val host = when {
                parts.size == 1 -> parts[0]
                parts.size >= 2 && (parts[0] == "0.0.0.0" || parts[0] == "127.0.0.1") -> parts[1]
                else -> return@mapNotNull null
            }.lowercase().trimEnd('.')
            host.takeIf { h ->
                '.' in h && h != "0.0.0.0" && !h.startsWith("localhost.") && !h.endsWith(".local") &&
                    h.any { it in 'a'..'z' } && h.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }
            }
        }

        /** FNV-1a over the lower-cased name. */
        private fun hash(host: String): Long {
            var h = -0x340d631b7bdddcdbL
            for (c in host) {
                val ch = if (c in 'A'..'Z') c + 32 else c
                h = (h xor ch.code.toLong()) * 0x100000001b3L
            }
            return h
        }
    }
}
