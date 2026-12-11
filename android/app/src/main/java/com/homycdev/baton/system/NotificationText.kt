package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.repo.ApprovalEntry

/** Notification copy. Pure Kotlin so it is unit-tested; spans and icons are added by [BatonNotifications]. */
internal object NotificationText {

    /** "Claude wants to run a command", "Codex wants to edit auth.ts", "Claude has a question". */
    fun approvalTitle(a: Approval): String {
        val agent = a.agent.displayName
        return when (a.kind) {
            ApprovalKind.Command -> "$agent wants to run a command"
            ApprovalKind.Edit -> {
                val file = fileName(a.summary)
                if (file.isBlank() || file.contains(' ')) "$agent wants to edit a file" else "$agent wants to edit $file"
            }
            ApprovalKind.Tool -> "$agent wants to use ${toolName(a)}"
            ApprovalKind.Permissions -> "$agent asks for more access"
            ApprovalKind.Question -> {
                val n = a.questions?.size ?: 0
                if (n > 1) "$agent has $n questions" else "$agent has a question"
            }
            ApprovalKind.Plan -> "$agent has a plan for you"
        }
    }

    /** One line for the collapsed notification. */
    fun approvalText(a: Approval): String = when (a.kind) {
        ApprovalKind.Question -> (a.questions?.firstOrNull()?.question?.takeIf { it.isNotBlank() } ?: a.summary).oneLine()
        ApprovalKind.Plan -> a.summary.ifBlank { "Review the plan before it starts" }.oneLine()
        else -> a.summary.ifBlank { a.title }.oneLine()
    }

    /** Lock-screen title that reveals nothing about the command or file. */
    fun publicApprovalTitle(a: Approval): String = when (a.kind) {
        ApprovalKind.Question -> "${a.agent.displayName} has a question"
        ApprovalKind.Plan -> "${a.agent.displayName} has a plan for you"
        else -> "${a.agent.displayName} needs your approval"
    }

    /** Text blocks for the expanded notification, top to bottom (the first one is the summary). */
    fun approvalDetails(entry: ApprovalEntry): ApprovalDetails {
        val a = entry.approval
        val summary = when (a.kind) {
            ApprovalKind.Question -> a.questions?.firstOrNull()?.question?.takeIf { it.isNotBlank() } ?: a.summary
            else -> a.summary.ifBlank { a.title }
        }.trim().take(500)
        val extra = buildList {
            when (a.kind) {
                ApprovalKind.Edit -> a.diff?.let { diff ->
                    val (added, removed) = diffStats(diff)
                    if (added + removed > 0) add("+$added −$removed")
                }
                ApprovalKind.Question -> {
                    val questions = a.questions.orEmpty()
                    questions.firstOrNull()?.let { q ->
                        q.options.take(4).forEach { o ->
                            add("• ${o.label}" + (o.description?.takeIf { it.isNotBlank() }?.let { " — ${it.oneLine(90)}" } ?: ""))
                        }
                        if (q.multiSelect) add("Pick one or more in Baton")
                    }
                    if (questions.size > 1) add("+${questions.size - 1} more ${if (questions.size == 2) "question" else "questions"} in Baton")
                }
                ApprovalKind.Plan -> a.detail?.let { plan -> markdownExcerpt(plan, 420).takeIf { it.isNotBlank() }?.let(::add) }
                else -> Unit
            }
        }
        val reason = a.reason?.trim()?.takeIf { it.isNotEmpty() }?.take(400)
        val footer = listOfNotNull(
            riskLabel(a.risk).takeIf { a.kind != ApprovalKind.Question && a.kind != ApprovalKind.Plan },
            (a.cwd ?: entry.session?.cwd)?.takeIf { it.isNotBlank() }?.let(::shortPath),
        ).joinToString(" · ")
        return ApprovalDetails(summary, extra, reason, footer.ifBlank { null })
    }

    /** "Studio · storefront" for the notification header. */
    fun where(entry: ApprovalEntry): String =
        listOfNotNull(entry.machineName.takeIf { it.isNotBlank() }, entry.session?.projectName?.takeIf { it.isNotBlank() })
            .joinToString(" · ")

    /** Verb shown while a decision is on its way. */
    fun sendingText(decision: String, kind: ApprovalKind?): String = when {
        decision == Decision.DENY ->
            if (kind == ApprovalKind.Question) "Dismissing…" else if (kind == ApprovalKind.Plan) "Sending feedback…" else "Denying…"
        kind == ApprovalKind.Question -> "Sending your answer…"
        kind == ApprovalKind.Plan -> "Approving the plan…"
        else -> "Allowing…"
    }

    // ------------------------------------------------------------------------------- deny with note

    /** Longest note sent from a notification. */
    const val NOTE_MAX = 2_000

    /**
     * The text-reply action that denies with a note (the agent is told why, or what to do instead), or null where a
     * note means nothing: a question's "deny" only dismisses it. For a plan, denying keeps planning, so the note is
     * feedback on the plan.
     */
    fun denyNote(kind: ApprovalKind, agent: Agent): DenyNote? = when (kind) {
        ApprovalKind.Question -> null
        ApprovalKind.Plan -> DenyNote(label = "Give feedback", hint = "What should ${agent.displayName} change?")
        else -> DenyNote(label = "Deny with note", hint = "Tell ${agent.displayName} why, or what to do instead")
    }

    /** The message an answer from a notification carries: the typed note, trimmed and capped; only with a denial. */
    fun denyMessage(decision: String, note: CharSequence?): String? {
        if (decision != Decision.DENY) return null
        val text = note?.toString()?.trim().orEmpty()
        return when {
            text.isEmpty() -> null
            text.length <= NOTE_MAX -> text
            else -> text.take(NOTE_MAX).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
        }
    }

    // ------------------------------------------------------------------------------- fan-outs

    /** "3 runs finished · pick the best". */
    fun fanOutFinishedTitle(runs: Int): String = "$runs runs finished · pick the best"

    /** "Both done", "All 3 done", "2 done · 1 failed", "1 done · 1 stopped". */
    fun fanOutOutcome(done: Int, failed: Int, stopped: Int): String {
        val total = done + failed + stopped
        if (total > 0 && done == total) return if (total == 2) "Both done" else "All $total done"
        return listOfNotNull(
            "$done done".takeIf { done > 0 },
            "$failed failed".takeIf { failed > 0 },
            "$stopped stopped".takeIf { stopped > 0 },
        ).joinToString(" · ")
    }

    fun noticeTitle(n: Notice): String = n.title.ifBlank {
        when (n.kind) {
            NoticeKind.TurnComplete -> "Turn finished"
            NoticeKind.Error -> "A turn failed"
            NoticeKind.NeedsInput -> "An agent needs your input"
            NoticeKind.SessionStarted -> "Session started"
            NoticeKind.SessionEnded -> "Session ended"
            NoticeKind.Info -> "Baton"
        }
    }

    fun noticeText(n: Notice): String = n.body?.takeIf { it.isNotBlank() }?.oneLine(200) ?: when (n.kind) {
        NoticeKind.TurnComplete -> "Ready for your next message"
        NoticeKind.Error -> "Open the session to see what went wrong"
        NoticeKind.NeedsInput -> "Open the session to answer"
        else -> ""
    }

    fun riskLabel(risk: Risk): String = when (risk) {
        Risk.Low -> "Low risk"
        Risk.Medium -> "Medium risk"
        Risk.High -> "High risk"
    }

    /** "Use WebFetch" → "WebFetch"; falls back to the summary's first word, then "a tool". */
    fun toolName(a: Approval): String {
        val title = a.title.trim()
        val name = if (title.startsWith("Use ", ignoreCase = true)) title.substring(4).trim() else ""
        return name.takeIf { it.isNotEmpty() && it.length <= 32 } ?: "a tool"
    }

    fun fileName(path: String): String = path.trim().trimEnd('/').substringAfterLast('/')

    /** Added / removed line counts of a unified diff (headers excluded). */
    fun diffStats(diff: String): Pair<Int, Int> {
        var added = 0
        var removed = 0
        diff.lineSequence().forEach { line ->
            when {
                line.startsWith("+++") || line.startsWith("---") -> Unit
                line.startsWith("+") -> added++
                line.startsWith("-") -> removed++
            }
        }
        return added to removed
    }

    /** Plain-text excerpt of markdown for notifications (headings, emphasis, fences and links flattened). */
    fun markdownExcerpt(markdown: String, max: Int): String {
        val out = StringBuilder()
        var inFence = false
        for (raw in markdown.lineSequence()) {
            val line = raw.trimEnd()
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                continue
            }
            if (inFence) continue
            var t = line.trim()
            if (t.isEmpty()) continue
            t = t.replace(Regex("^#{1,6}\\s*"), "")
                .replace(Regex("^>\\s?"), "")
                .replace(Regex("^[-*+]\\s+"), "• ")
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
                .replace(Regex("(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])"), "$1")
                .replace(Regex("`([^`]+)`"), "$1")
                .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
            if (out.isNotEmpty()) out.append('\n')
            out.append(t)
            if (out.length >= max) break
        }
        val s = out.toString()
        return if (s.length <= max) s else s.take(max - 1).trimEnd() + "…"
    }

    /** "/Users/me/code/app" → "~/code/app". */
    fun shortPath(path: String): String {
        val m = Regex("^(/Users/[^/]+|/home/[^/]+)").find(path)
        return if (m != null) "~" + path.substring(m.value.length) else path
    }
}

internal data class ApprovalDetails(
    val summary: String,
    val extra: List<String>,
    val reason: String?,
    val footer: String?,
)

/** A "deny with note" action: its button [label] and the [hint] in the text field. */
internal data class DenyNote(val label: String, val hint: String)
