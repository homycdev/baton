package com.homycdev.baton.ui.screens.fanout

import com.homycdev.baton.ui.screens.machines.agentProductName

/*
 * Words for fan-out runs (no Android or Compose types; unit-tested).
 */

internal fun runStateLabel(state: RunState): String = when (state) {
    RunState.Working -> "Working"
    RunState.NeedsYou -> "Needs you"
    RunState.Done -> "Done"
    RunState.Failed -> "Failed"
    RunState.Stopped -> "Stopped"
    RunState.Offline -> "Offline"
    RunState.NotStarted -> "Didn't start"
}

/** "Run 1, Claude Code on Studio: working. Run 2, Codex on Air: done." */
internal fun runDotsDescription(runs: List<FanOutRun>): String = runs.joinToString(" ") { run ->
    "Run ${runNumber(run)}, ${agentProductName(run.agent)} on ${run.machineName}: ${runStateLabel(run.state).lowercase()}."
}

/** "2 working · 1 done · 1 didn't start". */
internal fun runCountsText(board: FanOutBoard): String {
    val order = listOf(
        RunState.Working, RunState.NeedsYou, RunState.Done, RunState.Failed,
        RunState.Stopped, RunState.Offline, RunState.NotStarted,
    )
    return order.mapNotNull { state ->
        val n = board.count(state)
        if (n == 0) null else when (state) {
            RunState.NeedsYou -> if (n == 1) "1 needs you" else "$n need you"
            else -> "$n ${runStateLabel(state).lowercase()}"
        }
    }.joinToString(" · ")
}
