package com.homycdev.baton.data.net

import android.annotation.SuppressLint
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.X509TrustManager

/*
 * Certificate pinning for the bridge's self-signed certificate (docs/PROTOCOL.md §1): the phone pins
 * the SHA-256 of the DER-encoded leaf certificate (lowercase hex, no separators) learned while
 * pairing. Chain validation and hostname verification are replaced by an exact pin match, because
 * addresses legitimately change (DHCP, LAN vs Tailscale) while the certificate is the identity.
 */

internal object Fingerprints {
    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun of(certificate: X509Certificate): String = sha256Hex(certificate.encoded)

    /** Canonical form of user/QR input: lowercase hex without `:`/spaces/dashes. */
    fun normalize(input: String): String = buildString(64) {
        for (c in input.trim()) {
            when (c) {
                in '0'..'9', in 'a'..'f' -> append(c)
                in 'A'..'F' -> append(c.lowercaseChar())
                ':', ' ', '-', '\t', '\n' -> Unit
                else -> append(c) // keeps invalid input invalid instead of silently "fixing" it
            }
        }
    }

    fun isValid(fingerprint: String): Boolean =
        fingerprint.length == 64 && fingerprint.all { it in '0'..'9' || it in 'a'..'f' }

    /** `ab12cd…` → `AB12 · CD34 · …` (first [groups] groups of 4), for showing to the user. */
    fun display(fingerprint: String, groups: Int = 4): String =
        fingerprint.uppercase().chunked(4).take(groups).joinToString(" · ")

    fun hex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }
}

/** The server presented a certificate other than the pinned one. */
internal class PinMismatchException(val expected: String, val presented: String) :
    CertificateException("Bridge certificate fingerprint mismatch")

/**
 * Trusts exactly one server certificate: the leaf whose SHA-256(DER) equals [expectedFingerprint].
 * Throws on anything else (never returns silently), so it cannot degrade into "trust all".
 */
@SuppressLint("CustomX509TrustManager") // reviewed: pins one self-signed leaf, throws on mismatch
internal class PinnedTrustManager(expectedFingerprint: String) : X509TrustManager {
    val expected: String = Fingerprints.normalize(expectedFingerprint)

    fun matches(certificate: X509Certificate): Boolean = Fingerprints.of(certificate) == expected

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("Empty certificate chain")
        val presented = Fingerprints.of(leaf)
        if (presented != expected) throw PinMismatchException(expected, presented)
        // Validity dates are deliberately not checked: the exact pin is the identity, the bridge
        // regenerates expired certificates itself, and a phone with a wrong clock must still connect.
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are not accepted")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    fun sslContext(): SSLContext = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf(this@PinnedTrustManager), SecureRandom())
    }
}

/**
 * Not an "accept all" verifier: re-checks the negotiated peer certificate against the pin, so a
 * connection is only ever used when the pinned bridge is on the other end.
 */
internal class PinnedHostnameVerifier(private val trustManager: PinnedTrustManager) : HostnameVerifier {
    override fun verify(hostname: String?, session: SSLSession?): Boolean = try {
        val leaf = session?.peerCertificates?.firstOrNull() as? X509Certificate
        leaf != null && trustManager.matches(leaf)
    } catch (_: Exception) {
        false
    }
}

/** True if [error] (or any cause) is a pin mismatch. */
internal fun Throwable.isPinMismatch(): Boolean = findPinMismatch() != null

internal fun Throwable.findPinMismatch(): PinMismatchException? {
    var e: Throwable? = this
    var depth = 0
    while (e != null && depth < 10) {
        if (e is PinMismatchException) return e
        e = e.cause
        depth++
    }
    return null
}
