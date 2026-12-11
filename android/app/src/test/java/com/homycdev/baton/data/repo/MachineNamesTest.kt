package com.homycdev.baton.data.repo

import com.homycdev.baton.data.net.ERROR_OFFLINE
import com.homycdev.baton.data.protocol.ErrorCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MachineNamesTest {

    @Test
    fun namesAreCleanedLikeTheBridgeDoes() {
        assertEquals("My Mac", MachineNames.clean("  My\u0000 Mac\n\n"))
        assertEquals("Studio Max", MachineNames.clean("Studio\tMax"))
        assertEquals("", MachineNames.clean("   "))
        assertEquals("", MachineNames.clean("\u0007\u001b"))
        val long = MachineNames.clean("x".repeat(80))
        assertEquals(MachineNames.MAX_LENGTH, long.length)
    }

    @Test
    fun unicodeSpacesCollapseLikeTheBridgesJavaScript() {
        // The bridge's `\s+` also matches NBSP, every space separator, LS/PS and the BOM.
        assertEquals("Mac Studio", MachineNames.clean("Mac\u00a0Studio"))
        assertEquals("Mac Studio", MachineNames.clean("Mac\u3000\u2003 Studio"))
        assertEquals("Mac Studio", MachineNames.clean("\ufeffMac\u2028Studio\u202f"))
        assertEquals("Mac Studio", MachineNames.clean("Mac \u000b\u000c Studio"))
        // Not white space for the bridge either: kept as typed.
        assertEquals("Mac\u200bStudio", MachineNames.clean("Mac\u200bStudio"))
    }

    @Test
    fun cuttingNeverSplitsAnEmojiOrLeavesASpace() {
        val name = "a".repeat(63) + "🚀" // 63 letters + a rocket (two UTF-16 units)
        assertEquals("a".repeat(63), MachineNames.clean(name))
        val spaced = "a".repeat(63) + " b"
        assertEquals("a".repeat(63), MachineNames.clean(spaced))
    }

    @Test
    fun namesFromPairingLinksAreMadeSafeToShow() {
        // A right-to-left override would make "Studio\u202Eexe.cod" read as another name.
        assertEquals("Studioexe.cod", MachineNames.forDisplay("Studio\u202Eexe.cod"))
        assertEquals("Mac Studio", MachineNames.forDisplay("\u2066Mac\u2069\u200f Studio\u200e"))
        assertEquals("Mac Studio", MachineNames.forDisplay("Mac\nStudio\u0085"))
        assertEquals("Mac Studio", MachineNames.forDisplay("Mac\u2028\u0007Studio"))
        assertEquals(MachineNames.MAX_LENGTH, MachineNames.forDisplay("S".repeat(500)).length)
        assertEquals("🎛️ Studio", MachineNames.forDisplay("🎛️ Studio"))
    }

    @Test
    fun aPairedComputerKeepsTheCertificateItTrusts() {
        val paired = PairedMachine(
            id = "m_1", name = "Studio", hosts = listOf("studio.local"), port = 22866, fingerprint = "ab".repeat(32),
            token = "t", deviceId = "d", pairedAt = 1,
        )
        assertTrue(paired.trustsCertificate("AB".repeat(32)))
        assertTrue(paired.trustsCertificate("ab:".repeat(31) + "ab"))
        assertFalse(paired.trustsCertificate("cd".repeat(32)))
        val message = alreadyPairedMessage("Studio")
        assertTrue(message, message.startsWith("Studio is already paired with this phone, with a different certificate"))
        assertTrue(message, message.contains("forget Studio in its Computer settings first, then pair again"))
        assertTrue(wrongComputerMessage("Studio").contains("isn't Studio"))
    }

    @Test
    fun hostNamesLoseTheirLocalSuffix() {
        assertEquals("alex-studio", MachineNames.fromHostname("alex-studio.local"))
        assertEquals("alex-studio", MachineNames.fromHostname("alex-studio.LOCAL."))
        assertEquals("devbox", MachineNames.fromHostname("devbox"))
        assertEquals("computer", MachineNames.fromHostname(" "))
    }

    @Test
    fun oldBridgesAreToldApartFromOtherErrors() {
        val unknown = BatonException(ErrorCodes.BAD_REQUEST, "Unknown method machine.rename")
        assertTrue(unknown.isUnknownMethod())
        assertFalse(BatonException(ErrorCodes.BAD_REQUEST, "Missing string param \"name\"").isUnknownMethod())
        assertFalse(BatonException(ErrorCodes.UNSUPPORTED, "Unknown method x").isUnknownMethod())

        val explained = explainForOldBridge(unknown, "Studio", "change the effort")
        assertEquals(ErrorCodes.UNSUPPORTED, explained.code)
        assertEquals("Update Baton bridge on Studio to change the effort from your phone.", explained.message)
        val other = BatonException(ErrorCodes.NOT_CONTROLLABLE, "Cannot change the mode of this session")
        assertSame(other, explainForOldBridge(other, "Studio", "change the effort"))
    }

    @Test
    fun unreachableAndNotGitErrors() {
        assertTrue(BatonException(ERROR_OFFLINE, "Studio is offline.").isUnreachable())
        assertTrue(BatonException(ErrorCodes.TIMEOUT, "Studio didn't answer in time.").isUnreachable())
        assertFalse(BatonException(ErrorCodes.BAD_REQUEST, "nope").isUnreachable())

        assertTrue(BatonException(ErrorCodes.BAD_REQUEST, "/Users/alex/notes is not a git repository").isNotGitRepository())
        assertFalse(BatonException(ErrorCodes.INTERNAL, "not a git repository").isNotGitRepository())
    }

    @Test
    fun savedOnPhoneMessages() {
        assertEquals("saved_on_phone", BatonException.SAVED_ON_PHONE)
        assertTrue(MachineNames.SAVED_ON_PHONE_MESSAGE.startsWith("Saved on this phone"))
        assertEquals(
            "Saved on this phone. Update Baton bridge on Studio to rename it for every phone.",
            savedOnPhoneOldBridge("Studio"),
        )
    }
}
