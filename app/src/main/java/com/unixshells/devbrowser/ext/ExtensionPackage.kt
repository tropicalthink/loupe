package com.unixshells.devbrowser.ext

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipInputStream

/** An unpacked WebExtension on disk. */
class ExtensionPackage(val dir: File) {
    val manifest: JSONObject = JSONObject(File(dir, "manifest.json").readText().removePrefix(BOM))
    private val messages: JSONObject? = loadMessages()

    private val rawName get() = manifest.optString("name")
    val id: String = manifest.optString("key").ifEmpty { null }?.let { idFromKey(it) } ?: idFromName(rawName)
    val name: String get() = localize(rawName)
    val shortName: String get() = localize(manifest.optString("short_name").ifEmpty { rawName })
    val description: String get() = localize(manifest.optString("description"))
    val version: String get() = manifest.optString("version")
    val manifestVersion get() = manifest.optInt("manifest_version", 2)

    /** Static DNR rulesets: (id, path, enabled by default). */
    val rulesets: List<Triple<String, String, Boolean>> get() =
        manifest.optJSONObject("declarative_net_request")?.optJSONArray("rule_resources")?.let { a ->
            (0 until a.length()).map { a.getJSONObject(it) }.map { Triple(it.optString("id"), it.optString("path"), it.optBoolean("enabled")) }
        } ?: emptyList()

    /** The largest icon declared in the manifest. */
    fun iconFile(): File? {
        val icons = manifest.optJSONObject("icons") ?: manifest.optJSONObject("action")?.optJSONObject("default_icon") ?: return null
        val best = icons.keys().asSequence().maxByOrNull { it.toIntOrNull() ?: 0 } ?: return null
        return file(icons.optString(best))
    }

    /** A file inside the package, refusing paths that escape it. */
    fun file(path: String): File? {
        val f = File(dir, path.removePrefix("/").substringBefore('?').substringBefore('#'))
        return if (f.canonicalPath.startsWith(dir.canonicalPath + File.separator) && f.isFile) f else null
    }

    fun localize(s: String): String {
        if (!s.startsWith("__MSG_") || !s.endsWith("__")) return s
        val key = s.removePrefix("__MSG_").removeSuffix("__")
        val m = messages ?: return key
        val entry = m.optJSONObject(key) ?: m.keys().asSequence().firstOrNull { it.equals(key, ignoreCase = true) }?.let { m.optJSONObject(it) }
        return entry?.optString("message") ?: key
    }

    /** The whole messages.json for the chosen locale, for chrome.i18n. */
    fun messagesJson(): String = messages?.toString() ?: "{}"

    private fun loadMessages(): JSONObject? {
        val locales = File(dir, "_locales")
        if (!locales.isDirectory) return null
        val loc = Locale.getDefault()
        val candidates = listOf(loc.language + "_" + loc.country, loc.language, manifest.optString("default_locale"), "en")
        for (c in candidates) {
            val f = File(locales, "$c/messages.json")
            if (c.isNotEmpty() && f.isFile) return try { JSONObject(f.readText()) } catch (e: Exception) { null }
        }
        return null
    }

    companion object {
        private val BOM = 65279.toChar().toString()

        /** Chrome's extension id: the first 128 bits of SHA-256(public key) written with a-p. */
        fun idFromKey(base64Key: String): String? = try {
            hashId(Base64.getMimeDecoder().decode(base64Key))
        } catch (e: Exception) { null }

        fun idFromName(name: String): String = hashId(("loupe:" + name).toByteArray())

        private fun hashId(bytes: ByteArray): String {
            val d = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder()
            for (i in 0 until 16) {
                val b = d[i].toInt() and 0xff
                sb.append('a' + (b shr 4)).append('a' + (b and 0xf))
            }
            return sb.toString()
        }

        /**
         * The developer public key a CRX was signed with; Chrome derives the extension id
         * from it. CRX3 headers are protobuf: proofs in fields 2/3, the signed crx_id in 10000.
         */
        fun crxPublicKey(bytes: ByteArray): ByteArray? {
            if (bytes.size < 16 || String(bytes, 0, 4, Charsets.US_ASCII) != "Cr24") return null
            fun le(off: Int) = (bytes[off].toInt() and 0xff) or ((bytes[off + 1].toInt() and 0xff) shl 8) or
                ((bytes[off + 2].toInt() and 0xff) shl 16) or ((bytes[off + 3].toInt() and 0xff) shl 24)
            if (le(4) == 2) return bytes.copyOfRange(16, 16 + le(8))
            if (le(4) != 3) return null
            val header = bytes.copyOfRange(12, 12 + le(8))
            val keys = ArrayList<ByteArray>()
            var crxId: ByteArray? = null
            forEachField(header) { field, value ->
                when (field) {
                    2, 3 -> forEachField(value) { f, v -> if (f == 1) keys += v }
                    10000 -> forEachField(value) { f, v -> if (f == 1) crxId = v }
                }
            }
            val id = crxId ?: return keys.firstOrNull()
            return keys.firstOrNull { MessageDigest.getInstance("SHA-256").digest(it).copyOfRange(0, 16).contentEquals(id) } ?: keys.firstOrNull()
        }

        /** Calls [cb] with each length-delimited field of a protobuf message. */
        private fun forEachField(b: ByteArray, cb: (Int, ByteArray) -> Unit) {
            var i = 0
            fun varint(): Long { var r = 0L; var s = 0; while (i < b.size) { val x = b[i++].toInt() and 0xff; r = r or ((x and 0x7f).toLong() shl s); if (x < 0x80) break; s += 7 }; return r }
            while (i < b.size) {
                val tag = varint()
                val field = (tag ushr 3).toInt()
                when ((tag and 7).toInt()) {
                    0 -> varint()
                    1 -> i += 8
                    5 -> i += 4
                    2 -> { val len = varint().toInt(); if (len < 0 || i + len > b.size) return; cb(field, b.copyOfRange(i, i + len)); i += len }
                    else -> return
                }
            }
        }

        /** Strips a CRX2/CRX3 header, leaving the zip. Zips pass through unchanged. */
        fun crxToZip(bytes: ByteArray): ByteArray {
            if (bytes.size < 16 || String(bytes, 0, 4, Charsets.US_ASCII) != "Cr24") return bytes
            fun le(off: Int) = (bytes[off].toInt() and 0xff) or ((bytes[off + 1].toInt() and 0xff) shl 8) or
                ((bytes[off + 2].toInt() and 0xff) shl 16) or ((bytes[off + 3].toInt() and 0xff) shl 24)
            val start = when (le(4)) {
                3 -> 12 + le(8)
                2 -> 16 + le(8) + le(12)
                else -> throw IllegalArgumentException("Unsupported CRX version ${le(4)}")
            }
            return bytes.copyOfRange(start, bytes.size)
        }

        /** Unzips [zip] into [dest]; the manifest may sit in a single top-level folder. */
        fun unzip(zip: ByteArray, dest: File): File {
            dest.mkdirs()
            val root = dest.canonicalPath + File.separator
            ZipInputStream(ByteArrayInputStream(zip)).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val out = File(dest, e.name)
                    if (!out.canonicalPath.startsWith(root)) throw SecurityException("Bad path in archive: ${e.name}")
                    if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { zin.copyTo(it) } }
                }
            }
            if (File(dest, "manifest.json").isFile) return dest
            val only = dest.listFiles()?.singleOrNull { it.isDirectory && File(it, "manifest.json").isFile }
            return only ?: throw IllegalArgumentException("No manifest.json in the archive")
        }
    }
}
