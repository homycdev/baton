package com.homycdev.baton.data.net

import org.junit.Assert.assertEquals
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
}
