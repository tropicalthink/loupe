package com.unixshells.devbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostSetTest {
    private val hostsFile = """
        # Title: example
        127.0.0.1 localhost
        127.0.0.1 localhost.localdomain
        0.0.0.0 0.0.0.0
        0.0.0.0 Ads.Example.com
        0.0.0.0 tracker.example.net   # inline comment
        127.0.0.1	tabbed.example.org
        plain.example.io
        ::1 ip6-localhost
        0.0.0.0 broadcasthost
        0.0.0.0 bad/host.example.com

        0.0.0.0 ads.example.com
    """.trimIndent()

    @Test
    fun parsesHostsFilesAndPlainLists() {
        assertEquals(
            listOf("ads.example.com", "tracker.example.net", "tabbed.example.org", "plain.example.io", "ads.example.com"),
            HostSet.parse(hostsFile.lineSequence()).toList())
    }

    @Test
    fun matchesExactHostsOnly() {
        val set = HostSet.of(HostSet.parse(hostsFile.lineSequence()))
        assertEquals(4, set.size)
        assertTrue("ads.example.com" in set)
        assertTrue("ADS.example.COM" in set)
        assertTrue("plain.example.io" in set)
        assertFalse("example.com" in set)
        assertFalse("sub.ads.example.com" in set)
        assertFalse("localhost" in set)
    }

    @Test
    fun emptySetMatchesNothing() {
        assertFalse("ads.example.com" in HostSet.EMPTY)
        assertEquals(0, HostSet.of(emptySequence()).size)
    }
}
