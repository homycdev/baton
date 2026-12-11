package com.homycdev.baton.ui.screens.machines

import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.repo.LinkState

/*
 * Pure text helpers for the Computers screen (no Android or Compose dependencies, unit-tested).
 */

/**
 * How to set up the bridge on a computer: the one source of truth for every screen that explains it (README.md
 * "Set up a computer"). The npm package is `baton-bridge` and its command is `baton`; it isn't published yet, so it is
 * built from the repository (never `npx baton`, which is an unrelated package).
 */
internal object BridgeSetup {
    const val NODE = "Node.js 22 or newer"
    const val REQUIREMENTS = "Needs $NODE, and Claude Code or Codex installed and signed in"
    const val CLONE = "git clone https://github.com/homycdev/baton.git"
    const val ENTER = "cd baton/bridge"
    const val INSTALL = "npm install && npm run build && npm install -g ."
    const val START = "baton start"
    const val SERVICE = "baton service install"
    const val NEW_CODE = "baton pair"
    const val STATUS = "baton status"

    /** The install commands, in order. */
    val install: List<String> = listOf(CLONE, ENTER, INSTALL)
}

/**
 * How the phone reaches a computer, from the address in use: "Tailscale", "LAN" or null when the
 * address doesn't say (a plain DNS name).
 */
internal fun routeLabel(host: String?): String? {
    if (host.isNullOrBlank()) return null
    val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    if (h.endsWith(".ts.net")) return "Tailscale"
    if (h.endsWith(".local")) return "LAN"
    ipv4Octets(h)?.let { (a, b) ->
        return when {
            a == 100 && b in 64..127 -> "Tailscale" // CGNAT range used by Tailscale
            a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) -> "LAN"
            a == 169 && b == 254 -> "LAN"
            a == 127 -> "This device"
            else -> "Internet"
        }
    }
    if (':' in h) {
        return when {
            h.startsWith("fd7a:115c:a1e0") -> "Tailscale" // Tailscale's IPv6 ULA prefix
            h.startsWith("fe80") || h.startsWith("fd") || h.startsWith("fc") -> "LAN"
            h == "::1" -> "This device"
            else -> "Internet"
        }
    }
    return null
}

private fun ipv4Octets(host: String): Pair<Int, Int>? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = parts.map { p -> p.toIntOrNull()?.takeIf { it in 0..255 && p.isNotEmpty() && p.length <= 3 } ?: return null }
    return octets[0] to octets[1]
}

/** "2 min" / "90 s". */
internal fun idleText(seconds: Int): String =
    if (seconds > 0 && seconds % 60 == 0) "${seconds / 60} min" else "$seconds s"

/** One-line explanation under the Away mode control (docs/ARCHITECTURE.md "Away mode"). */
internal fun awayExplanation(mode: AwayMode, idleSeconds: Int): String = when (mode) {
    AwayMode.Auto ->
        "Terminal permission prompts come to your phone when this computer is locked or idle for ${idleText(idleSeconds)}."
    AwayMode.On -> "Every terminal permission prompt comes to your phone right away."
    AwayMode.Off -> "Terminal permission prompts stay on the computer. Sessions started from Baton still ask your phone."
}

internal fun osLabel(os: OsKind?): String? = when (os) {
    OsKind.MacOs -> "macOS"
    OsKind.Linux -> "Linux"
    OsKind.Windows -> "Windows"
    null -> null
}

/** "macOS · arm64 · bridge 0.1.0" (parts that are unknown are left out). */
internal fun machineMeta(os: OsKind?, arch: String?, bridgeVersion: String?, hostname: String?): String {
    val parts = buildList {
        osLabel(os)?.let(::add)
        arch?.takeIf { it.isNotBlank() }?.let(::add)
        bridgeVersion?.takeIf { it.isNotBlank() }?.let { add("bridge $it") }
    }
    return parts.ifEmpty { listOfNotNull(hostname?.takeIf { it.isNotBlank() }) }.joinToString(" · ")
}

/**
 * [lead] ("Studio's identity changed.") with what to do: Baton never pairs over a changed certificate (a pairing code
 * could name any computer), so the way back is Forget in Computer settings, then pairing again.
 */
internal fun identityChangedAdvice(lead: String): String =
    "$lead If you reinstalled or reset its bridge, forget it in Computer settings, then pair again."

/** True when a connection error means the computer's certificate no longer matches the pin. */
internal fun isIdentityError(error: String?): Boolean {
    val e = error?.lowercase() ?: return false
    return "fingerprint" in e || "certificate" in e || "pin mismatch" in e || "identity" in e
}

/** Session counts shown on a computer card. */
internal data class MachineSessionStats(val working: Int = 0, val needsYou: Int = 0, val live: Int = 0, val total: Int = 0)

/** "2 working · 1 needs you · 6 chats", or null when there is nothing to say. */
internal fun sessionSummary(stats: MachineSessionStats): String? {
    if (stats.total == 0) return null
    val parts = buildList {
        if (stats.working > 0) add("${stats.working} working")
        if (stats.needsYou > 0) add("${stats.needsYou} need${if (stats.needsYou == 1) "s" else ""} you")
        add(if (stats.total == 1) "1 chat" else "${stats.total} chats")
    }
    return parts.joinToString(" · ")
}

/** Order used for the "2 online · 1 offline" subtitle. */
internal fun linkCountsSummary(links: List<LinkState>): String {
    if (links.isEmpty()) return "No computers yet"
    val online = links.count { it == LinkState.Online }
    val connecting = links.count { it == LinkState.Connecting }
    val problems = links.count { it == LinkState.Unauthorized || it == LinkState.Error }
    val offline = links.count { it == LinkState.Offline }
    return buildList {
        if (online > 0) add("$online online")
        if (connecting > 0) add("$connecting connecting")
        if (problems > 0) add("$problems need${if (problems == 1) "s" else ""} attention")
        if (offline > 0) add("$offline offline")
    }.joinToString(" · ")
}

/**
 * The Computers tab subtitle. When this phone has no network, that is the news: the computers aren't the problem,
 * so their link states (all offline by then) aren't counted.
 */
internal fun computersSubtitle(links: List<LinkState>, phoneOnline: Boolean): String =
    if (!phoneOnline && links.isNotEmpty()) "This phone is offline" else linkCountsSummary(links)

/** "Online · 12 ms · LAN". */
internal fun onlineText(latencyMs: Long?, route: String?): String = buildList {
    add("Online")
    latencyMs?.takeIf { it >= 0 }?.let { add("$it ms") }
    route?.let(::add)
}.joinToString(" · ")

/** "Offline since 14:02" (today), "Offline since Tue 09:30" (this week), "Offline since Mar 4". */
internal fun offlineSince(lastSeen: Long?, now: Long = System.currentTimeMillis()): String {
    if (lastSeen == null || lastSeen <= 0) return "Offline"
    val then = java.util.Calendar.getInstance().apply { timeInMillis = lastSeen }
    val today = java.util.Calendar.getInstance().apply { timeInMillis = now }
    val sameDay = then.get(java.util.Calendar.YEAR) == today.get(java.util.Calendar.YEAR) &&
        then.get(java.util.Calendar.DAY_OF_YEAR) == today.get(java.util.Calendar.DAY_OF_YEAR)
    val pattern = when {
        sameDay -> "HH:mm"
        now - lastSeen in 0 until 6 * 86_400_000L -> "EEE HH:mm"
        else -> "MMM d"
    }
    val label = java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault()).format(java.util.Date(lastSeen))
    return "Offline since $label"
}

internal fun agentProductName(agent: com.homycdev.baton.data.protocol.Agent): String =
    if (agent == com.homycdev.baton.data.protocol.Agent.Claude) "Claude Code" else "Codex"

/** Version line for an agent tile: "2.1.132", "Not installed", or the bridge's reason. */
internal fun agentStatusText(info: com.homycdev.baton.data.protocol.AgentInfo?): String = when {
    info == null -> "Not checked yet"
    info.available -> info.version?.takeIf { it.isNotBlank() } ?: "Installed"
    !info.error.isNullOrBlank() && !info.error.contains("not found", ignoreCase = true) -> info.error
    else -> "Not installed"
}
