package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionStatus

/*
 * Words the Session screen shows, as pure functions (JVM tested): effort levels, the scope of an
 * "always" rule, composer labels, contextual quick replies, observed-session copy and the resume
 * command.
 */

/** A quick-reply chip: [label] on the chip, [message] goes into the field. */
internal data class QuickReply(val label: String, val message: String)

internal enum class RuleScope { Session, Always }

internal object SessionText {

    // ------------------------------------------------------------------------------ effort

    /** "xhigh" → "Extra high", "max" → "Max". */
    fun effortLabel(id: String): String = when (id.trim().lowercase()) {
        "" -> "Default"
        "xhigh", "x-high", "extra_high", "extra-high" -> "Extra high"
        "xlow" -> "Extra low"
        else -> id.trim().replace('_', ' ').replace('-', ' ').replaceFirstChar { it.uppercase() }
    }

    /**
     * One line on what a level trades: faster and cheaper at the bottom, deeper and slower at the top.
     * Unknown ids fall back on their position among [count] levels.
     */
    fun effortMeaning(id: String, index: Int, count: Int): String = when (id.trim().lowercase()) {
        "none", "off" -> "No extra thinking. Fastest and cheapest"
        "minimal" -> "Barely thinks. Quick answers, fewest tokens"
        "low" -> "Light thinking. Faster and cheaper"
        "medium" -> "Balanced speed and depth"
        "high" -> "Thinks it through. Slower, more tokens"
        "xhigh", "x-high", "extra_high", "extra-high" -> "Digs deep on hard problems. Slower still"
        "max", "maximum" -> "Thinks as long as it needs. Slowest, most tokens"
        else -> when {
            count <= 1 -> "The agent's reasoning effort"
            index <= 0 -> "Fastest and cheapest of the levels"
            index >= count - 1 -> "Deepest thinking. Slowest, most tokens"
            index * 2 < count - 1 -> "Lighter thinking, quicker answers"
            index * 2 > count - 1 -> "Deeper thinking, slower answers"
            else -> "Balanced speed and depth"
        }
    }

    /** Index of [id] among [efforts] (case-insensitive), or -1. */
    fun effortIndex(efforts: List<String>, id: String?): Int {
        if (id.isNullOrBlank()) return -1
        val wanted = id.trim().lowercase()
        return efforts.indexOfFirst { it.trim().lowercase() == wanted }
    }

    // ------------------------------------------------------------------------------ tool titles

    /**
     * A shell command laid out for a two-line title, so "$ ./" never sits alone on the first line (audit p1). Unicode
     * line breaking allows a break right after the "/" of "./gradlew" and forbids one before ":" even after a space
     * (UAX #14, LB13), so "./gradlew :app:test" could only break after "./". A word joiner (U+2060) keeps a short
     * path prefix ("./", "../", "~/", "/") with its word, and a zero-width space (U+200B) after each space lets the
     * line break there instead. Display only: TalkBack and copying use the command itself.
     */
    fun shellTitleBreaks(command: String): String {
        val out = StringBuilder(command.length + 8)
        var wordStart = 0
        for ((i, c) in command.withIndex()) {
            out.append(c)
            when {
                c == ' ' -> {
                    out.append('\u200B')
                    wordStart = i + 1
                }
                c == '/' && i - wordStart <= 2 && command.substring(wordStart, i).all { it == '.' || it == '~' } &&
                    i + 1 < command.length && command[i + 1] != ' ' -> out.append('\u2060')
            }
        }
        return out.toString()
    }

    // ------------------------------------------------------------------------------ status strip

    /**
     * What the status strip says about the requests docked below, worded by their kind: "Question waiting below",
     * "Plan waiting below", "2 approvals waiting below", or "3 requests waiting below" for a mix.
     */
    fun pendingBelow(kinds: List<ApprovalKind>): String {
        val n = kinds.size
        val noun = when {
            kinds.isNotEmpty() && kinds.all { it == ApprovalKind.Question } -> "question"
            kinds.isNotEmpty() && kinds.all { it == ApprovalKind.Plan } -> "plan"
            kinds.none { it == ApprovalKind.Question || it == ApprovalKind.Plan } -> "approval"
            else -> "request"
        }
        return if (n == 1) "${noun.replaceFirstChar { it.uppercase() }} waiting below" else "$n ${noun}s waiting below"
    }

    // ------------------------------------------------------------------------------ "always" rules

    /** Whether an `allowAlways` rule lasts for this session only or for good (audit m2). */
    fun ruleScope(alwaysLabel: String?): RuleScope {
        val text = alwaysLabel?.lowercase() ?: return RuleScope.Always
        return if ("session" in text || "this turn" in text) RuleScope.Session else RuleScope.Always
    }

    /** The short button label. */
    fun alwaysButtonLabel(scope: RuleScope): String = if (scope == RuleScope.Session) "This session" else "Always"

    /** What the button does, for menus, TalkBack and confirmations. */
    fun alwaysActionLabel(scope: RuleScope): String = if (scope == RuleScope.Session) "Allow for this session" else "Always allow"

    /** The rule line under the request: the bridge's words, without a doubled "Always: Always allow …". */
    fun alwaysRuleLine(label: String): String {
        var text = label.trim()
        if (text.startsWith("always:", ignoreCase = true)) text = text.substring("always:".length).trim()
        if (text.isEmpty()) return ""
        val first = text.substringBefore(' ').lowercase()
        return if (first == "always" || first == "allow" || first == "allows" || first == "remember" || first == "trust") {
            text.replaceFirstChar { it.uppercase() }
        } else {
            "Always allow $text"
        }
    }

    // ------------------------------------------------------------------------------ composer

    /**
     * What a message does while the agent works: Claude queues it for the next safe point, Codex
     * steers the running turn (ux-landscape §4.3, audit m7).
     */
    fun busyVerb(agent: Agent): String = if (agent == Agent.Claude) "Queue" else "Steer"

    fun placeholder(agent: Agent, nudge: Boolean, running: Boolean): String = when {
        nudge -> "Nudge ${agent.displayName}…"
        running && agent == Agent.Claude -> "Queue a message for Claude…"
        running -> "Steer ${agent.displayName}…"
        else -> "Message ${agent.displayName}…"
    }

    /** Send button label for TalkBack. */
    fun sendLabel(agent: Agent, nudge: Boolean, running: Boolean): String = when {
        nudge -> "Send nudge"
        running -> if (agent == Agent.Claude) "Queue message" else "Steer"
        else -> "Send"
    }

    // ------------------------------------------------------------------------------ quick replies

    private val idleReplies = listOf(
        QuickReply("Continue", "Continue"),
        QuickReply("Run the tests", "Run the tests"),
        QuickReply("Commit this", "Commit this"),
        QuickReply("Explain", "Explain the changes you just made"),
    )
    private val questionReplies = listOf(
        QuickReply("Yes", "Yes, go ahead"),
        QuickReply("No", "No, not yet"),
    )
    private val failedReplies = listOf(
        QuickReply("Try again", "Try again"),
        QuickReply("What went wrong?", "What went wrong?"),
    )

    /**
     * Contextual chips (audit m8): Yes/No first when the agent just asked something, retry chips after
     * a failure, nothing while it works.
     */
    fun quickReplies(status: SessionStatus, lastAssistantText: String?): List<QuickReply> = when (status) {
        SessionStatus.Idle -> if (endsWithQuestion(lastAssistantText)) questionReplies + idleReplies.take(2) else idleReplies
        SessionStatus.Error -> failedReplies
        else -> emptyList()
    }

    /** The message's last sentence is a question (ignores trailing markdown, quotes and emoji). */
    fun endsWithQuestion(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        var end = text.length - 1
        while (end >= 0) {
            val c = text[end]
            if (c.isWhitespace() || c in "*_`\"')]}>~" || Character.isSurrogate(c) || c.code in 0x2000..0x2BFF) end-- else break
        }
        return end >= 0 && (text[end] == '?' || text[end] == '？')
    }

    // ------------------------------------------------------------------------------ observed sessions

    /** One name per place a session runs (audit m11: "Desktop app" vs "Claude Desktop"). */
    fun originName(origin: Origin, agent: Agent): String = when (origin) {
        Origin.Baton -> "Baton"
        Origin.Cli -> "Terminal"
        Origin.Desktop -> if (agent == Agent.Claude) "Claude Desktop" else "the Codex app"
        Origin.Ide -> "your IDE"
        Origin.Exec -> "a headless run"
        Origin.Unknown -> "another app"
    }

    /** "Open in Terminal on Studio". */
    fun observedTitle(origin: Origin, agent: Agent, machineName: String): String =
        "Open in ${originName(origin, agent)} on $machineName"

    /** Second line of the observed bars, true to the session's status (audit m11). */
    fun observedStatus(agent: Agent, status: SessionStatus, origin: Origin): String {
        val name = agent.displayName
        val where = originName(origin, agent)
        return when (status) {
            SessionStatus.Running -> "$name is working there"
            SessionStatus.Waiting -> "$name is waiting for an answer in $where"
            SessionStatus.Idle -> "$name is ready for the next message"
            SessionStatus.Error -> "$name's last turn failed"
            SessionStatus.Ended -> "The session has ended there"
        }
    }

    // ------------------------------------------------------------------------------ fan-out

    /** "Fan-out 2/3" (index is 0-based on the wire). */
    fun fanOutChip(group: SessionGroup): String {
        val size = group.size.coerceAtLeast(1)
        val n = (group.index + 1).coerceIn(1, size)
        return "Fan-out $n/$size"
    }

    /** "Run 2 of 3 of a fan-out" for TalkBack and the details sheet. */
    fun fanOutSpoken(group: SessionGroup): String {
        val size = group.size.coerceAtLeast(1)
        val n = (group.index + 1).coerceIn(1, size)
        return "Run $n of $size in a fan-out"
    }

    // ------------------------------------------------------------------------------ resolved requests

    /**
     * The transcript note left when a request is answered (audit m14): "Run command · allowed from
     * Baton", "Edit file · denied on Studio", "Claude has a question · timed out".
     */
    fun resolvedNote(title: String, decision: String, resolvedBy: String, machineName: String): String {
        val what = when (decision) {
            "allow" -> "allowed"
            "allowAlways" -> "allowed, rule saved"
            "deny" -> "denied"
            else -> "withdrawn"
        }
        val where = when (resolvedBy) {
            "phone" -> "from Baton"
            "local" -> "on $machineName"
            "timeout" -> "after it timed out"
            else -> null
        }
        val outcome = when {
            resolvedBy == "unknown" || decision == "unknown" -> "no longer waiting (answered elsewhere, expired or withdrawn)"
            resolvedBy == "timeout" -> "timed out"
            resolvedBy == "cancelled" || decision == "cancelled" -> "withdrawn by the agent"
            where != null -> "$what $where"
            else -> what
        }
        return "${title.ifBlank { "Request" }} · $outcome"
    }

    // ------------------------------------------------------------------------------ resume

    /** `cd '<cwd>' && claude --resume <id>`, so it works from any folder (audit p2). */
    fun resumeWithCd(cwd: String, command: String): String {
        val cmd = command.trim()
        val dir = cwd.trim()
        if (dir.isEmpty() || cmd.startsWith("cd ")) return cmd
        return "cd ${shellQuote(dir)} && $cmd"
    }

    /** Single-quotes [s] for POSIX shells unless it only has safe characters. */
    fun shellQuote(s: String): String {
        if (s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "/._-~+@%:," }) return s
        return "'" + s.replace("'", "'\\''") + "'"
    }
}
