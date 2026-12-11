package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.StartParams
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Longest group label (PROTOCOL §6: the prompt's first line, ≤ 60 characters). */
internal const val GROUP_LABEL_MAX = 60

/**
 * Starts [prompt] on every target in parallel as one fan-out group (PROTOCOL §6) through [start] (a repository's
 * `startSession`). Runs that share a folder on one computer get `isolate = "worktree"` when [isolate] is on, so they
 * don't overwrite each other's files. [newGroupId] makes the group id (a UUID).
 */
internal suspend fun runFanOut(
    prompt: String,
    targets: List<FanOutTarget>,
    isolate: Boolean,
    newGroupId: () -> String = { UUID.randomUUID().toString() },
    start: suspend (machineId: String, params: StartParams) -> Result<Session>,
): Result<FanOutResult> {
    if (targets.isEmpty()) return Result.failure(BatonException("bad_request", "Pick at least one computer and agent."))
    if (prompt.isBlank()) return Result.failure(BatonException("bad_request", "Write what the agents should do."))
    val groupId = newGroupId()
    val label = groupLabel(prompt)
    val sharing = targets.groupingBy { it.machineId to folderKey(it.cwd) }.eachCount()
    val runs = coroutineScope {
        targets.mapIndexed { index, target ->
            async {
                val ownWorktree = isolate && (sharing[target.machineId to folderKey(target.cwd)] ?: 0) > 1
                val params = StartParams(
                    agent = target.agent,
                    cwd = target.cwd,
                    prompt = prompt,
                    model = target.model,
                    mode = target.mode,
                    effort = target.effort,
                    ultracode = if (target.ultracode) true else null,
                    group = SessionGroup(id = groupId, label = label, index = index, size = targets.size),
                    isolate = if (ownWorktree) "worktree" else null,
                )
                start(target.machineId, params).fold(
                    onSuccess = { FanOutRun(target, it, null) },
                    onFailure = { FanOutRun(target, null, runError(it, target)) },
                )
            }
        }.awaitAll()
    }
    return Result.success(FanOutResult(groupId, runs))
}

/** The group label: the prompt's first non-blank line, shortened to [GROUP_LABEL_MAX] characters. */
internal fun groupLabel(prompt: String): String? {
    val first = prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
    if (first.length <= GROUP_LABEL_MAX) return first
    var cut = first.take(GROUP_LABEL_MAX - 1)
    if (cut.last().isHighSurrogate()) cut = cut.dropLast(1)
    return cut.trimEnd() + "…"
}

/** Why a run didn't start, in words for the run's card. */
internal fun runError(error: Throwable, target: FanOutTarget): String {
    val folder = target.cwd.trimEnd('/').substringAfterLast('/').ifEmpty { target.cwd }
    return when {
        error is BatonException && error.isNotGitRepository() ->
            "$folder isn't a git repository, so this run can't get its own worktree. Pick a git project, or run without worktrees."
        else -> error.message?.takeIf { it.isNotBlank() } ?: "Couldn't start this run."
    }
}

private fun folderKey(cwd: String): String = cwd.trim().trimEnd('/').ifEmpty { "/" }

/**
 * One fan-out (PROTOCOL §6) as the phone sees it: the runs (sessions on any computer) that share `group.id`, ordered
 * by `group.index`. Runs that failed to start are not sessions, so [runs] can be shorter than [size].
 */
data class FanOutGroup(
    val id: String,
    val label: String?,
    /** How many runs were started together. */
    val size: Int,
    val runs: List<SessionEntry>,
) {
    /** Runs still working or waiting for an answer. */
    val active: List<SessionEntry>
        get() = runs.filter { it.session.status == SessionStatus.Running || it.session.status == SessionStatus.Waiting }

    /** When the first run started. */
    val startedAt: Long get() = runs.minOfOrNull { it.session.createdAt } ?: 0L
}

/** The fan-out groups among these sessions (from every computer), newest first. Sessions without a group are left out. */
fun List<SessionEntry>.fanOutGroups(): List<FanOutGroup> =
    mapNotNull { entry -> entry.session.group?.let { it to entry } }
        .groupBy({ it.first.id }, { it })
        .map { (id, members) ->
            val runs = members.sortedWith(compareBy<Pair<SessionGroup, SessionEntry>>({ it.first.index }, { it.second.key }))
            FanOutGroup(
                id = id,
                label = runs.firstNotNullOfOrNull { (group, _) -> group.label?.takeIf { it.isNotBlank() } },
                size = maxOf(runs.size, runs.maxOf { it.first.size }),
                runs = runs.map { it.second },
            )
        }
        .sortedWith(compareByDescending<FanOutGroup> { it.startedAt }.thenBy { it.id })
