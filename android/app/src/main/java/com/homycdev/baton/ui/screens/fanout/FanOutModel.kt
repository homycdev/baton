package com.homycdev.baton.ui.screens.fanout

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.SessionEntry
import kotlin.math.abs

/*
 * Pure model of fan-outs (docs/PROTOCOL.md §6) for the fan-out screen and Home: the runs of a group (sessions that
 * share `group.id` on any computer) plus the runs that didn't start, their states and comparable facts, what is
 * waiting for a choice, and what "Keep this one" does. No Android or Compose types (JVM unit tests).
 */

/** A run's state, judged for comparing runs (not the raw session status). */
internal enum class RunState {
    /** Working on its turn. */
    Working,

    /** Waiting for an answer (approval, question or input). */
    NeedsYou,

    /** Finished its turn and is ready. */
    Done,

    /** Its last turn failed. */
    Failed,

    /** No live process anymore (stopped, or history). */
    Stopped,

    /** Its computer is unreachable: the state is the last known one. */
    Offline,

    /** It never started (the start failed). */
    NotStarted,
    ;

    val active: Boolean get() = this == Working || this == NeedsYou
}

/** One run of a fan-out: a started session, or a target that failed to start. */
internal sealed interface FanOutRun {
    /** Position in the group (`group.index`), from 0. */
    val index: Int
    val key: String
    val agent: Agent
    val machineId: String
    val machineName: String
    val state: RunState
}

internal data class StartedRun(
    override val index: Int,
    val entry: SessionEntry,
    override val state: RunState,
) : FanOutRun {
    override val key: String get() = entry.key
    override val agent: Agent get() = entry.session.agent
    override val machineId: String get() = entry.machineId
    override val machineName: String get() = entry.machineName
}

internal data class UnstartedRun(
    override val index: Int,
    val groupId: String,
    val target: SavedLaunchTarget,
) : FanOutRun {
    override val key: String get() = "launch:$groupId:$index"
    override val agent: Agent get() = target.agent
    override val machineId: String get() = target.machineId
    override val machineName: String get() = target.machineName
    override val state: RunState get() = RunState.NotStarted
    val error: String get() = target.error ?: "Didn't start"
}

/** Where a fan-out stands. */
internal enum class FanOutPhase {
    /** At least one run is working or waiting. */
    Running,

    /** Nothing runs anymore and no run was kept yet. */
    AwaitingChoice,

    /** A run was kept, or the user dismissed the fan-out. */
    Decided,

    /** Every started run is on an unreachable computer. */
    Unknown,
}

internal data class FanOutBoard(
    val groupId: String,
    /** The prompt's first line, or null. */
    val label: String?,
    /** The whole prompt when this phone started the fan-out. */
    val prompt: String?,
    /** Runs started together (some may not have started). */
    val size: Int,
    /** By [FanOutRun.index]. */
    val runs: List<FanOutRun>,
    val phase: FanOutPhase,
    /** [FanOutRun.key] of the kept run. */
    val winnerKey: String?,
    val startedAt: Long,
    /** Newest activity in any run. */
    val lastActivity: Long,
    /** Run times recorded when a run was kept, by [FanOutRun.key]. */
    val frozenElapsed: Map<String, Long> = emptyMap(),
) {
    val started: List<StartedRun> get() = runs.filterIsInstance<StartedRun>()
    val title: String get() = label?.takeIf { it.isNotBlank() } ?: prompt?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim() ?: "Fan-out"
    fun count(state: RunState): Int = runs.count { it.state == state }
}

/** When two sessions claim one run (a take-over fork), managed beats observed beats history. */
private val ControlRank = mapOf(Control.Managed to 0, Control.Observed to 1, Control.History to 2)

/** The state of a started run (see [RunState]); [pendingApprovals] = the phone sees an approval for it. */
internal fun runStateOf(entry: SessionEntry, pendingApprovals: Boolean): RunState {
    if (!entry.online) return RunState.Offline
    val s = entry.session
    return when {
        pendingApprovals || s.status == SessionStatus.Waiting -> RunState.NeedsYou
        s.status == SessionStatus.Running -> RunState.Working
        s.status == SessionStatus.Error -> RunState.Failed
        s.status == SessionStatus.Ended || s.control == Control.History -> RunState.Stopped
        else -> RunState.Done
    }
}

/**
 * Builds one fan-out from every session (all computers) that has [groupId], the runs this phone tried to start
 * ([launch]) and the user's [choice]. When two sessions claim the same run (a take-over fork), the live one wins.
 */
internal fun buildFanOutBoard(
    groupId: String,
    sessions: List<SessionEntry>,
    approvals: List<ApprovalEntry>,
    launch: SavedLaunch?,
    choice: FanOutChoice?,
): FanOutBoard? {
    val members = sessions.filter { it.session.group?.id == groupId }
    if (members.isEmpty() && launch == null) return null
    val approvalKeys = approvals.mapTo(HashSet()) { "${it.machineId}/${it.approval.sessionId}" }

    val byIndex = members
        .groupBy { it.session.group?.index ?: 0 }
        .mapValues { (_, claims) ->
            claims.minWith(
                compareBy<SessionEntry>(
                    { if (it.session.status == SessionStatus.Ended) 1 else 0 },
                    { ControlRank[it.session.control] ?: 3 },
                    { -it.session.updatedAt },
                    { it.key },
                ),
            )
        }
    val started = byIndex.map { (index, entry) -> StartedRun(index, entry, runStateOf(entry, entry.key in approvalKeys)) }
    val startedIndexes = started.mapTo(HashSet()) { it.index }
    val startedSessions = members.mapTo(HashSet()) { it.machineId to it.session.id }
    val unstarted = launch?.targets.orEmpty()
        .filter { it.index !in startedIndexes && it.error != null }
        // A run that started after all (a retry) is a session now.
        .filter { t -> t.sessionId == null || (t.machineId to t.sessionId) !in startedSessions }
        .map { UnstartedRun(it.index, groupId, it) }
    val runs = (started + unstarted).sortedWith(compareBy<FanOutRun>({ it.index }, { it.key }))

    val label = members.firstNotNullOfOrNull { it.session.group?.label?.takeIf(String::isNotBlank) } ?: launch?.label
    val size = maxOf(
        runs.size,
        members.maxOfOrNull { it.session.group?.size ?: 0 } ?: 0,
        launch?.targets?.size ?: 0,
    )
    val startedAt = members.minOfOrNull { it.session.createdAt }?.takeIf { it > 0 } ?: launch?.startedAt ?: 0L
    val lastActivity = maxOf(members.maxOfOrNull { it.session.updatedAt } ?: 0L, launch?.startedAt ?: 0L)
    val winner = choice?.winner?.takeIf { key -> runs.any { it.key == key } }
    val phase = when {
        winner != null || choice?.dismissed == true -> FanOutPhase.Decided
        started.any { it.state.active } -> FanOutPhase.Running
        started.isNotEmpty() && started.all { it.state == RunState.Offline } -> FanOutPhase.Unknown
        else -> FanOutPhase.AwaitingChoice
    }
    return FanOutBoard(
        groupId = groupId,
        label = label,
        prompt = launch?.prompt,
        size = size,
        runs = runs,
        phase = phase,
        winnerKey = winner,
        startedAt = startedAt,
        lastActivity = lastActivity,
        frozenElapsed = if (winner != null) choice.elapsed else emptyMap(),
    )
}

/** Every fan-out among [sessions] and [launches], newest first. */
internal fun buildFanOutBoards(
    sessions: List<SessionEntry>,
    approvals: List<ApprovalEntry>,
    launches: Map<String, SavedLaunch>,
    choices: Map<String, FanOutChoice>,
): List<FanOutBoard> {
    val ids = LinkedHashSet<String>()
    sessions.forEach { e -> e.session.group?.id?.let(ids::add) }
    ids.addAll(launches.keys)
    return ids.mapNotNull { id -> buildFanOutBoard(id, sessions, approvals, launches[id], choices[id]) }
        .sortedWith(compareByDescending<FanOutBoard> { it.startedAt }.thenBy { it.groupId })
}

/** Finished fan-outs stop asking for a choice on Home after this long. */
internal const val AwaitingChoiceWindowMs: Long = 48L * 60 * 60 * 1000

/** The fan-outs Home shows: running ones (compact cards) and finished ones waiting for a choice ("Needs you"). */
internal data class HomeFanOuts(val running: List<FanOutBoard>, val awaiting: List<FanOutBoard>) {
    /** Runs a fan-out card on Home stands for (their own "done" or "failed" cards would repeat it). */
    val representedSessionKeys: Set<String> get() = (running + awaiting).flatMapTo(HashSet()) { b -> b.started.map { it.key } }

    companion object {
        val Empty = HomeFanOuts(emptyList(), emptyList())
    }
}

/**
 * Splits [boards] for Home. Fans-out with no started run (every start failed; the sheet said so) are left out, and
 * so are finished ones older than [AwaitingChoiceWindowMs]. [choicesKnown] = the user's choices are loaded (until
 * then nothing is claimed to be waiting).
 */
internal fun homeFanOuts(boards: List<FanOutBoard>, now: Long, choicesKnown: Boolean): HomeFanOuts {
    val withRuns = boards.filter { it.started.isNotEmpty() }
    return HomeFanOuts(
        running = withRuns.filter { it.phase == FanOutPhase.Running },
        awaiting = if (!choicesKnown) emptyList() else withRuns.filter {
            it.phase == FanOutPhase.AwaitingChoice && now - it.lastActivity <= AwaitingChoiceWindowMs
        },
    )
}

// ------------------------------------------------------------------------------------------------ facts

/** The facts every run card shows in the same columns, so runs compare at a glance. */
internal data class RunFacts(
    /** Running: time since the run started. Finished: how long it took (start to last update). */
    val elapsedMs: Long?,
    val tokens: Long?,
    val costUsd: Double?,
    val stepsDone: Int?,
    val stepsTotal: Int?,
    val currentStep: String?,
    val branch: String?,
    val baseBranch: String?,
    val activity: String?,
)

/** [frozenElapsedMs]: the run's time when one was kept, which later work (a merge) must not change. */
internal fun runFacts(run: StartedRun, now: Long, frozenElapsedMs: Long? = null): RunFacts {
    val s = run.entry.session
    val created = s.createdAt.takeIf { it > 0 }
    val elapsed = when {
        frozenElapsedMs != null -> frozenElapsedMs
        created == null -> null
        run.state == RunState.Working || run.state == RunState.NeedsYou -> (now - created).coerceAtLeast(0L)
        else -> (s.updatedAt - created).takeIf { it > 0 }
    }
    val usage = s.usage
    val tokens = listOfNotNull(usage?.inputTokens, usage?.outputTokens).takeIf { it.isNotEmpty() }?.sum()
    val progress = s.progress?.takeIf { it.total > 0 }
    return RunFacts(
        elapsedMs = elapsed,
        tokens = tokens?.takeIf { it > 0 },
        costUsd = usage?.costUsd?.takeIf { it > 0.0 },
        stepsDone = progress?.done,
        stepsTotal = progress?.total,
        currentStep = progress?.current?.takeIf { it.isNotBlank() },
        branch = s.worktree?.branch?.takeIf { it.isNotBlank() } ?: s.gitBranch?.takeIf { it.isNotBlank() && it != "HEAD" },
        baseBranch = s.worktree?.baseBranch?.takeIf { it.isNotBlank() },
        activity = s.lastActivity?.takeIf { it.isNotBlank() },
    )
}

/** Whether any run reports plan steps (otherwise the steps column is left out of every card). */
internal fun FanOutBoard.showsSteps(): Boolean = started.any { (it.entry.session.progress?.total ?: 0) > 0 }

/** Small honours among finished runs, shown only when at least two finished. */
internal enum class RunBadge(val label: String) { Fastest("Fastest"), Cheapest("Cheapest") }

/** The run that finished in the least time and the one that cost least, each only when it is the only best. */
internal fun runBadges(runs: List<StartedRun>): Map<String, Set<RunBadge>> {
    val done = runs.filter { it.state == RunState.Done }
    if (done.size < 2) return emptyMap()
    val badges = HashMap<String, MutableSet<RunBadge>>()
    fun award(badge: RunBadge, values: List<Pair<String, Double>>) {
        if (values.size < 2) return
        val best = values.minOf { it.second }
        val winners = values.filter { abs(it.second - best) < 1e-9 }
        if (winners.size == 1) badges.getOrPut(winners[0].first) { mutableSetOf() } += badge
    }
    award(RunBadge.Fastest, done.mapNotNull { r ->
        val s = r.entry.session
        (s.updatedAt - s.createdAt).takeIf { s.createdAt > 0 && it > 0 }?.let { r.key to it.toDouble() }
    })
    award(RunBadge.Cheapest, done.mapNotNull { r -> r.entry.session.usage?.costUsd?.takeIf { it > 0 }?.let { r.key to it } })
    return badges
}

/** "$0.42", "<$0.01", "$12.30". */
internal fun formatCost(usd: Double): String = when {
    usd < 0.01 -> "<$0.01"
    usd < 100 -> "$" + String.format(java.util.Locale.US, "%.2f", usd)
    else -> "$" + String.format(java.util.Locale.US, "%.0f", usd)
}

// ------------------------------------------------------------------------------------------------ answers

/** The newest thing a run said, for "Compare answers". */
internal data class LatestAnswer(val text: String, val streaming: Boolean, val ts: Long)

/** The newest assistant message with text (oldest → newest [items]); null before the run said anything. */
internal fun latestAnswer(items: List<TranscriptItem>): LatestAnswer? =
    items.lastOrNull { it.kind == ItemKind.Assistant && !it.text.isNullOrBlank() }
        ?.let { LatestAnswer(it.text.orEmpty().trim(), it.streaming == true, it.ts) }

// ------------------------------------------------------------------------------------------------ keep

/** What "Keep this one" does to the other runs. */
internal data class KeepPlan(
    /** Live runs Baton can stop (`session.stop`). */
    val stop: List<StartedRun>,
    /** Running runs Baton doesn't own but can interrupt. */
    val interrupt: List<StartedRun>,
    /** Still working, but Baton can't stop them (another app owns them, or their computer is offline). */
    val unstoppable: List<StartedRun>,
    /** Runs with a worktree Baton can discard. */
    val discardable: List<StartedRun>,
    /** The message that asks the winner to merge its branch, or null when it has no worktree branch. */
    val mergeMessage: String?,
    /** The winner can receive a message now. */
    val canMessageWinner: Boolean,
)

/** The default request to the kept run: merge its worktree branch and summarise. */
internal fun mergeMessage(branch: String, baseBranch: String?): String =
    if (baseBranch.isNullOrBlank()) "Merge your branch $branch into the branch the repository is on and summarise the changes"
    else "Merge your branch $branch into $baseBranch and summarise the changes"

internal fun keepPlan(board: FanOutBoard, winnerKey: String): KeepPlan {
    val winner = board.started.firstOrNull { it.key == winnerKey }
    val others = board.started.filter { it.key != winnerKey }
    val stop = mutableListOf<StartedRun>()
    val interrupt = mutableListOf<StartedRun>()
    val unstoppable = mutableListOf<StartedRun>()
    for (run in others) {
        val s = run.entry.session
        val caps = s.capabilities
        val live = s.status != SessionStatus.Ended && s.control != Control.History
        when {
            !live -> Unit
            !run.entry.online -> if (run.state == RunState.Offline && s.status == SessionStatus.Running) unstoppable += run
            caps.stop && s.control == Control.Managed -> stop += run
            caps.interrupt && (s.status == SessionStatus.Running || s.status == SessionStatus.Waiting) -> interrupt += run
            s.status == SessionStatus.Running || s.status == SessionStatus.Waiting -> unstoppable += run
        }
    }
    val discardable = others.filter { it.entry.online && it.entry.session.worktree != null && it.entry.session.capabilities.discardWorktree }
    val ws = winner?.entry?.session
    val worktree = ws?.worktree
    val branch = worktree?.branch?.takeIf { it.isNotBlank() }
    return KeepPlan(
        stop = stop,
        interrupt = interrupt,
        unstoppable = unstoppable,
        discardable = discardable,
        mergeMessage = branch?.let { mergeMessage(it, worktree.baseBranch) },
        canMessageWinner = winner != null && winner.entry.online && ws?.capabilities?.send == true &&
            ws.status != SessionStatus.Ended && ws.control != Control.History,
    )
}

/** A run that failed because its folder isn't a git repository can still start without its own worktree. */
internal fun UnstartedRun.canStartWithoutWorktree(): Boolean =
    target.worktree && target.error.orEmpty().contains("git repositor", ignoreCase = true)

/** "Run 2", by [FanOutRun.index]. */
internal fun runNumber(run: FanOutRun): Int = run.index + 1
