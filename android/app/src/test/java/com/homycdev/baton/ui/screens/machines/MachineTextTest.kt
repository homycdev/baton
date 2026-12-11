package com.homycdev.baton.ui.screens.machines

import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.repo.LinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineTextTest {

    @Test
    fun routeLabelRecognisesTailscaleLanAndLoopback() {
        assertEquals("Tailscale", routeLabel("100.101.7.3"))
        assertEquals("Tailscale", routeLabel("studio.tail1234.ts.net"))
        assertEquals("Tailscale", routeLabel("[fd7a:115c:a1e0::1]"))
        assertEquals("LAN", routeLabel("192.168.1.20"))
        assertEquals("LAN", routeLabel("10.0.0.5"))
        assertEquals("LAN", routeLabel("172.20.1.1"))
        assertEquals("LAN", routeLabel("studio.local"))
        assertEquals("LAN", routeLabel("fe80::1"))
        assertEquals("This device", routeLabel("127.0.0.1"))
        assertEquals("Internet", routeLabel("8.8.8.8"))
        assertEquals("Internet", routeLabel("100.20.1.1"))
        assertNull(routeLabel("example.com"))
        assertNull(routeLabel(null))
        assertNull(routeLabel("  "))
    }

    @Test
    fun awayExplanationMentionsTheIdleTime() {
        assertTrue(awayExplanation(AwayMode.Auto, 120).contains("2 min"))
        assertTrue(awayExplanation(AwayMode.Auto, 90).contains("90 s"))
        assertTrue(awayExplanation(AwayMode.On, 120).contains("right away"))
        assertTrue(awayExplanation(AwayMode.Off, 120).contains("stay on the computer"))
    }

    @Test
    fun machineMetaSkipsUnknownParts() {
        assertEquals("macOS · arm64 · bridge 0.1.0", machineMeta(OsKind.MacOs, "arm64", "0.1.0", "studio"))
        assertEquals("Linux", machineMeta(OsKind.Linux, "", null, "box"))
        assertEquals("box", machineMeta(null, null, null, "box"))
        assertEquals("", machineMeta(null, null, null, null))
    }

    @Test
    fun sessionSummaryCountsWorkAndAttention() {
        assertNull(sessionSummary(MachineSessionStats()))
        assertEquals("1 chat", sessionSummary(MachineSessionStats(total = 1)))
        assertEquals(
            "2 working · 1 needs you · 6 chats",
            sessionSummary(MachineSessionStats(working = 2, needsYou = 1, live = 3, total = 6)),
        )
        assertEquals("2 need you · 2 chats", sessionSummary(MachineSessionStats(needsYou = 2, total = 2)))
    }

    @Test
    fun linkCountsSummaryGroupsStates() {
        assertEquals("No computers yet", linkCountsSummary(emptyList()))
        assertEquals(
            "2 online · 1 connecting · 1 needs attention · 1 offline",
            linkCountsSummary(
                listOf(LinkState.Online, LinkState.Online, LinkState.Connecting, LinkState.Unauthorized, LinkState.Offline),
            ),
        )
    }

    @Test
    fun onlineTextIncludesLatencyAndRoute() {
        assertEquals("Online · 12 ms · LAN", onlineText(12, "LAN"))
        assertEquals("Online", onlineText(null, null))
    }

    @Test
    fun offlineSinceUsesClockTimeTodayAndPlainOfflineWithoutHistory() {
        val now = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.MARCH, 10, 18, 0, 0)
        }.timeInMillis
        val earlierToday = now - 2 * 3_600_000L
        assertTrue(offlineSince(earlierToday, now).matches(Regex("Offline since \\d{2}:\\d{2}")))
        assertEquals("Offline", offlineSince(null, now))
        assertEquals("Offline", offlineSince(0, now))
    }

    @Test
    fun identityErrorsAreRecognised() {
        assertTrue(isIdentityError("Certificate pin mismatch"))
        assertTrue(isIdentityError("fingerprint changed"))
        assertFalse(isIdentityError("Connection refused"))
        assertFalse(isIdentityError(null))
    }

    @Test
    fun agentStatusTextExplainsAvailability() {
        assertEquals("Not checked yet", agentStatusText(null))
        assertEquals("2.1.132", agentStatusText(AgentInfo(available = true, version = "2.1.132")))
        assertEquals("Installed", agentStatusText(AgentInfo(available = true)))
        assertEquals("Not installed", agentStatusText(AgentInfo(available = false, error = "codex: command not found")))
        assertEquals("Not signed in", agentStatusText(AgentInfo(available = false, error = "Not signed in")))
    }

    @Test
    fun setupCommandsFollowTheReadme() {
        assertEquals(
            listOf("git clone https://github.com/homycdev/baton.git", "cd baton/bridge", "npm install && npm run build && npm install -g ."),
            BridgeSetup.install,
        )
        assertEquals("baton start", BridgeSetup.START)
        assertEquals("baton service install", BridgeSetup.SERVICE)
        assertEquals("baton pair", BridgeSetup.NEW_CODE)
        val all = BridgeSetup.install + listOf(BridgeSetup.START, BridgeSetup.SERVICE, BridgeSetup.NEW_CODE, BridgeSetup.STATUS)
        assertTrue("never the unrelated npm package", all.none { "npx" in it })
        assertTrue(BridgeSetup.REQUIREMENTS.contains("Node.js 22"))
    }

    @Test
    fun theComputersSubtitleSaysWhenThePhoneIsOffline() {
        val links = listOf(LinkState.Offline, LinkState.Offline)
        assertEquals("This phone is offline", computersSubtitle(links, phoneOnline = false))
        assertEquals("2 offline", computersSubtitle(links, phoneOnline = true))
        assertEquals("No computers yet", computersSubtitle(emptyList(), phoneOnline = false))
    }
}
