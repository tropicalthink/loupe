package com.unixshells.devbrowser

import android.os.Bundle
import android.os.Parcel
import java.io.File

/**
 * Persists each tab's WebView state (back/forward list, scroll position, form data) so a
 * restored tab comes back with its history, not just its last URL.
 *
 * A marshalled Parcel is only readable by the OS build that wrote it, so the file carries a
 * [fingerprint] and is ignored when it differs. Callers always have the URL to fall back on.
 */
object SessionState {
    private const val MAGIC = 0x4C535331 // "LSS1"

    class Entry(val url: String, val state: Bundle?)

    fun write(file: File, fingerprint: String, entries: List<Entry>) {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInt(MAGIC)
            parcel.writeString(fingerprint)
            parcel.writeInt(entries.size)
            for (e in entries) {
                parcel.writeString(e.url)
                parcel.writeBundle(e.state)
            }
            val tmp = File(file.path + ".tmp")
            tmp.writeBytes(parcel.marshall())
            if (!tmp.renameTo(file)) tmp.delete()
        } catch (e: Exception) {
            file.delete()
        } finally {
            parcel.recycle()
        }
    }

    /** Returns the saved entries, or an empty list when the file is missing, foreign or corrupt. */
    fun read(file: File, fingerprint: String): List<Entry> {
        if (!file.isFile) return emptyList()
        val parcel = Parcel.obtain()
        return try {
            val bytes = file.readBytes()
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            if (parcel.readInt() != MAGIC || parcel.readString() != fingerprint) return emptyList()
            val count = parcel.readInt()
            if (count !in 0..10_000) return emptyList()
            List(count) {
                val url = parcel.readString() ?: return emptyList()
                val state = parcel.readBundle(SessionState::class.java.classLoader)
                state?.keySet() // unparcel now, so a corrupt bundle fails here and not in WebView
                Entry(url, state)
            }
        } catch (e: Exception) {
            emptyList()
        } finally {
            parcel.recycle()
        }
    }
}
