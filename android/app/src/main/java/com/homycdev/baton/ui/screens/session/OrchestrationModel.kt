package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.AgentRunStatus
import com.homycdev.baton.data.protocol.Orchestration
import com.homycdev.baton.data.protocol.OrchestrationAgent
import com.homycdev.baton.data.protocol.OrchestrationPhase
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.PhaseStatus
import com.homycdev.baton.ui.components.compactCount
import com.homycdev.baton.ui.components.formatDuration

/*
 * A multi-agent run (ToolCall.orchestration, PROTOCOL §5) as the orchestration card and its sheet
 * show it. Pure, JVM tested.
 */

internal data class AgentCounts(
    val done: Int = 0,
    val running: Int = 0,
    val queued: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
) {
    val total: Int get() = done + running + queued + failed + skipped
    val ended: Int get() = done + failed + skipped
}

/** Agents of one phase (or the agents that belong to none: [phase] null). */
internal data class PhaseGroup(
    val key: String,
    val title: String,
    val phase: OrchestrationPhase?,
    val agents: List<OrchestrationAgent>,
)

internal object OrchestrationModel {

    /** Most glyphs the card draws (the bridge sends at most 100 agents). */
    const val MAX_GLYPHS = 100

    private fun AgentRunStatus.ended() =
        this == AgentRunStatus.Done || this == AgentRunStatus.Failed || this == AgentRunStatus.Skipped

    /**
     * Counts by status. The bridge trims long agent lists (newest first), so agents beyond the list
     * count as finished up to [Orchestration.agentsDone] and as queued after that.
     */
    fun counts(o: Orchestration): AgentCounts {
        var done = 0
        var running = 0
        var queued = 0
        var failed = 0
        var skipped = 0
        for (a in o.agents) {
            when (a.status) {
                AgentRunStatus.Done -> done++
                AgentRunStatus.Running -> running++
                AgentRunStatus.Queued -> queued++
                AgentRunStatus.Failed -> failed++
                AgentRunStatus.Skipped -> skipped++
            }
        }
        val unseen = (o.agentsTotal - o.agents.size).coerceAtLeast(0)
        if (unseen > 0) {
            val unseenEnded = (o.agentsDone - (done + failed + skipped)).coerceIn(0, unseen)
            done += unseenEnded
            queued += unseen - unseenEnded
        }
        return AgentCounts(done, running, queued, failed, skipped)
    }

    /** Total agents: the larger of the reported total and the listed ones. */
    fun total(o: Orchestration): Int = maxOf(o.agentsTotal, o.agents.size)

    /** "3 agents working · 7 of 12 done", "Done · 12 agents", "Failed · 1 of 12 agents failed". */
    fun statusLine(o: Orchestration): String {
        val c = counts(o)
        val total = total(o)
        if (total == 1) {
            // One sub-agent: say what it is doing, not "0 of 1 done".
            return when (o.status) {
                OrchestrationStatus.Running -> if (c.running == 1) "Working" else "Starting"
                OrchestrationStatus.Completed -> if (c.failed > 0) "Failed" else "Done"
                OrchestrationStatus.Failed -> "Failed"
                OrchestrationStatus.Cancelled -> "Stopped"
            }
        }
        val agents = if (total == 1) "1 agent" else "$total agents"
        return when (o.status) {
            OrchestrationStatus.Running -> when {
                total == 0 -> "Starting agents…"
                c.running == 0 && c.ended == total -> "Wrapping up · $agents done"
                c.running == 0 -> "Waiting to start agents · ${c.ended} of $total done"
                else -> "${if (c.running == 1) "1 agent" else "${c.running} agents"} working · ${c.ended} of $total done"
            }
            OrchestrationStatus.Completed -> buildString {
                append("Done · ").append(agents)
                if (c.failed > 0) append(" · ").append(c.failed).append(" failed")
            }
            OrchestrationStatus.Failed -> if (c.failed > 0) "Failed · ${c.failed} of $total agents failed" else "Failed"
            OrchestrationStatus.Cancelled -> "Stopped · ${c.ended} of $total agents finished"
        }
    }

    /** "7 done · 3 working · 2 queued · 1 failed" (only the non-zero parts). */
    fun legend(c: AgentCounts): String = listOfNotNull(
        c.done.takeIf { it > 0 }?.let { "$it done" },
        c.running.takeIf { it > 0 }?.let { "$it working" },
        c.queued.takeIf { it > 0 }?.let { "$it queued" },
        c.failed.takeIf { it > 0 }?.let { "$it failed" },
        c.skipped.takeIf { it > 0 }?.let { "$it skipped" },
    ).joinToString(" · ")

    /** The phase that is running now, else the next pending one, else the last. -1 without phases. */
    fun currentPhase(o: Orchestration): Int {
        if (o.phases.isEmpty()) return -1
        o.phases.indexOfFirst { it.status == PhaseStatus.Running }.takeIf { it >= 0 }?.let { return it }
        if (o.status == OrchestrationStatus.Running) {
            o.phases.indexOfFirst { it.status == PhaseStatus.Pending }.takeIf { it >= 0 }?.let { return it }
        }
        return o.phases.lastIndex
    }

    /** "Phase 2 of 3 · Build · 3 of 7 done"; null without phases. */
    fun phaseCaption(o: Orchestration): String? {
        val i = currentPhase(o)
        if (i < 0) return null
        val p = o.phases[i]
        val title = p.title.ifBlank { "Phase ${i + 1}" }
        val progress = when {
            p.status == PhaseStatus.Done -> "done"
            p.total > 0 -> "${p.done.coerceIn(0, p.total)} of ${p.total} done"
            else -> null
        }
        return listOfNotNull("Phase ${i + 1} of ${o.phases.size}", title, progress).joinToString(" · ")
    }

    /** Fill of a phase bar, 0..1. */
    fun phaseFraction(p: OrchestrationPhase): Float = when {
        p.status == PhaseStatus.Done -> 1f
        p.total <= 0 -> 0f
        else -> (p.done.toFloat() / p.total).coerceIn(0f, 1f)
    }

    /**
     * The few agents worth showing on the card: the ones working now (latest start first); after
     * the run, failures first, then the latest finished. While it runs, recently finished agents fill
     * the free slots.
     */
    fun liveAgents(o: Orchestration, max: Int = 3): List<OrchestrationAgent> {
        if (max <= 0) return emptyList()
        val running = o.agents.filter { it.status == AgentRunStatus.Running }.sortedByDescending { it.startedAt ?: 0L }
        val failed = o.agents.filter { it.status == AgentRunStatus.Failed }.sortedByDescending { it.endedAt ?: 0L }
        val finished = o.agents.filter { it.status == AgentRunStatus.Done }.sortedByDescending { it.endedAt ?: 0L }
        val queued = o.agents.filter { it.status == AgentRunStatus.Queued }
        val order = if (o.status == OrchestrationStatus.Running) running + failed + finished + queued else failed + finished + running
        return order.take(max)
    }

    private fun statusRank(s: AgentRunStatus): Int = when (s) {
        AgentRunStatus.Running -> 0
        AgentRunStatus.Failed -> 1
        AgentRunStatus.Queued -> 2
        AgentRunStatus.Done -> 3
        AgentRunStatus.Skipped -> 4
    }

    /**
     * Agents grouped by phase in phase order (empty phases too), agents without a known phase last
     * ("Agents" when the run has no phases). Inside a group: working, failed, queued, done, skipped,
     * then latest start first.
     */
    fun groupByPhase(o: Orchestration): List<PhaseGroup> {
        val sorter = compareBy<OrchestrationAgent>({ statusRank(it.status) }, { -(it.startedAt ?: 0L) })
        val titles = o.phases.map { it.title }.toSet()
        val groups = o.phases.mapIndexed { i, p ->
            PhaseGroup(
                key = "phase:$i:${p.title}",
                title = p.title.ifBlank { "Phase ${i + 1}" },
                phase = p,
                agents = o.agents.filter { it.phase == p.title }.sortedWith(sorter),
            )
        }
        val rest = o.agents.filter { it.phase == null || it.phase !in titles }.sortedWith(sorter)
        return if (rest.isEmpty()) groups else groups + PhaseGroup("phase:other", if (groups.isEmpty()) "Agents" else "Other agents", null, rest)
    }

    /**
     * Glyph statuses for the agent grid, in a stable order (phase by phase, as the bridge lists them)
     * so a glyph keeps its place while its status changes; trimmed agents fill up as done/queued.
     */
    fun glyphs(o: Orchestration, max: Int = MAX_GLYPHS): List<AgentRunStatus> {
        val phaseIndex = o.phases.withIndex().associate { (i, p) -> p.title to i }
        val listed = o.agents.withIndex()
            .sortedWith(compareBy({ phaseIndex[it.value.phase] ?: Int.MAX_VALUE }, { it.index }))
            .map { it.value.status }
        val c = counts(o)
        val unseen = (total(o) - o.agents.size).coerceAtLeast(0)
        val listedEnded = o.agents.count { it.status.ended() }
        val unseenEnded = (c.ended - listedEnded).coerceIn(0, unseen)
        val extra = List(unseenEnded) { AgentRunStatus.Done } + List(unseen - unseenEnded) { AgentRunStatus.Queued }
        return (extra.take(unseenEnded) + listed + extra.drop(unseenEnded)).take(max)
    }

    /** How long the agent has worked (running) or worked (ended); null when unknown. */
    fun agentDurationMs(a: OrchestrationAgent, now: Long): Long? {
        val start = a.startedAt?.takeIf { it > 0 } ?: return null
        val end = a.endedAt?.takeIf { it > 0 } ?: if (a.status == AgentRunStatus.Running) now else return null
        return (end - start).coerceAtLeast(0)
    }

    /** "Working · 1m 12s", "Done in 2m 03s", "Failed after 40s", "Queued", "Skipped". */
    fun agentStatusText(a: OrchestrationAgent, now: Long): String {
        val d = agentDurationMs(a, now)?.takeIf { it >= 1_000 }?.let(::formatDuration)
        return when (a.status) {
            AgentRunStatus.Running -> if (d != null) "Working · $d" else "Working"
            AgentRunStatus.Done -> if (d != null) "Done in $d" else "Done"
            AgentRunStatus.Failed -> if (d != null) "Failed after $d" else "Failed"
            AgentRunStatus.Queued -> "Queued"
            AgentRunStatus.Skipped -> "Skipped"
        }
    }

    /** "12.4k tokens" or null. */
    fun tokensText(tokens: Long?): String? = tokens?.takeIf { it > 0 }?.let { "${compactCount(it)} tokens" }

    /** Tokens of the listed agents. */
    fun totalTokens(o: Orchestration): Long = o.agents.sumOf { it.tokens ?: 0L }

    /** Wall time of the run so far (or in all, once it ended). */
    fun elapsedMs(o: Orchestration, now: Long): Long? {
        val start = o.startedAt?.takeIf { it > 0 } ?: o.agents.mapNotNull { it.startedAt?.takeIf { s -> s > 0 } }.minOrNull() ?: return null
        val end = o.endedAt?.takeIf { it > 0 } ?: if (o.status == OrchestrationStatus.Running) now else {
            o.agents.mapNotNull { it.endedAt }.maxOrNull() ?: return null
        }
        return (end - start).coerceAtLeast(0)
    }

    /** "Phase 2 of 3: Build, 3 of 7 done. 3 agents working, 7 of 12 done." for TalkBack. */
    fun spokenSummary(o: Orchestration): String = listOfNotNull(
        o.name?.takeIf { it.isNotBlank() },
        statusLine(o),
        phaseCaption(o),
    ).joinToString(". ")
}
