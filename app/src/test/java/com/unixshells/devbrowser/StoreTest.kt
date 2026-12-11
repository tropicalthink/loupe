package com.unixshells.devbrowser

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreTest {

    @Test
    fun bookmarksRoundTripThroughJson() {
        val store = Store.get(ApplicationProvider.getApplicationContext())
        store.clearBookmarks()
        store.toggleBookmark("https://example.com/a", "A")
        store.toggleBookmark("https://example.com/b", "B")

        val exported = store.exportBookmarks()
        store.clearBookmarks()
        assertFalse(store.isBookmarked("https://example.com/a"))

        assertEquals(2, store.importBookmarks(exported))
        assertTrue(store.isBookmarked("https://example.com/a"))
        assertTrue(store.isBookmarked("https://example.com/b"))

        assertEquals(0, store.importBookmarks(exported))
        store.clearBookmarks()
    }

    @Test
    fun importSkipsEntriesWithoutUrl() {
        val store = Store.get(ApplicationProvider.getApplicationContext())
        store.clearBookmarks()
        val json = """[{"url":"","title":"x"},{"title":"y"},{"url":"https://example.com","title":"z"}]"""
        assertEquals(1, store.importBookmarks(json))
        assertTrue(store.isBookmarked("https://example.com"))
        store.clearBookmarks()
    }
}
