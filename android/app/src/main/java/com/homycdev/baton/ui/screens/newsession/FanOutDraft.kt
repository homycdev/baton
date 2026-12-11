package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.repo.FanOutTarget
import kotlinx.serialization.Serializable

/*
 * The fan-out part of the new-session sheet (docs/PROTOCOL.md §6): one prompt on several runs (computer × agent),
 * one folder per computer, shared or per-run settings, and separate git worktrees. Pure Kotlin, unit-tested.
 */

/** Most runs of one agent on one computer. */
internal const val MaxRunsPerAgent = 4

/** Most runs in one fan-out. */
internal const val MaxRuns = 8

/** One computer's part of a fan-out: how many runs of each agent, and the folder they work in. */
@Serializable
internal data class DraftComputer(
    val machineId: String,
    val claude: Int = 0,
    val codex: Int = 0,
    val cwd: String? = null,
    /** Claude Code's trust of [cwd], when the computer reported it. */
    val trusted: Boolean? = null,
    /** The user picked [cwd] (it no longer follows the first computer's project). */
    val folderChosen: Boolean = false,
) {
    fun count(agent: Agent): Int = if (agent == Agent.Claude) claude else codex
    fun withCount(agent: Agent, n: Int): DraftComputer = if (agent == Agent.Claude) copy(claude = n) else copy(codex = n)
    val total: Int get() = claude + codex
}

/** A fan-out being set up in the sheet (saved across rotation as JSON). */
@Serializable
internal data class FanOutDraft(
    /** Every online computer, in the order the sheet lists them. */
    val computers: List<DraftComputer> = emptyList(),
    /** One set of settings per agent for every run, or settings per run. */
    val sameSettings: Boolean = true,
    /** Shared settings by `Agent.wire`. */
    val shared: Map<String, RunOptions> = emptyMap(),
    /** Per-run settings by [DraftRun.key]. */
    val perRun: Map<String, RunOptions> = emptyMap(),
    /** Runs that share a folder on one computer get their own git worktree. */
    val isolate: Boolean = true,
)

/** One run of the draft: the [number]th run of [agent] on a computer. */
internal data class DraftRun(val machineId: String, val agent: Agent, val number: Int) {
    val key: String get() = "$machineId/${agent.wire}/$number"
}

/** The runs, computer by computer, Claude first. */
internal fun FanOutDraft.runs(): List<DraftRun> = computers.flatMap { c ->
    Agent.entries.flatMap { agent -> (1..c.count(agent)).map { DraftRun(c.machineId, agent, it) } }
}

internal val FanOutDraft.totalRuns: Int get() = computers.sumOf { it.total }

/** Agents with at least one run, Claude first. */
internal fun FanOutDraft.agentsInUse(): List<Agent> = Agent.entries.filter { a -> computers.any { it.count(a) > 0 } }

internal fun FanOutDraft.computer(machineId: String): DraftComputer? = computers.firstOrNull { it.machineId == machineId }

/** Sets how many runs of [agent] go to a computer (clamped so the fan-out stays within [MaxRuns]). */
internal fun FanOutDraft.withCount(machineId: String, agent: Agent, count: Int): FanOutDraft {
    val current = computer(machineId) ?: DraftComputer(machineId)
    val others = totalRuns - current.count(agent)
    val clamped = count.coerceIn(0, minOf(MaxRunsPerAgent, MaxRuns - others).coerceAtLeast(0))
    return replace(current.withCount(agent, clamped))
}

/** Sets a computer's folder. [chosen]: the user picked it (else it is a default that may still change). */
internal fun FanOutDraft.withFolder(machineId: String, cwd: String?, trusted: Boolean?, chosen: Boolean): FanOutDraft {
    val current = computer(machineId) ?: DraftComputer(machineId)
    return replace(current.copy(cwd = cwd, trusted = trusted, folderChosen = chosen))
}

private fun FanOutDraft.replace(updated: DraftComputer): FanOutDraft =
    if (computers.any { it.machineId == updated.machineId }) {
        copy(computers = computers.map { if (it.machineId == updated.machineId) updated else it })
    } else {
        copy(computers = computers + updated)
    }

/** Keeps exactly the computers in [machineIds] (in that order), with what was set up for them so far. */
internal fun FanOutDraft.withComputers(machineIds: List<String>): FanOutDraft =
    copy(computers = machineIds.map { id -> computer(id) ?: DraftComputer(id) })

/** True when two or more runs share one folder on one computer: only then are worktrees needed. */
internal fun FanOutDraft.sharesAFolder(): Boolean = computers.any { it.total >= 2 }

/** The settings of one run: the agent's shared settings, or the run's own. */
internal fun FanOutDraft.optionsFor(run: DraftRun): RunOptions =
    if (sameSettings) shared[run.agent.wire] ?: RunOptions()
    else perRun[run.key] ?: shared[run.agent.wire] ?: RunOptions()

/** Changes the settings of [run] (or of every run of its agent with [FanOutDraft.sameSettings]). */
internal fun FanOutDraft.withOptions(run: DraftRun, options: RunOptions): FanOutDraft =
    if (sameSettings) copy(shared = shared + (run.agent.wire to options))
    else copy(perRun = perRun + (run.key to options))

/** Turns per-run settings on or off; per-run settings start from the shared ones. */
internal fun FanOutDraft.withSameSettings(same: Boolean): FanOutDraft {
    if (same == sameSettings) return this
    if (same) return copy(sameSettings = true)
    val seeded = runs().associate { run -> run.key to (perRun[run.key] ?: shared[run.agent.wire] ?: RunOptions()) }
    return copy(sameSettings = false, perRun = seeded)
}

/**
 * The targets to start, run by run, with settings checked against what each computer's agent offers
 * ([info] = that computer's agent, if known).
 */
internal fun FanOutDraft.targets(info: (machineId: String, agent: Agent) -> AgentInfo?): List<FanOutTarget> =
    runs().mapNotNull { run ->
        val cwd = computer(run.machineId)?.cwd ?: return@mapNotNull null
        val options = optionsFor(run).validFor(info(run.machineId, run.agent))
        FanOutTarget(
            machineId = run.machineId,
            agent = run.agent,
            cwd = cwd,
            model = options.model,
            mode = options.mode,
            effort = options.effort,
            ultracode = options.ultracode,
        )
    }

/** What a computer offers to a fan-out: its name, whether it is online, and which agents it can run. */
internal data class FanOutHost(
    val machineId: String,
    val name: String,
    val online: Boolean,
    val agents: Set<Agent>,
)

/** Why the fan-out can't start yet, or null when it can. */
internal fun fanOutBlocker(draft: FanOutDraft, hosts: List<FanOutHost>): String? {
    if (draft.totalRuns < 2) return "Add at least two runs"
    for (c in draft.computers.filter { it.total > 0 }) {
        val host = hosts.firstOrNull { it.machineId == c.machineId }
        val name = host?.name ?: "A computer"
        if (host == null || !host.online) return "$name is offline"
        Agent.entries.firstOrNull { c.count(it) > 0 && it !in host.agents }?.let { agent ->
            return "${agent.displayName} isn't available on $name"
        }
        if (c.cwd == null) return "Choose a folder on $name"
    }
    return null
}

/**
 * A first fan-out to suggest: both agents on [primary] when it has both, else [agent] on two computers, else
 * [agent] plus another computer's agent, else two runs of [agent] on [primary] (each in its own worktree).
 */
internal fun defaultFanOut(hosts: List<FanOutHost>, primary: String?, agent: Agent, primaryCwd: String?): FanOutDraft {
    val online = hosts.filter { it.online && it.agents.isNotEmpty() }
    val first = online.firstOrNull { it.machineId == primary } ?: online.firstOrNull()
        ?: return FanOutDraft(computers = hosts.filter { it.online }.map { DraftComputer(it.machineId) })
    val firstAgent = if (agent in first.agents) agent else first.agents.sortedBy { it.ordinal }.first()
    val counts = LinkedHashMap<String, MutableMap<Agent, Int>>()
    fun add(host: FanOutHost, a: Agent) {
        val map = counts.getOrPut(host.machineId) { mutableMapOf() }
        map[a] = (map[a] ?: 0) + 1
    }
    val second = online.firstOrNull { it.machineId != first.machineId && firstAgent in it.agents }
    val anyOther = online.firstOrNull { it.machineId != first.machineId }
    when {
        first.agents.size >= 2 -> Agent.entries.filter { it in first.agents }.take(2).forEach { add(first, it) }
        second != null -> { add(first, firstAgent); add(second, firstAgent) }
        anyOther != null -> { add(first, firstAgent); add(anyOther, anyOther.agents.sortedBy { it.ordinal }.first()) }
        else -> { add(first, firstAgent); add(first, firstAgent) }
    }
    val ordered = listOf(first) + online.filter { it.machineId != first.machineId }
    return FanOutDraft(
        computers = ordered.map { host ->
            val c = counts[host.machineId].orEmpty()
            DraftComputer(
                machineId = host.machineId,
                claude = c[Agent.Claude] ?: 0,
                codex = c[Agent.Codex] ?: 0,
                cwd = if (host.machineId == first.machineId) primaryCwd else null,
                folderChosen = host.machineId == first.machineId && primaryCwd != null,
            )
        },
    )
}

/** Restores a remembered fan-out onto the computers that are online now; null when fewer than two runs remain. */
internal fun restoredFanOut(saved: FanOutPrefs, hosts: List<FanOutHost>, folders: Map<String, String>): FanOutDraft? {
    val online = hosts.filter { it.online }
    var draft = FanOutDraft(
        computers = online.map { DraftComputer(it.machineId) },
        sameSettings = saved.sameSettings,
        shared = saved.options,
        isolate = saved.isolate,
    )
    for (run in saved.runs) {
        val host = online.firstOrNull { it.machineId == run.machineId } ?: continue
        if (run.agent !in host.agents) continue
        draft = draft.withCount(run.machineId, run.agent, (draft.computer(run.machineId)?.count(run.agent) ?: 0) + run.count)
    }
    if (draft.totalRuns < 2) return null
    // The saved runs come first, in their saved order.
    val order = saved.runs.map { it.machineId }.distinct()
    val sorted = draft.computers.sortedBy { c -> order.indexOf(c.machineId).let { if (it < 0) Int.MAX_VALUE else it } }
    return draft.copy(
        computers = sorted.map { c -> folders[c.machineId]?.let { c.copy(cwd = it) } ?: c },
    )
}

/** The last segment of a folder path, lower-cased, to match projects across computers. */
private fun projectKey(path: String): String =
    path.trim().trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').lowercase()

/**
 * The folder a computer starts with in a fan-out: the project with the same name as [primaryCwd] when this
 * computer has one, else the folder it used last ([remembered], when it is still a project there), else its most
 * recently used project.
 */
internal fun matchingFolder(primaryCwd: String?, projects: List<Project>, remembered: String?): Project? {
    val byRecency = projects.sortedByDescending { it.lastUsed }
    primaryCwd?.let(::projectKey)?.takeIf { it.isNotEmpty() }?.let { name ->
        byRecency.firstOrNull { projectKey(it.path) == name || it.name.equals(name, ignoreCase = true) }?.let { return it }
    }
    remembered?.let { r -> byRecency.firstOrNull { samePath(it.path, r) }?.let { return it } }
    return byRecency.firstOrNull()
}

/** "3 runs on 2 computers", "2 runs on Studio". */
internal fun fanOutSummary(draft: FanOutDraft, nameOf: (String) -> String): String {
    val used = draft.computers.filter { it.total > 0 }
    val runs = draft.totalRuns
    val runsText = if (runs == 1) "1 run" else "$runs runs"
    return when (used.size) {
        0 -> "No runs yet"
        1 -> "$runsText on ${nameOf(used[0].machineId)}"
        else -> "$runsText on ${used.size} computers"
    }
}
