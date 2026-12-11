package com.homycdev.baton.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class FingerprintTest {

    private fun cert(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(pem.trimIndent().byteInputStream()) as X509Certificate

    // Throwaway self-signed ECDSA P-256 certificates like the bridge's (openssl req -x509 -newkey ec).
    // Expected values from `openssl x509 -outform DER | shasum -a 256`.
    private val bridge = cert(
        """
        -----BEGIN CERTIFICATE-----
        MIIBfzCCASWgAwIBAgIUd4er8G3RX3Sq78LlUxiqgjAxQvcwCgYIKoZIzj0EAwIw
        FTETMBEGA1UEAwwKQmF0b24gdGVzdDAeFw0yNjEyMTExMzM1NDdaFw00NjEyMDYx
        MzM1NDdaMBUxEzARBgNVBAMMCkJhdG9uIHRlc3QwWTATBgcqhkjOPQIBBggqhkjO
        PQMBBwNCAARHohWBXS2fgjQhz0K3QMG+QH/Bfp06/hdd9zp/caDpvsrHMs1dnVox
        6+eY6ZY5qKy36F5NYK1A4ZAcyj/HvGBco1MwUTAdBgNVHQ4EFgQUZJCP/ZSbgA0O
        fkWKO8eFicG458wwHwYDVR0jBBgwFoAUZJCP/ZSbgA0OfkWKO8eFicG458wwDwYD
        VR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNIADBFAiAgnOXK8ujDediImw6gcXuK
        Vkmp86lnoE42K2GiV7rKbQIhAMOlaA/w8Kds5hgzGvDmg8WqODzcUjasYL78EW47
        t/Ac
        -----END CERTIFICATE-----
        """,
    )
    private val bridgeFingerprint = "d26668f5b4bb6e8acf133a54d6b087d6f5b1ce281fda445ffda8680c73903945"

    private val impostor = cert(
        """
        -----BEGIN CERTIFICATE-----
        MIIBgDCCASegAwIBAgIUPqSwXPRqbawy18SvNIayIYQUj7cwCgYIKoZIzj0EAwIw
        FjEUMBIGA1UEAwwLQmF0b24gb3RoZXIwHhcNMjYxMjExMTMzNTQ3WhcNNDYxMjA2
        MTMzNTQ3WjAWMRQwEgYDVQQDDAtCYXRvbiBvdGhlcjBZMBMGByqGSM49AgEGCCqG
        SM49AwEHA0IABBuaRh7kdr7bwFctb3JIA80b0ZzyqOQRfZ8l2CB/ZR3O0lGeQmie
        BhGDC5USDL9+bhF1biVdD5ovsLcnWgUw+gmjUzBRMB0GA1UdDgQWBBTXrjf+v+YL
        IG4Pblu34IleZp9GoTAfBgNVHSMEGDAWgBTXrjf+v+YLIG4Pblu34IleZp9GoTAP
        BgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0cAMEQCICTXWZcwKNxxiJ8mg0Le
        8foeQ42kpHwaBWkfkwiTlIPGAiBCHhoZCLE2R0o0Zg3hemig3Kqlngxz3mIbphEi
        EqHweA==
        -----END CERTIFICATE-----
        """,
    )
    private val impostorFingerprint = "a1cb4573198326910bd0465d3b0f20e1badd21a726c4f34cef5be852f8c6b3f2"

    @Test
    fun fingerprintIsSha256OfTheDerCertificateInLowercaseHex() {
        assertEquals(bridgeFingerprint, Fingerprints.of(bridge))
        assertEquals(impostorFingerprint, Fingerprints.of(impostor))
    }

    @Test
    fun sha256OfKnownVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Fingerprints.sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Fingerprints.sha256Hex("abc".toByteArray()),
        )
        assertEquals("00ff10", Fingerprints.hex(byteArrayOf(0, -1, 16)))
    }

    @Test
    fun normalizeAcceptsCommonNotations() {
        val colons = bridgeFingerprint.uppercase().chunked(2).joinToString(":")
        assertEquals(bridgeFingerprint, Fingerprints.normalize(colons))
        assertEquals(bridgeFingerprint, Fingerprints.normalize(" ${bridgeFingerprint.chunked(4).joinToString(" ")}\n"))
        assertEquals(bridgeFingerprint, Fingerprints.normalize(bridgeFingerprint.chunked(8).joinToString("-")))
        assertTrue(Fingerprints.isValid(Fingerprints.normalize(colons)))
    }

    @Test
    fun invalidFingerprintsStayInvalid() {
        assertFalse(Fingerprints.isValid(Fingerprints.normalize("xyz" + bridgeFingerprint.drop(3))))
        assertFalse(Fingerprints.isValid(bridgeFingerprint.dropLast(1)))
        assertFalse(Fingerprints.isValid(bridgeFingerprint + "0"))
        assertFalse(Fingerprints.isValid(bridgeFingerprint.uppercase()))
        assertFalse(Fingerprints.isValid(""))
    }

    @Test
    fun displayGroupsTheStartOfTheFingerprint() {
        assertEquals("D266 · 68F5 · B4BB · 6E8A", Fingerprints.display(bridgeFingerprint))
        assertEquals("D266 · 68F5", Fingerprints.display(bridgeFingerprint, groups = 2))
    }

    @Test
    fun pinnedTrustManagerAcceptsOnlyThePinnedLeaf() {
        val trustManager = PinnedTrustManager(bridgeFingerprint.uppercase().chunked(2).joinToString(":"))
        assertEquals(bridgeFingerprint, trustManager.expected)
        trustManager.checkServerTrusted(arrayOf(bridge), "ECDHE_ECDSA")
        trustManager.checkServerTrusted(arrayOf(bridge, impostor), "ECDHE_ECDSA") // only the leaf counts
        assertTrue(trustManager.matches(bridge))
        assertFalse(trustManager.matches(impostor))
        assertEquals(0, trustManager.acceptedIssuers.size)
    }

    @Test
    fun pinnedTrustManagerRejectsAnyOtherCertificate() {
        val trustManager = PinnedTrustManager(bridgeFingerprint)
        try {
            trustManager.checkServerTrusted(arrayOf(impostor, bridge), "ECDHE_ECDSA")
            fail("A different leaf must be rejected")
        } catch (e: PinMismatchException) {
            assertEquals(bridgeFingerprint, e.expected)
            assertEquals(impostorFingerprint, e.presented)
            assertTrue(e.isPinMismatch())
            val wrapped = javax.net.ssl.SSLHandshakeException("handshake failed").apply { initCause(e) }
            assertNotNull(wrapped.findPinMismatch())
            assertTrue(wrapped.isPinMismatch())
        }
        try {
            trustManager.checkServerTrusted(emptyArray(), "ECDHE_ECDSA")
            fail("An empty chain must be rejected")
        } catch (e: CertificateException) {
            assertFalse(e.isPinMismatch())
        }
        try {
            trustManager.checkClientTrusted(arrayOf(bridge), "ECDHE_ECDSA")
            fail("Client certificates must be rejected")
        } catch (_: CertificateException) {
        }
    }

    @Test
    fun pinnedTrustManagerWithInvalidPinTrustsNothing() {
        val trustManager = PinnedTrustManager("not a fingerprint")
        try {
            trustManager.checkServerTrusted(arrayOf(bridge), "ECDHE_ECDSA")
            fail("An invalid pin must not match anything")
        } catch (_: PinMismatchException) {
        }
    }
}
