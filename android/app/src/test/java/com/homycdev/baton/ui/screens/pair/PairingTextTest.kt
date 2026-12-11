package com.homycdev.baton.ui.screens.pair

import com.homycdev.baton.data.repo.BatonException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class PairingTextTest {

    @Test
    fun pairCodeInputIsFormattedLikeTheBridge() {
        assertEquals("ABCD-EFGH", formatPairCodeInput("abcd efgh"))
        assertEquals("ABCD-EFGH", formatPairCodeInput("ABCD-EFGH-XYZ"))
        assertEquals("0111", formatPairCodeInput("oIiL"))
        assertEquals("ABCD", formatPairCodeInput("abcdu")) // U is not in Crockford's alphabet
        assertEquals("ABCD", formatPairCodeInput("ABCD-")) // deleting past the dash works
        assertEquals("", formatPairCodeInput("--"))
    }

    @Test
    fun onlyCompleteCodesNormalize() {
        assertEquals("7K3Q-9XZ2", normalizePairCode("7k3q9xz2"))
        assertNull(normalizePairCode("7K3Q-9XZ"))
        assertNull(normalizePairCode(""))
    }

    @Test
    fun hostInputAcceptsAddressesNamesAndUrls() {
        assertEquals(HostInput("192.168.1.20", null), parseHostInput(" 192.168.1.20 "))
        assertEquals(HostInput("studio.local", 3000), parseHostInput("studio.local:3000"))
        assertEquals(HostInput("fd7a::1", 22866), parseHostInput("https://[fd7a::1]:22866/pair?x=1"))
        assertEquals(HostInput("fe80::1", null), parseHostInput("fe80::1"))
        assertEquals(HostInput("box", null), parseHostInput("me@box"))
        assertNull(parseHostInput(""))
        assertNull(parseHostInput("studio.local:99999"))
        assertNull(parseHostInput("my computer"))
        assertEquals(22866, parsePort("22866"))
        assertNull(parsePort("0"))
    }

    @Test
    fun fingerprintIsShownInFourHexBlocks() {
        val hex = "7f3a19c2".repeat(8)
        val blocks = fingerprintBlocks(hex.chunked(2).joinToString(":"))
        assertEquals(16, blocks.size)
        assertEquals("7F3A", blocks.first())
        assertEquals("19C2", blocks.last())
        assertTrue(fingerprintSpoken("7f3a19c2").startsWith("7 F 3 A, 1 9 C 2"))
    }

    @Test
    fun bridgeCodesMapToClearProblems() {
        assertEquals(PairProblemKind.Expired, describePairingError(BatonException("expired", "That pairing code expired.")).kind)
        assertEquals(PairProblemKind.WrongCode, describePairingError(BatonException("invalid_code", "nope")).kind)
        val limited = describePairingError(BatonException("rate_limited", "Too many pairing attempts. Wait 30 seconds and try again."))
        assertEquals(PairProblemKind.RateLimited, limited.kind)
        assertTrue(limited.body.contains("30 seconds"))
        assertEquals(PairProblemKind.Identity, describePairingError(BatonException("fingerprint_mismatch", "different certificate")).kind)
    }

    @Test
    fun networkFailuresComeWithTips() {
        val unknown = describePairingError(BatonException("unreachable", "Couldn't find studio.local. Check the address."), "studio.local")
        assertEquals(PairProblemKind.UnknownHost, unknown.kind)
        assertTrue(unknown.tips.isNotEmpty())
        val slow = describePairingError(BatonException("unreachable", "10.0.0.2 didn't answer on port 22866."), "10.0.0.2")
        assertEquals(PairProblemKind.Timeout, slow.kind)
        val refused = describePairingError(BatonException("unreachable", "Baton bridge isn't running on studio."), "10.0.0.2")
        assertEquals(PairProblemKind.Unreachable, refused.kind)
        assertTrue(refused.tips.any { "Wi-Fi" in it })
        val tailscale = describePairingError(ConnectException("refused"), "100.100.1.2")
        assertTrue(tailscale.tips.any { "Tailscale is connected" in it || "Tailscale connected" in it })
        assertEquals(PairProblemKind.UnknownHost, describePairingError(UnknownHostException("x")).kind)
        assertEquals(PairProblemKind.Timeout, describePairingError(SocketTimeoutException("x")).kind)
    }

    @Test
    fun certificateErrorsAreIdentityProblemsNotExpiredCodes() {
        val problem = describePairingError(SSLHandshakeException("certificate expired"))
        assertEquals(PairProblemKind.Identity, problem.kind)
    }

    @Test
    fun unknownErrorsKeepTheirMessage() {
        val problem = describePairingError(BatonException("pair_failed", "Pairing failed (HTTP 500). Try again."))
        assertEquals(PairProblemKind.Unknown, problem.kind)
        assertEquals("Pairing failed (HTTP 500). Try again.", problem.body)
    }

    @Test
    fun anOfflinePhoneIsNotTheComputersFault() {
        val problem = describePairingError(ConnectException("refused"), "192.168.1.20", phoneOffline = true)
        assertEquals(PairProblemKind.PhoneOffline, problem.kind)
        assertEquals("This phone is offline", problem.title)
        // A wrong code is still a wrong code.
        assertEquals(PairProblemKind.WrongCode, describePairingError(BatonException("invalid_code", "nope"), phoneOffline = true).kind)
    }

    @Test
    fun tipsAndCommandsUseTheBridgeCommands() {
        val tips = describePairingError(ConnectException("refused"), "192.168.1.20").tips
        assertTrue(tips.first().contains("baton start"))
        assertTrue(tips.first().contains("baton status"))
        assertEquals("baton pair", describePairingError(BatonException("expired", "x")).command)
        assertEquals("baton pair", invalidLinkProblem().command)
    }

    @Test
    fun pairingLinksListTheirAddresses() {
        assertEquals(
            listOf("192.168.1.20 · LAN", "100.101.2.3 · Tailscale", "studio.local · LAN", "example.com"),
            linkAddresses(listOf("192.168.1.20", " 100.101.2.3", "studio.local", "example.com", " ")),
        )
        assertTrue(linkAddresses(emptyList()).isEmpty())
        assertTrue(linkSourceNote(external = true).contains("another app"))
    }

    @Test
    fun aPairingThatWouldSwapACertificateSaysWhatToDo() {
        val problem = describePairingError(
            BatonException(BatonException.ALREADY_PAIRED, com.homycdev.baton.data.repo.alreadyPairedMessage("Studio")),
        )
        assertEquals(PairProblemKind.AlreadyPaired, problem.kind)
        assertTrue(problem.body, problem.body.contains("forget Studio"))
        // Not mistaken for a certificate mismatch on the way (the message mentions a certificate).
        assertTrue(problem.title.startsWith("Already paired"))
    }

    @Test
    fun theReviewSaysWhenALinkNamesAPairedComputer() {
        val again = knownComputerNote(KnownComputer("My Studio", sameCertificate = true))
        assertTrue(again, again.contains("already pairs with this computer, as My Studio"))
        val swap = knownComputerNote(KnownComputer("My Studio", sameCertificate = false))
        assertTrue(swap, swap.contains("different certificate") && swap.contains("forget My Studio"))
    }
}
