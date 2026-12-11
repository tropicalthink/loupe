package com.unixshells.devbrowser

import android.os.Bundle
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionStateTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.root, "session_state.bin")

    private fun entries() = listOf(
        SessionState.Entry("https://example.com/a", Bundle().apply {
            putByteArray("WEBVIEW_CHROMIUM_STATE", byteArrayOf(1, 2, 3, 4))
        }),
        SessionState.Entry("https://example.com/b", null),
    )

    @Test
    fun roundTripsUrlsAndState() {
        SessionState.write(file(), "build-1", entries())
        val read = SessionState.read(file(), "build-1")
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), read.map { it.url })
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), read[0].state!!.getByteArray("WEBVIEW_CHROMIUM_STATE"))
        assertNull(read[1].state)
    }

    @Test
    fun ignoresStateFromAnotherOsBuild() {
        SessionState.write(file(), "build-1", entries())
        assertTrue(SessionState.read(file(), "build-2").isEmpty())
    }

    @Test
    fun ignoresMissingFile() {
        assertTrue(SessionState.read(file(), "build-1").isEmpty())
    }
}
