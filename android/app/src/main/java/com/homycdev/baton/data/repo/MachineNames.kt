package com.homycdev.baton.data.repo

import com.homycdev.baton.data.net.Fingerprints

/**
 * Computer names the way bridges store them (`machine.rename`, PROTOCOL §3; bridge `sanitizeName`): control
 * characters become spaces, whitespace collapses, the result is trimmed and cut to [MAX_LENGTH]. An empty name asks
 * the bridge to restore its host name. Pure.
 */
internal object MachineNames {
    const val MAX_LENGTH = 64

    /** Shown when a rename could only be saved on this phone; the computer gets it on the next connection. */
    const val SAVED_ON_PHONE_MESSAGE = "Saved on this phone. The computer gets the new name when it's back online."

    private val CONTROL = Regex("[\\u0000-\\u001f\\u007f]")

    /**
     * White space exactly as the bridge's JavaScript `\s` sees it (ASCII space and tab-likes, NBSP, every space
     * separator, line/paragraph separators and the BOM), spelled out so the JVM and Android agree: Android compiles
     * regexes with ICU, which rejects Java's `(?U)` flag (the class then fails to load and renaming crashes), and
     * a bare `\s` means ASCII only on the JVM but Unicode white space on Android.
     */
    private val SPACES = Regex("[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]+")
    private val LOCAL_SUFFIX = Regex("\\.local\\.?$", RegexOption.IGNORE_CASE)

    fun clean(raw: String): String {
        val cleaned = raw.replace(CONTROL, " ").replace(SPACES, " ").trim()
        if (cleaned.length <= MAX_LENGTH) return cleaned
        var cut = cleaned.take(MAX_LENGTH)
        if (cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        return cut.trimEnd()
    }

    /** C1 controls ([clean] turns C0 controls and DEL into spaces, and collapses line and paragraph separators). */
    private val UNSAFE = Regex("[\\u0080-\\u009f]")

    /** Bidirectional marks, embeddings, overrides and isolates: they can make a name read as another one. */
    private val BIDI = Regex("[\\u061c\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]")

    /**
     * A computer name that comes from outside Baton (the `name` of a pairing link from a web page or another app) made
     * safe to show: no control or bidirectional-formatting characters, white space collapsed, at most [MAX_LENGTH].
     */
    fun forDisplay(raw: String): String = clean(raw.replace(BIDI, "").replace(UNSAFE, " "))

    /** What a bridge falls back to for "" (bridge `defaultMachineName`): the host name without ".local". */
    fun fromHostname(hostname: String): String = hostname.trim().replace(LOCAL_SUFFIX, "").trim().ifEmpty { "computer" }
}

/** Message for a rename that only this phone keeps, because the computer's bridge predates `machine.rename`. */
internal fun savedOnPhoneOldBridge(machineName: String): String =
    "Saved on this phone. Update Baton bridge on $machineName to rename it for every phone."

/**
 * Why a pairing stopped: it would give [name], already paired with this phone, a different certificate. Pairing codes
 * and links name a computer by its id, which is no secret, so Baton never swaps the certificate it trusts for a paired
 * computer; after a reinstall or a reset of the bridge the user forgets the computer, then pairs again.
 */
internal fun alreadyPairedMessage(name: String): String =
    "$name is already paired with this phone, with a different certificate, and Baton won't replace it. If you " +
        "reinstalled or reset Baton bridge there, forget $name in its Computer settings first, then pair again."

/** The pairing reply came from a different computer than the pairing link named. */
internal fun wrongComputerMessage(name: String): String =
    "The computer that answered isn't $name from the pairing code, so Baton stopped. Make sure you're pairing with " +
        "the right computer, then show a new code."

/** Whether this pairing already trusts the certificate with [fingerprint] (any case, with or without colons). */
internal fun PairedMachine.trustsCertificate(fingerprint: String): Boolean =
    Fingerprints.normalize(this.fingerprint) == Fingerprints.normalize(fingerprint)
