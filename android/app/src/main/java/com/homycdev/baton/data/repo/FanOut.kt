package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.StartParams
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Starts [prompt] on every target in parallel as one fan-out group (PROTOCOL §6) through [start] (a repository's
 * `startSession`). Runs that share a folder on one computer get `isolate = "worktree"` when [isolate] is on, so they
 * don't overwrite each other's files.
 */
internal suspend fun runFanOut(
    prompt: String,
    targets: List<FanOutTarget>,
    isolate: Boolean,
    start: suspend (machineId: String, params: StartParams) -> Result<com.homycdev.baton.data.protocol.Session>,
): Result<FanOutResult> {
    if (targets.isEmpty()) return Result.failure(BatonException("bad_request", "Pick at least one computer and agent."))
    if (prompt.isBlank()) return Result.failure(BatonException("bad_request", "Write what the agents should do."))
    val groupId = UUID.randomUUID().toString()
    val label = prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(60)
    val sharing = targets.groupingBy { it.machineId to it.cwd }.eachCount()
    val runs = coroutineScope {
        targets.mapIndexed { index, target ->
            async {
                val ownWorktree = isolate && (sharing[target.machineId to target.cwd] ?: 0) > 1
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
                    onFailure = { FanOutRun(target, null, it.message ?: "Couldn't start this run") },
                )
            }
        }.awaitAll()
    }
    return Result.success(FanOutResult(groupId, runs))
}
