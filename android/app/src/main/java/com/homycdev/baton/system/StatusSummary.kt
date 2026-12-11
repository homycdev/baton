package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry

/*
 * Pure summaries of "what are my agents doing" shared by the ongoing status / Live Update
 * notification, the Quick Settings tile and the notifier. No Android types here, so it is
 * covered by JVM unit tests.
 */

internal data class SessionRef(val machineId: String, val sessionId: String)

/** One frame of the world, reduced to what the system surfaces need. */
internal data class StatusSnapshot(
    val paired: Int,
    val online: Int,
    val connecting: Int,
    /** Online machine names, in repository order. */
    val onlineNames: List<String>,
    /** Running sessions on online machines, newest activity first. */
    val working: List<SessionEntry>,
    /** Pending approvals, oldest first. */
    val approvals: List<ApprovalEntry>,
    /** Sessions waiting for something the phone can't answer (e.g. a prompt in a terminal). */
    val waitingElsewhere: List<SessionEntry>,
    /** Running + waiting sessions (the turns in progress). */
    val active: List<SessionEntry>,
) {
    /** Distinct sessions that need the user. */
    val needsYou: Int
        get() = (approvals.map { SessionRef(it.machineId, it.approval.sessionId) } +
            waitingElsewhere.map { SessionRef(it.machineId, it.session.id) }).distinct().size
}

internal data class ProgressInfo(val done: Int, val total: Int, val current: String?, val waiting: Boolean) {
    /** Position on a 100-per-step scale; half a step into the step in progress. */
    val position: Int
        get() = (done.coerceIn(0, total) * STEP + if (done < total) STEP / 2 else 0)

    companion object {
        const val STEP = 100
    }
}

/** Everything the ongoing status notification shows. Stable for equal inputs (no clock reads). */
internal data class StatusPresentation(
    val title: String,
    /** Lock-screen safe title: counts only, no project names or commands. */
    val publicTitle: String,
    val text: String?,
    /** Status-bar chip text for a promoted Live Update; at most 6 characters, so it always shows whole. */
    val chip: String?,
    /** A turn is in progress or something needs the user: worth promoting. */
    val active: Boolean,
    /** Turn start of the single running session (status-bar timer), when no chip text applies. */
    val chronometerBase: Long?,
    val progress: ProgressInfo?,
    /** Where a tap should go; null = Home. */
    val focus: SessionRef?,
    val needsYou: Int,
    val working: Int,
)

internal enum class TileTarget { Session, Inbox, Machines }

internal data class TileModel(
    val active: Boolean,
    val subtitle: String,
    val description: String,
    val target: TileTarget,
    val session: SessionRef? = null,
)

internal object StatusSummary {

    /** The chip shows text under 7 characters whole; longer text may be cut or replaced by the icon. */
    const val MAX_CHIP_CHARS = 6

    fun snapshot(
        machines: List<MachineState>,
        sessions: List<SessionEntry>,
        approvals: List<ApprovalEntry>,
    ): StatusSnapshot {
        val online = machines.filter { it.link == LinkState.Online }
        val onlineIds = online.map { it.id }.toSet()
        val live = sessions.filter { it.online && it.machineId in onlineIds }
        val pending = approvals.filter { it.machineId in onlineIds }.sortedBy { it.approval.createdAt }
        val withApproval = pending.map { SessionRef(it.machineId, it.approval.sessionId) }.toSet()
        val working = live.filter { it.session.status == SessionStatus.Running }
            .sortedByDescending { it.session.updatedAt }
        val waitingElsewhere = live.filter {
            it.session.status == SessionStatus.Waiting && SessionRef(it.machineId, it.session.id) !in withApproval
        }
        val active = live.filter {
            it.session.status == SessionStatus.Running || it.session.status == SessionStatus.Waiting
        }
        return StatusSnapshot(
            paired = machines.size,
            online = online.size,
            connecting = machines.count { it.link == LinkState.Connecting },
            onlineNames = online.map { it.displayName },
            working = working,
            approvals = pending,
            waitingElsewhere = waitingElsewhere,
            active = active,
        )
    }

    fun presentation(s: StatusSnapshot): StatusPresentation {
        val needs = s.needsYou
        val working = s.working.size
        val focus = focus(s)
        val progress = progress(s)
        val single = s.active.singleOrNull()
        val title = when {
            needs > 0 && working > 0 -> "${agents(working)} working · ${needsPhrase(needs)}"
            needs > 0 -> {
                val only = s.approvals.singleOrNull()
                when {
                    only != null && s.waitingElsewhere.isEmpty() -> "${only.approval.agent.displayName} needs you"
                    needs == 1 -> "${(s.waitingElsewhere.firstOrNull()?.session?.agent ?: s.approvals.first().approval.agent).displayName} needs you"
                    else -> "$needs agents need you"
                }
            }
            working == 1 && progress != null && single != null ->
                "${single.session.agent.displayName} · ${projectOf(single)}"
            working == 1 -> "${s.working.first().session.agent.displayName} is working"
            working > 1 -> "$working agents working"
            s.online > 0 -> "All quiet"
            s.connecting > 0 -> "Connecting…"
            s.paired > 0 -> "Not connected"
            else -> "Baton"
        }
        val publicTitle = when {
            needs > 0 && working > 0 -> "${agents(working)} working · ${needsPhrase(needs)}"
            needs > 0 -> if (needs == 1) "An agent needs you" else "$needs agents need you"
            working > 0 -> "${agents(working)} working"
            s.online > 0 -> "All quiet"
            else -> title
        }
        val text = when {
            needs > 0 -> {
                val first = s.approvals.firstOrNull()
                if (first != null) {
                    val line = NotificationText.approvalText(first.approval)
                    val project = first.session?.projectName?.takeIf { it.isNotBlank() }
                    if (s.approvals.size == 1 && s.waitingElsewhere.isEmpty()) {
                        listOfNotNull(project, line).joinToString(" · ")
                    } else {
                        "${first.approval.agent.displayName}${project?.let { " · $it" } ?: ""}: $line"
                    }
                } else {
                    val w = s.waitingElsewhere.first()
                    val what = w.session.waitingFor?.takeIf { it.isNotBlank() } ?: "input"
                    "${projectOf(w)} · waiting for $what"
                }
            }
            progress != null -> {
                val step = (progress.done + 1).coerceAtMost(progress.total)
                val current = progress.current?.takeIf { it.isNotBlank() }
                if (current != null && progress.done < progress.total) "Step $step of ${progress.total} · $current"
                else "${progress.done} of ${progress.total} steps done"
            }
            working == 1 -> {
                val e = s.working.first()
                listOfNotNull(projectOf(e), e.session.lastActivity?.oneLine(140)).joinToString(" · ")
            }
            working > 1 -> {
                val e = s.working.first()
                val activity = e.session.lastActivity?.oneLine(120)
                "${e.session.agent.displayName} · ${projectOf(e)}" + (activity?.let { ": $it" } ?: "")
            }
            s.online > 0 -> "Connected to ${names(s.onlineNames)}"
            s.connecting > 0 -> "Reaching your computers…"
            s.paired > 0 -> "Baton will reconnect when your computers are reachable"
            else -> null
        }
        val chronometerBase = if (needs == 0 && working == 1 && progress == null) {
            s.working.first().session.turnStartedAt?.takeIf { it > 0 }
        } else {
            null
        }
        return StatusPresentation(
            title = title,
            publicTitle = publicTitle,
            text = text,
            chip = chip(s, progress),
            active = needs > 0 || working > 0,
            chronometerBase = chronometerBase,
            progress = progress,
            focus = focus,
            needsYou = needs,
            working = working,
        )
    }

    /**
     * Status-bar chip text (Live Update `setShortCriticalText`). Text under 7 characters is always
     * shown whole, so every value fits in [MAX_CHIP_CHARS]: "Allow?", "Reply", "2 wait", "3/7", "2 busy".
     */
    fun chip(s: StatusSnapshot, progress: ProgressInfo? = progress(s)): String? {
        val text = when {
            s.approvals.isNotEmpty() -> {
                val distinct = s.approvals.map { SessionRef(it.machineId, it.approval.sessionId) }.distinct()
                if (s.approvals.size == 1 && s.waitingElsewhere.isEmpty()) {
                    when (s.approvals.first().approval.kind) {
                        ApprovalKind.Question -> "Reply"
                        ApprovalKind.Plan -> "Review"
                        else -> "Allow?"
                    }
                } else if (distinct.size + s.waitingElsewhere.size <= 9) {
                    "${distinct.size + s.waitingElsewhere.size} wait"
                } else {
                    "Review"
                }
            }
            s.waitingElsewhere.isNotEmpty() -> "Input"
            progress != null && s.working.size <= 1 -> {
                val t = "${progress.done}/${progress.total}"
                if (t.length <= MAX_CHIP_CHARS) t else "${progress.done * 100 / progress.total.coerceAtLeast(1)}%"
            }
            s.working.size > 1 -> if (s.working.size <= 9) "${s.working.size} busy" else "Busy"
            else -> null
        }
        return text?.take(MAX_CHIP_CHARS)
    }

    fun tile(s: StatusSnapshot): TileModel {
        val needs = s.needsYou
        val working = s.working.size
        val focus = focus(s)
        return when {
            s.paired == 0 -> TileModel(false, "Not paired", "Baton: no computers paired yet", TileTarget.Machines)
            s.online == 0 -> {
                val subtitle = if (s.connecting > 0) "Connecting…" else "Not connected"
                TileModel(false, subtitle, "Baton: $subtitle", TileTarget.Inbox)
            }
            needs > 0 -> {
                val subtitle = if (needs == 1) "1 needs you" else "$needs need you"
                val target = if (needs == 1 && focus != null) TileTarget.Session else TileTarget.Inbox
                TileModel(
                    active = true,
                    subtitle = subtitle,
                    description = "Baton: ${if (needs == 1) "an agent needs you" else "$needs agents need you"}",
                    target = target,
                    session = if (target == TileTarget.Session) focus else null,
                )
            }
            working > 0 -> TileModel(false, "$working working", "Baton: ${agents(working)} working", TileTarget.Inbox)
            else -> TileModel(false, "All quiet", "Baton: all quiet", TileTarget.Inbox)
        }
    }

    /** The one session a tap should open, when there is exactly one obvious candidate. */
    fun focus(s: StatusSnapshot): SessionRef? {
        if (s.approvals.isNotEmpty()) {
            val refs = s.approvals.map { SessionRef(it.machineId, it.approval.sessionId) }.distinct()
            return if (refs.size == 1 && s.waitingElsewhere.isEmpty()) refs.first() else null
        }
        val waiting = s.waitingElsewhere.singleOrNull()
        if (waiting != null && s.working.isEmpty()) return SessionRef(waiting.machineId, waiting.session.id)
        val running = s.working.singleOrNull()
        if (running != null && s.waitingElsewhere.isEmpty()) return SessionRef(running.machineId, running.session.id)
        return null
    }

    /** Plan progress of the only turn in progress, if it reports one. */
    fun progress(s: StatusSnapshot): ProgressInfo? {
        val only = s.active.singleOrNull() ?: return null
        val p = only.session.progress ?: return null
        if (p.total <= 0) return null
        val waiting = only.session.status == SessionStatus.Waiting ||
            s.approvals.any { it.machineId == only.machineId && it.approval.sessionId == only.session.id }
        return ProgressInfo(p.done.coerceIn(0, p.total), p.total, p.current, waiting)
    }

    private fun projectOf(e: SessionEntry): String =
        e.session.projectName.ifBlank { e.session.title.ifBlank { e.machineName } }

    private fun agents(n: Int): String = if (n == 1) "1 agent" else "$n agents"

    private fun needsPhrase(n: Int): String = if (n == 1) "1 needs you" else "$n need you"

    private fun names(list: List<String>): String = when (list.size) {
        0 -> "your computers"
        1 -> list[0]
        2 -> "${list[0]} and ${list[1]}"
        else -> "${list.size} computers"
    }
}

/** Collapses whitespace to one line and ellipsizes at [max] characters. */
internal fun String.oneLine(max: Int = 160): String {
    val flat = replace(Regex("\\s+"), " ").trim()
    return if (flat.length <= max) flat else flat.take(max - 1).trimEnd() + "…"
}
