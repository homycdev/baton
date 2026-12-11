package com.homycdev.baton.data.repo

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
    private val SPACES = Regex("(?U)\\s+")
    private val LOCAL_SUFFIX = Regex("\\.local\\.?$", RegexOption.IGNORE_CASE)

    fun clean(raw: String): String {
        val cleaned = raw.replace(CONTROL, " ").replace(SPACES, " ").trim()
        if (cleaned.length <= MAX_LENGTH) return cleaned
        var cut = cleaned.take(MAX_LENGTH)
        if (cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        return cut.trimEnd()
    }

    /** What a bridge falls back to for "" (bridge `defaultMachineName`): the host name without ".local". */
    fun fromHostname(hostname: String): String = hostname.trim().replace(LOCAL_SUFFIX, "").trim().ifEmpty { "computer" }
}

/** Message for a rename that only this phone keeps, because the computer's bridge predates `machine.rename`. */
internal fun savedOnPhoneOldBridge(machineName: String): String =
    "Saved on this phone. Update Baton bridge on $machineName to rename it for every phone."
