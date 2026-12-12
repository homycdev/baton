package com.homycdev.baton.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HostsTest {

    @Test
    fun normalizeHostStripsSchemesPathsAndPorts() {
        assertEquals("192.168.1.4", normalizeHost("https://192.168.1.4:22866/"))
        assertEquals("192.168.1.4", normalizeHost(" 192.168.1.4 "))
        assertEquals("mac.local", normalizeHost("mac.local:22866"))
        assertEquals("mac.tail1234.ts.net", normalizeHost("wss://mac.tail1234.ts.net./ws"))
        assertEquals("host", normalizeHost("user@host:1"))
    }

    @Test
    fun normalizeHostKeepsIpv6Literals() {
        assertEquals("fd7a:115c:a1e0::1", normalizeHost("fd7a:115c:a1e0::1"))
        assertEquals("fd7a:115c:a1e0::1", normalizeHost("[fd7a:115c:a1e0::1]:22866"))
        assertEquals("::1", normalizeHost("https://[::1]:22866/ws"))
    }

    @Test
    fun urlsBracketIpv6() {
        assertEquals("wss://192.168.1.4:22866/ws", webSocketUrl("192.168.1.4", 22866))
        assertEquals("wss://[fd7a:115c:a1e0::1]:22866/ws", webSocketUrl("fd7a:115c:a1e0::1", 22866))
        assertEquals("https://mac.local:22866/pair", httpsUrl("mac.local", 22866, "/pair"))
        assertEquals("[::1]", urlHost("[::1]"))
    }

    @Test
    fun learnsWhatPairingDidNotSaveReportedFirst() {
        val paired = listOf("192.168.1.39", "mac.local")
        // The computer joined Tailscale after pairing: only the new addresses are learned.
        val reported = listOf("192.168.1.39", "100.101.102.103", "mac.tail1234.ts.net", "mac.local")
        val learned = mergeLearnedHosts(reported, emptyList(), paired)
        assertEquals(listOf("100.101.102.103", "mac.tail1234.ts.net"), learned)
        // Away from home it reports another LAN address: it goes first, earlier learned ones stay.
        assertEquals(
            listOf("10.0.0.7", "100.101.102.103", "mac.tail1234.ts.net"),
            mergeLearnedHosts(listOf("10.0.0.7", "100.101.102.103"), learned, paired),
        )
    }

    @Test
    fun nothingReportedKeepsWhatWasLearned() {
        val learned = listOf("100.101.102.103")
        assertEquals(learned, mergeLearnedHosts(emptyList(), learned, listOf("192.168.1.39")))
        assertEquals(learned, mergeLearnedHosts(listOf(" ", ""), learned, listOf("192.168.1.39")))
    }

    @Test
    fun learnedAddressesAreNormalizedAndCappedButPairingAddressesAreNeverPushedOut() {
        assertEquals(
            listOf("fd7a:115c:a1e0::1", "mac.tail1234.ts.net"),
            mergeLearnedHosts(listOf("[fd7a:115c:a1e0::1]", "mac.tail1234.ts.net."), emptyList()),
        )
        // A VPN that hands out a new address every session: learned ones rotate, the address typed in
        // at pairing (kept in PairedMachine.hosts) is not part of the capped list at all.
        val typedAtPairing = listOf("home.example.net")
        var learned = emptyList<String>()
        for (i in 1..12) learned = mergeLearnedHosts(listOf("192.168.1.39", "10.8.0.$i", "mac.local"), learned, typedAtPairing)
        assertEquals(MAX_LEARNED_HOSTS, learned.size)
        assertEquals(listOf("192.168.1.39", "10.8.0.12", "mac.local", "10.8.0.11"), learned.take(4))
        assertFalse("home.example.net" in learned)
    }
}
