package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry

/*
 * Pure summaries of "what are my agents doing" shared by the ongoing status / Live Update
 * notification, the approvals group summary, the Quick Settings tile and the notifier. No Android
 * types here, so it is covered by JVM unit tests.
 *
 * Rules (docs/DESIGN.md §9):
 * * Only running work is a Live Update. Requests are never promoted: they have their own
 *   notifications on the approvals channel, so the status notification is a quiet one then.
 * * One count of what needs the user everywhere in the shade: pending requests plus sessions
 *   waiting for something the phone can't answer ([StatusSnapshot.needsYou]), worded the same way
 *   by the status notification, the approvals summary and the tile.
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
    /** Everything that needs the user: each pending request, plus each session waiting elsewhere. */
    val needsYou: Int get() = approvals.size + waitingElsewhere.size

    /** The running sessions (what a Live Update is about). */
    val running: Set<SessionRef> get() = working.mapTo(LinkedHashSet()) { SessionRef(it.machineId, it.session.id) }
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
    /** Agents are working: the only state worth promoting to a Live Update. */
    val active: Boolean,
    /** Turn start of the single running session (status-bar timer), when no chip text applies. */
    val chronometerBase: Long?,
    val progress: ProgressInfo?,
    /** Where a tap should go; null = Home. */
    val focus: SessionRef?,
    val needsYou: Int,
    val working: Int,
    /** The running sessions this presentation is about (unpinning a Live Update remembers them). */
    val running: Set<SessionRef> = emptySet(),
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
        val progress = progress(s)
        val title = when {
            working == 1 && progress != null -> "${s.working.first().session.agent.displayName} · ${projectOf(s.working.first())}"
            working == 1 -> "${s.working.first().session.agent.displayName} is working"
            working > 1 -> "$working agents working"
            needs > 0 -> needsTitle(s)
            s.online > 0 -> "All quiet"
            s.connecting > 0 -> "Connecting…"
            s.paired > 0 -> "Not connected"
            else -> "Baton"
        }
        val publicTitle = when {
            working > 0 -> "${agents(working)} working"
            needs > 0 -> needsPublicTitle(needs)
            s.online > 0 -> "All quiet"
            else -> title
        }
        val text = when {
            working > 0 && progress != null -> {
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
            needs > 0 -> needsText(s)
            s.online > 0 -> "Connected to ${names(s.onlineNames)}"
            s.connecting > 0 -> "Reaching your computers…"
            s.paired > 0 -> "Baton will reconnect when your computers are reachable"
            else -> null
        }
        val chronometerBase = if (working == 1 && progress == null) {
            s.working.first().session.turnStartedAt?.takeIf { it > 0 }
        } else {
            null
        }
        return StatusPresentation(
            title = title,
            publicTitle = publicTitle,
            text = text,
            chip = chip(s, progress),
            active = working > 0,
            chronometerBase = chronometerBase,
            progress = progress,
            focus = focus(s),
            needsYou = needs,
            working = working,
            running = s.running,
        )
    }

    /**
     * The title for "something needs you", shared by the status notification and the approvals group summary so
     * the shade never shows two different counts: "Claude needs you", "3 requests need you".
     */
    fun needsTitle(s: StatusSnapshot): String {
        val needs = s.needsYou
        if (needs == 1) {
            val agent = s.approvals.firstOrNull()?.approval?.agent ?: s.waitingElsewhere.firstOrNull()?.session?.agent
            return if (agent != null) "${agent.displayName} needs you" else "1 request needs you"
        }
        return "$needs requests need you"
    }

    fun needsPublicTitle(needs: Int): String = if (needs == 1) "An agent needs you" else "$needs requests need you"

    /** The first request in one line: "baton · npm test", or "Claude · baton: npm test" when there are more. */
    fun needsText(s: StatusSnapshot): String? {
        val first = s.approvals.firstOrNull()
        if (first != null) {
            val line = NotificationText.approvalText(first.approval)
            val project = first.session?.projectName?.takeIf { it.isNotBlank() }
            return if (s.needsYou == 1) {
                listOfNotNull(project, line).joinToString(" · ")
            } else {
                "${first.approval.agent.displayName}${project?.let { " · $it" } ?: ""}: $line"
            }
        }
        val w = s.waitingElsewhere.firstOrNull() ?: return null
        return waitingLine(w)
    }

    /** "baton · waiting for permission prompt in Terminal". */
    fun waitingLine(w: SessionEntry): String {
        val what = w.session.waitingFor?.takeIf { it.isNotBlank() } ?: "input"
        return "${projectOf(w)} · waiting for $what"
    }

    /**
     * Status-bar chip text (Live Update `setShortCriticalText`), for running work only. Text under 7 characters is
     * always shown whole, so every value fits in [MAX_CHIP_CHARS]: "3/7", "40%", "2 busy". A single running turn
     * without a plan shows a timer instead (null here).
     */
    fun chip(s: StatusSnapshot, progress: ProgressInfo? = progress(s)): String? {
        val working = s.working.size
        val text = when {
            working == 0 -> null
            progress != null && working == 1 -> {
                val t = "${progress.done}/${progress.total}"
                if (t.length <= MAX_CHIP_CHARS) t else "${progress.done * 100 / progress.total.coerceAtLeast(1)}%"
            }
            working > 1 -> if (working <= 9) "$working busy" else "Busy"
            else -> null
        }
        return text?.take(MAX_CHIP_CHARS)
    }

    fun tile(s: StatusSnapshot): TileModel {
        val needs = s.needsYou
        val working = s.working.size
        return when {
            s.paired == 0 -> TileModel(false, "Not paired", "Baton: no computers paired yet", TileTarget.Machines)
            s.online == 0 -> {
                val subtitle = if (s.connecting > 0) "Connecting…" else "Not connected"
                TileModel(false, subtitle, "Baton: $subtitle", TileTarget.Inbox)
            }
            needs > 0 -> {
                val subtitle = if (needs == 1) "1 needs you" else "$needs need you"
                val focus = needsFocus(s)
                val target = if (needs == 1 && focus != null) TileTarget.Session else TileTarget.Inbox
                TileModel(
                    active = true,
                    subtitle = subtitle,
                    description = "Baton: ${needsPublicTitle(needs).replaceFirstChar { it.lowercase() }}",
                    target = target,
                    session = if (target == TileTarget.Session) focus else null,
                )
            }
            working > 0 -> TileModel(false, "$working working", "Baton: ${agents(working)} working", TileTarget.Inbox)
            else -> TileModel(false, "All quiet", "Baton: all quiet", TileTarget.Inbox)
        }
    }

    /**
     * The one session a tap should open, when there is exactly one obvious candidate: the running session of a
     * Live Update, otherwise the one session that needs the user.
     */
    fun focus(s: StatusSnapshot): SessionRef? {
        if (s.working.isNotEmpty()) return s.working.singleOrNull()?.let { SessionRef(it.machineId, it.session.id) }
        return needsFocus(s)
    }

    /** The one session that needs the user, if there is exactly one. */
    fun needsFocus(s: StatusSnapshot): SessionRef? {
        val refs = (s.approvals.map { SessionRef(it.machineId, it.approval.sessionId) } +
            s.waitingElsewhere.map { SessionRef(it.machineId, it.session.id) }).distinct()
        return refs.singleOrNull()
    }

    /** Plan progress of the only running turn (or, with nothing running, of the only turn in progress). */
    fun progress(s: StatusSnapshot): ProgressInfo? {
        val only = if (s.working.isNotEmpty()) s.working.singleOrNull() else s.active.singleOrNull()
        only ?: return null
        val p = only.session.progress ?: return null
        if (p.total <= 0) return null
        val waiting = only.session.status == SessionStatus.Waiting ||
            s.approvals.any { it.machineId == only.machineId && it.approval.sessionId == only.session.id }
        return ProgressInfo(p.done.coerceIn(0, p.total), p.total, p.current, waiting)
    }

    /**
     * Whether the status notification should be a promoted Live Update: agents are working, Live Updates are on,
     * and the user didn't unpin exactly these sessions ([unpinned], null when nothing was unpinned). A session that
     * starts running after an unpin promotes it again.
     */
    fun shouldPromote(p: StatusPresentation, liveUpdates: Boolean, unpinned: Set<SessionRef>?): Boolean {
        if (!liveUpdates || !p.active || p.running.isEmpty()) return false
        return unpinned == null || !unpinned.containsAll(p.running)
    }

    private fun projectOf(e: SessionEntry): String =
        e.session.projectName.ifBlank { e.session.title.ifBlank { e.machineName } }

    private fun agents(n: Int): String = if (n == 1) "1 agent" else "$n agents"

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
