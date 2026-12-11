package com.homycdev.baton.ui.screens.pair

import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.alreadyPairedMessage
import com.homycdev.baton.ui.screens.machines.BridgeSetup
import com.homycdev.baton.ui.screens.machines.routeLabel
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/*
 * Pure helpers for pairing (no Android dependencies; unit-tested).
 */

/** Crockford base32, as used by the bridge for pairing codes (`XXXX-XXXX`). */
private const val CodeAlphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
internal const val PairCodeLength = 8

/**
 * Formats what the user typed into a pairing code: upper case, ambiguous letters mapped like the
 * bridge does (O → 0, I/L → 1), other characters dropped, at most 8 symbols, `XXXX-XXXX`.
 */
internal fun formatPairCodeInput(raw: String): String {
    val symbols = StringBuilder()
    for (c in raw.uppercase()) {
        val mapped = when (c) {
            'O' -> '0'
            'I', 'L' -> '1'
            else -> c
        }
        if (mapped in CodeAlphabet) symbols.append(mapped)
        if (symbols.length == PairCodeLength) break
    }
    return if (symbols.length > 4) symbols.substring(0, 4) + "-" + symbols.substring(4) else symbols.toString()
}

/** The canonical `XXXX-XXXX` code, or null while the input isn't a complete code. */
internal fun normalizePairCode(raw: String): String? {
    val formatted = formatPairCodeInput(raw)
    return formatted.takeIf { it.length == PairCodeLength + 1 }
}

/** Host and optional port parsed from what the user typed ("192.168.1.20", "studio.local:3000", a URL). */
internal data class HostInput(val host: String, val port: Int?)

internal fun parseHostInput(raw: String): HostInput? {
    var s = raw.trim()
    if (s.isEmpty()) return null
    s = s.substringAfter("://", s) // drop a scheme
    s = s.substringBefore('/').substringBefore('?').substringBefore('#')
    s = s.substringAfter('@', s) // drop user info
    if (s.isEmpty()) return null
    var port: Int? = null
    val host: String
    if (s.startsWith("[")) { // [IPv6]:port
        val end = s.indexOf(']')
        if (end < 0) return null
        host = s.substring(1, end)
        val rest = s.substring(end + 1)
        if (rest.startsWith(":")) port = rest.drop(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    } else if (s.count { it == ':' } == 1) {
        host = s.substringBefore(':')
        port = s.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    } else {
        host = s // a bare IPv6 address or a name
    }
    if (host.isEmpty() || host.any { it.isWhitespace() }) return null
    val ok = host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' || it == '_' || it == '%' }
    return if (ok) HostInput(host, port) else null
}

internal fun parsePort(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

/**
 * SHA-256 fingerprint as 4-hex blocks ("7F3A 19C2 …"), 16 blocks for a full fingerprint, in the
 * same order as the colon-separated bytes `baton pair` prints (two lines of 16 bytes).
 */
internal fun fingerprintBlocks(fingerprint: String): List<String> =
    fingerprint.filter { it.isLetterOrDigit() }.uppercase().chunked(4)

/** Spoken form for accessibility: "7 F 3 A, 1 9 C 2, …". */
internal fun fingerprintSpoken(fingerprint: String): String =
    fingerprintBlocks(fingerprint).joinToString(", ") { block -> block.toList().joinToString(" ") }

internal enum class PairProblemKind {
    Expired, WrongCode, RateLimited, Unreachable, UnknownHost, Timeout, Identity, AlreadyPaired, InvalidLink, PhoneOffline, Unknown,
}

/** A pairing failure explained for people: what happened, what to do, and a command if it helps. */
internal data class PairProblem(
    val kind: PairProblemKind,
    val title: String,
    val body: String,
    val tips: List<String> = emptyList(),
    val command: String? = null,
)

internal fun invalidLinkProblem(): PairProblem = PairProblem(
    kind = PairProblemKind.InvalidLink,
    title = "That isn't a Baton pairing code",
    body = "Scan the QR code the bridge shows on your computer when you run ${BridgeSetup.NEW_CODE}.",
    command = BridgeSetup.NEW_CODE,
)

/** This phone has no network at all: nothing to do with the computer or the code. */
internal fun phoneOfflineProblem(): PairProblem = PairProblem(
    kind = PairProblemKind.PhoneOffline,
    title = "This phone is offline",
    body = "Connect to Wi-Fi (the same network as your computer) or mobile data with Tailscale, then try again.",
)

private fun networkTips(host: String?): List<String> = buildList {
    add("Is the bridge running on the computer? Start it with ${BridgeSetup.START}, or check with ${BridgeSetup.STATUS}.")
    val h = host?.lowercase().orEmpty()
    val tailscale = h.endsWith(".ts.net") || Regex("""^100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.""").containsMatchIn(h)
    if (tailscale) {
        add("Is Tailscale connected on this phone and on the computer?")
    } else {
        add("Are this phone and the computer on the same Wi-Fi? Mobile data can't reach a computer at home.")
        add("Away from home? Install Tailscale on both and use the computer's 100.x address or MagicDNS name.")
    }
    add("Does the computer's firewall allow incoming connections to the bridge (port 22866 by default)?")
}

/**
 * Maps repository/network errors from pairing to a [PairProblem]. [host] is the address that was tried. When
 * [phoneOffline], a failure to reach the computer is this phone's fault, and the problem says so.
 */
internal fun describePairingError(error: Throwable, host: String? = null, phoneOffline: Boolean = false): PairProblem {
    val problem = describePairingErrorOnline(error, host)
    val network = problem.kind in setOf(PairProblemKind.Unreachable, PairProblemKind.UnknownHost, PairProblemKind.Timeout)
    return if (phoneOffline && network) phoneOfflineProblem() else problem
}

private fun describePairingErrorOnline(error: Throwable, host: String?): PairProblem {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    val code = (chain.firstOrNull { it is BatonException } as? BatonException)?.code?.lowercase().orEmpty()
    val text = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
    val where = host?.let { " at $it" } ?: ""

    fun has(vararg words: String) = words.any { it in code } || words.any { it in text }

    val expired = PairProblem(
        kind = PairProblemKind.Expired,
        title = "That code has expired",
        body = "Pairing codes work once and expire after 10 minutes. Show a new one on your computer and scan it again.",
        command = BridgeSetup.NEW_CODE,
    )
    val rateLimited = PairProblem(
        kind = PairProblemKind.RateLimited,
        title = "Too many tries",
        body = "The bridge paused pairing after several wrong codes. Wait a minute, then show a new code and try again.",
        command = BridgeSetup.NEW_CODE,
    )
    val wrongCode = PairProblem(
        kind = PairProblemKind.WrongCode,
        title = "That code didn't work",
        body = "Check the 8-character code under the QR code. Each code works only once, so if you already used it, show a new one.",
        command = BridgeSetup.NEW_CODE,
    )
    val identity = PairProblem(
        kind = PairProblemKind.Identity,
        title = "The computer's identity didn't match",
        body = "The certificate$where isn't the one from the pairing code, so Baton stopped. Make sure you're pairing " +
            "with the right computer, then show a new code.",
        command = BridgeSetup.NEW_CODE,
    )
    val unknownHost = PairProblem(
        kind = PairProblemKind.UnknownHost,
        title = "Couldn't find ${host ?: "that computer"}",
        body = "This phone couldn't look up that name. Check the spelling, or use the computer's IP address.",
        tips = networkTips(host),
    )
    val timeout = PairProblem(
        kind = PairProblemKind.Timeout,
        title = "The computer didn't answer",
        body = "Baton waited for the bridge$where but got no reply.",
        tips = networkTips(host),
    )
    val unreachable = PairProblem(
        kind = PairProblemKind.Unreachable,
        title = "Couldn't reach ${host ?: "the computer"}",
        body = "Baton couldn't open a connection to the bridge$where.",
        tips = networkTips(host),
    )

    val message = (chain.firstOrNull { it is BatonException } ?: error).message?.takeIf { it.isNotBlank() }
    val secureFailed = PairProblem(
        kind = PairProblemKind.Identity,
        title = "Secure connection failed",
        body = message ?: "Baton couldn't set up an encrypted connection$where. Make sure the address points at the Baton bridge.",
        tips = networkTips(host),
    )

    return when {
        // The data layer's codes (the bridge answers POST /pair with 410 expired, 429 rate_limited, 401 invalid_code).
        code == "expired" -> expired
        code == "rate_limited" -> rateLimited.copy(body = message ?: rateLimited.body)
        code == "invalid_code" || code == "unauthorized" -> wrongCode
        code == "fingerprint_mismatch" -> identity
        code == BatonException.ALREADY_PAIRED -> PairProblem(
            kind = PairProblemKind.AlreadyPaired,
            title = "Already paired with another certificate",
            body = message ?: "This computer is already paired with a different certificate. Forget it in Baton first, then pair again.",
        )
        code == "tls" -> secureFailed
        code == "unreachable" -> when {
            chain.any { it is UnknownHostException } || has("couldn't find", "unknown host", "unable to resolve") ->
                unknownHost
            chain.any { it is SocketTimeoutException } || has("didn't answer", "timed out", "timeout") ->
                timeout.copy(body = message ?: timeout.body)
            else -> unreachable.copy(body = message ?: unreachable.body)
        }
        code in setOf("bad_request", "bad_response", "bad_fingerprint", "pair_failed") -> PairProblem(
            kind = PairProblemKind.Unknown,
            title = "Pairing didn't work",
            body = message ?: "Something went wrong. Try again with a new code.",
            command = BridgeSetup.NEW_CODE,
        )
        // Transport failures, by exception type.
        chain.any { it is SSLPeerUnverifiedException || it is CertificateException || it is SSLHandshakeException } -> identity
        chain.any { it is UnknownHostException } -> unknownHost
        chain.any { it is SocketTimeoutException } -> timeout
        chain.any { it is ConnectException || it is NoRouteToHostException || it is PortUnreachableException } -> unreachable
        // Anything else, by what the error says.
        has("fingerprint", "certificate", "pin mismatch", "pinning", "tls") -> identity
        has("expired") -> expired
        has("rate_limited", "rate limit", "too many") -> rateLimited
        has("invalid_code", "invalid code", "wrong code") -> wrongCode
        has("unknown host", "unable to resolve", "no address associated") -> unknownHost
        has("timeout", "timed out") -> timeout
        has("unreachable", "refused", "failed to connect", "network", "offline") -> unreachable
        chain.any { it is SSLException } -> secureFailed
        else -> PairProblem(
            kind = PairProblemKind.Unknown,
            title = "Pairing didn't work",
            body = error.message?.takeIf { it.isNotBlank() } ?: "Something went wrong. Try again with a new code.",
            command = BridgeSetup.NEW_CODE,
        )
    }
}

// ------------------------------------------------------------------------------- pairing links

/** The addresses of a pairing link with how each is reached ("192.168.1.20 · LAN"), in the order Baton tries them. */
internal fun linkAddresses(hosts: List<String>): List<String> = hosts.map { it.trim() }.filter { it.isNotEmpty() }.map { h ->
    val route = routeLabel(h)
    if (route != null) "$h · $route" else h
}

/** What the confirmation says about where a link came from. */
internal fun linkSourceNote(external: Boolean): String = if (external) {
    "A link from another app or a web page wants to pair Baton with a computer. Pair only if you just showed a " +
        "pairing code on your own computer, and its fingerprint matches."
} else {
    "Check that the fingerprint matches the one your computer shows before you pair."
}

/**
 * What the review of a pairing link says when the link names a computer this phone already paired: pairing again
 * updates it, or, with another certificate, why Baton won't pair (see [alreadyPairedMessage]).
 */
internal fun knownComputerNote(known: KnownComputer): String = if (known.sameCertificate) {
    "This phone already pairs with this computer, as ${known.name}. Pairing again keeps its name and history and " +
        "updates its addresses."
} else {
    alreadyPairedMessage(known.name)
}
