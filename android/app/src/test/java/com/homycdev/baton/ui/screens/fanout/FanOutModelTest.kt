package com.homycdev.baton.ui.screens.fanout

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionCapabilities
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionProgress
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.protocol.Usage
import com.homycdev.baton.data.protocol.Worktree
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.FanOutResult
import com.homycdev.baton.data.repo.FanOutRun
import com.homycdev.baton.data.repo.FanOutTarget
import com.homycdev.baton.data.repo.SessionEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FanOutModelTest {

    @Test
    fun runsWaitingOnTheUserAreNotCalledStillWorking() {
        assertEquals("2 runs still working. You can keep one any time.", runningBannerText(working = 2, needsYou = 0))
        assertEquals(
            "2 runs need you · 1 still working. Open them to answer; you can keep one any time.",
            runningBannerText(working = 1, needsYou = 2),
        )
        assertEquals("1 run needs you. Open it to answer, or keep one any time.", runningBannerText(working = 0, needsYou = 1))
    }


    private val now = 1_800_000_000_000L
    private val managed = SessionCapabilities(send = true, interrupt = true, stop = true, discardWorktree = true)

    private fun run(
        id: String,
        index: Int,
        machine: String = "m1",
        status: SessionStatus = SessionStatus.Running,
        agent: Agent = Agent.Claude,
        group: String = "g1",
        size: Int = 3,
        online: Boolean = true,
        control: Control = Control.Managed,
        caps: SessionCapabilities = managed,
        created: Long = now - 600_000,
        updated: Long = now - 60_000,
        cost: Double? = null,
        worktree: Worktree? = Worktree(path = "/Users/me/.baton/worktrees/baton-g1-$index", branch = "baton/g1-$index", baseBranch = "main", repoPath = "/Users/me/code/baton"),
    ) = SessionEntry(
        machineId = machine,
        machineName = machine.uppercase(),
        session = Session(
            id = id,
            agent = agent,
            title = "Run $id",
            status = status,
            control = control,
            createdAt = created,
            updatedAt = updated,
            capabilities = caps,
            group = SessionGroup(id = group, label = "Add rate limiting", index = index, size = size),
            worktree = worktree,
            usage = cost?.let { Usage(inputTokens = 1000, outputTokens = 500, costUsd = it) },
        ),
        online = online,
    )

    private fun launch(vararg targets: SavedLaunchTarget) =
        SavedLaunch(groupId = "g1", prompt = "Add rate limiting\nto every endpoint", label = "Add rate limiting", startedAt = now - 700_000, targets = targets.toList())

    private fun target(index: Int, machine: String = "m2", error: String? = null, sessionId: String? = null) = SavedLaunchTarget(
        index = index,
        machineId = machine,
        machineName = machine.uppercase(),
        agent = Agent.Codex,
        cwd = "/w/baton",
        sessionId = sessionId,
        error = error,
    )

    @Test
    fun aBoardGathersRunsFromEveryComputerInIndexOrder() {
        val sessions = listOf(
            run("s2", 2, machine = "m2", agent = Agent.Codex),
            run("s0", 0),
            run("other", 0, group = "g2"),
            run("s1", 1, status = SessionStatus.Idle),
        )
        val board = buildFanOutBoard("g1", sessions, emptyList(), null, null)!!
        assertEquals(listOf(0, 1, 2), board.runs.map { it.index })
        assertEquals(listOf("m1/s0", "m1/s1", "m2/s2"), board.runs.map { it.key })
        assertEquals("Add rate limiting", board.title)
        assertEquals(3, board.size)
        assertEquals(FanOutPhase.Running, board.phase)
        assertEquals(now - 600_000, board.startedAt)
        assertNull(buildFanOutBoard("nope", sessions, emptyList(), null, null))
    }

    @Test
    fun runStatesReflectApprovalsAndOfflineComputers() {
        val waitingRun = run("s0", 0, status = SessionStatus.Running)
        val approval = ApprovalEntry("m1", "M1", Approval(id = "a1", sessionId = "s0"), waitingRun.session)
        assertEquals(RunState.NeedsYou, runStateOf(waitingRun, pendingApprovals = true))
        assertEquals(RunState.Working, runStateOf(waitingRun, pendingApprovals = false))
        assertEquals(RunState.Offline, runStateOf(run("x", 0, online = false), false))
        assertEquals(RunState.Done, runStateOf(run("x", 0, status = SessionStatus.Idle), false))
        assertEquals(RunState.Failed, runStateOf(run("x", 0, status = SessionStatus.Error), false))
        assertEquals(RunState.Stopped, runStateOf(run("x", 0, status = SessionStatus.Ended, control = Control.History), false))
        val board = buildFanOutBoard("g1", listOf(waitingRun), listOf(approval), null, null)!!
        assertEquals(RunState.NeedsYou, board.runs.single().state)
    }

    @Test
    fun aForkedRunCountsOnceAndTheLiveCopyWins() {
        val history = run("old", 0, status = SessionStatus.Ended, control = Control.History, updated = now - 1_000)
        val live = run("new", 0, status = SessionStatus.Idle, control = Control.Managed, updated = now - 50_000)
        val board = buildFanOutBoard("g1", listOf(history, live), emptyList(), null, null)!!
        assertEquals(listOf("m1/new"), board.runs.map { it.key })
    }

    @Test
    fun runsThatDidntStartComeFromTheLaunchRecord() {
        val sessions = listOf(run("s0", 0, status = SessionStatus.Idle), run("s1", 1, status = SessionStatus.Idle))
        val record = launch(target(0, "m1", sessionId = "s0"), target(1, "m1", sessionId = "s1"), target(2, error = "baton isn't a git repository"))
        val board = buildFanOutBoard("g1", sessions, emptyList(), record, null)!!
        assertEquals(3, board.runs.size)
        val failed = board.runs[2] as UnstartedRun
        assertEquals(RunState.NotStarted, failed.state)
        assertEquals("baton isn't a git repository", failed.error)
        assertEquals("Add rate limiting\nto every endpoint", board.prompt)
        assertEquals(FanOutPhase.AwaitingChoice, board.phase)
        // A retry that started is a session: the failure disappears.
        val retried = buildFanOutBoard("g1", sessions + run("s2", 2, machine = "m2", status = SessionStatus.Running), emptyList(), record, null)!!
        assertTrue(retried.runs.all { it is StartedRun })
        assertEquals(FanOutPhase.Running, retried.phase)
        // Every start failed: the board still exists, from the record alone.
        val nothing = buildFanOutBoard("g1", emptyList(), emptyList(), launch(target(0, error = "x"), target(1, error = "y")), null)!!
        assertEquals(2, nothing.runs.size)
        assertTrue(nothing.started.isEmpty())
    }

    @Test
    fun phasesFollowTheRunsAndTheUsersChoice() {
        val done = listOf(run("s0", 0, status = SessionStatus.Idle), run("s1", 1, status = SessionStatus.Error))
        assertEquals(FanOutPhase.AwaitingChoice, buildFanOutBoard("g1", done, emptyList(), null, null)!!.phase)
        val kept = buildFanOutBoard("g1", done, emptyList(), null, FanOutChoice(winner = "m1/s0"))!!
        assertEquals(FanOutPhase.Decided, kept.phase)
        assertEquals("m1/s0", kept.winnerKey)
        val dismissed = buildFanOutBoard("g1", done, emptyList(), null, FanOutChoice(dismissed = true))!!
        assertEquals(FanOutPhase.Decided, dismissed.phase)
        // A winner that isn't a run anymore doesn't count.
        assertEquals(FanOutPhase.AwaitingChoice, buildFanOutBoard("g1", done, emptyList(), null, FanOutChoice(winner = "m9/zz"))!!.phase)
        val offline = listOf(run("s0", 0, online = false), run("s1", 1, online = false))
        assertEquals(FanOutPhase.Unknown, buildFanOutBoard("g1", offline, emptyList(), null, null)!!.phase)
    }

    @Test
    fun homeShowsRunningFanOutsAndRecentOnesWaitingForAChoice() {
        val running = listOf(run("a0", 0, group = "run"), run("a1", 1, group = "run", status = SessionStatus.Idle))
        val finished = listOf(run("b0", 0, group = "fresh", status = SessionStatus.Idle), run("b1", 1, group = "fresh", status = SessionStatus.Idle))
        val stale = listOf(run("c0", 0, group = "stale", status = SessionStatus.Idle, updated = now - AwaitingChoiceWindowMs - 1))
        val kept = listOf(run("d0", 0, group = "kept", status = SessionStatus.Idle))
        val boards = buildFanOutBoards(running + finished + stale + kept, emptyList(), emptyMap(), mapOf("kept" to FanOutChoice(winner = "m1/d0")))
        val home = homeFanOuts(boards, now, choicesKnown = true)
        assertEquals(listOf("run"), home.running.map { it.groupId })
        assertEquals(listOf("fresh"), home.awaiting.map { it.groupId })
        // Runs of both cards stay out of Home's own "done" cards.
        assertEquals(setOf("m1/a0", "m1/a1", "m1/b0", "m1/b1"), home.representedSessionKeys)
        // Until the choices are read nothing claims to wait for one.
        assertTrue(homeFanOuts(boards, now, choicesKnown = false).awaiting.isEmpty())
    }

    @Test
    fun factsLineUpForComparison() {
        val working = StartedRun(0, run("s0", 0).let { e -> e.copy(session = e.session.copy(progress = SessionProgress(3, 7, "Write tests"))) }, RunState.Working)
        val facts = runFacts(working, now)
        assertEquals(600_000L, facts.elapsedMs)
        assertEquals(3, facts.stepsDone)
        assertEquals(7, facts.stepsTotal)
        assertEquals("Write tests", facts.currentStep)
        assertEquals("baton/g1-0", facts.branch)
        assertEquals("main", facts.baseBranch)
        val finished = StartedRun(1, run("s1", 1, status = SessionStatus.Idle, cost = 0.42, created = now - 500_000, updated = now - 200_000), RunState.Done)
        val doneFacts = runFacts(finished, now)
        assertEquals(300_000L, doneFacts.elapsedMs)
        assertEquals(1500L, doneFacts.tokens)
        assertEquals(0.42, doneFacts.costUsd!!, 1e-9)
    }

    @Test
    fun badgesGoToTheOnlyFastestAndCheapestFinishedRuns() {
        val a = StartedRun(0, run("a", 0, status = SessionStatus.Idle, created = 1_000, updated = 1_100, cost = 0.30), RunState.Done)
        val b = StartedRun(1, run("b", 1, status = SessionStatus.Idle, created = 1_000, updated = 1_200, cost = 0.10), RunState.Done)
        val c = StartedRun(2, run("c", 2, status = SessionStatus.Running), RunState.Working)
        val badges = runBadges(listOf(a, b, c))
        assertEquals(setOf(RunBadge.Fastest), badges[a.key])
        assertEquals(setOf(RunBadge.Cheapest), badges[b.key])
        assertNull(badges[c.key])
        // One finished run: nothing to compare.
        assertTrue(runBadges(listOf(a, c)).isEmpty())
        // A tie earns nothing.
        val tie = StartedRun(3, run("d", 3, status = SessionStatus.Idle, created = 1_000, updated = 1_100, cost = 0.30), RunState.Done)
        assertTrue(runBadges(listOf(a, tie)).isEmpty())
    }

    @Test
    fun theLatestAnswerIsTheNewestAssistantText() {
        val items = listOf(
            TranscriptItem("u", ItemKind.User, ts = 1, text = "Do it"),
            TranscriptItem("a1", ItemKind.Assistant, ts = 2, text = "Looking…"),
            TranscriptItem("t", ItemKind.Tool, ts = 3),
            TranscriptItem("a2", ItemKind.Assistant, ts = 4, text = "  Done: added a limiter.  ", streaming = true),
            TranscriptItem("a3", ItemKind.Assistant, ts = 5, text = " "),
        )
        assertEquals(LatestAnswer("Done: added a limiter.", streaming = true, ts = 4), latestAnswer(items))
        assertNull(latestAnswer(items.take(1)))
    }

    @Test
    fun keepingStopsWhatBatonOwnsAndInterruptsTheRest() {
        val winner = run("w", 0, status = SessionStatus.Idle)
        val busy = run("b", 1, status = SessionStatus.Running)
        val observed = run("o", 2, status = SessionStatus.Running, control = Control.Observed, caps = SessionCapabilities(interrupt = true))
        val stuck = run("x", 3, status = SessionStatus.Running, control = Control.Observed, caps = SessionCapabilities())
        val ended = run("e", 4, status = SessionStatus.Ended, control = Control.History, caps = SessionCapabilities(discardWorktree = true))
        val far = run("f", 5, status = SessionStatus.Running, online = false)
        val board = buildFanOutBoard("g1", listOf(winner, busy, observed, stuck, ended, far), emptyList(), null, null)!!
        val plan = keepPlan(board, "m1/w")
        assertEquals(listOf("m1/b"), plan.stop.map { it.key })
        assertEquals(listOf("m1/o"), plan.interrupt.map { it.key })
        assertEquals(listOf("m1/x", "m1/f"), plan.unstoppable.map { it.key })
        // Worktrees Baton may remove: online runs with the capability (never the winner's).
        assertEquals(listOf("m1/b", "m1/e"), plan.discardable.map { it.key })
        assertEquals("Merge your branch baton/g1-0 into main and summarise the changes", plan.mergeMessage)
        assertTrue(plan.canMessageWinner)
    }

    @Test
    fun aWinnerWithoutAWorktreeGetsNoMergeRequest() {
        val winner = run("w", 0, status = SessionStatus.Idle, worktree = null)
        val board = buildFanOutBoard("g1", listOf(winner, run("b", 1)), emptyList(), null, null)!!
        assertNull(keepPlan(board, "m1/w").mergeMessage)
        assertEquals(
            "Merge your branch baton/x into the branch the repository is on and summarise the changes",
            mergeMessage("baton/x", null),
        )
    }

    @Test
    fun costsReadNaturally() {
        assertEquals("$0.42", formatCost(0.4213))
        assertEquals("<$0.01", formatCost(0.004))
        assertEquals("$12.30", formatCost(12.3))
        assertEquals("$140", formatCost(140.2))
    }

    @Test
    fun launchRecordsKeepWhatTheBridgeDoesntReport() {
        val group = SessionGroup("g1", "Add rate limiting", 0, 2)
        val t0 = FanOutTarget("m1", Agent.Claude, "/w/baton", mode = "bypassPermissions", effort = "max", ultracode = true)
        val t1 = FanOutTarget("m2", Agent.Codex, "/w/baton", effort = "high")
        val result = FanOutResult(
            groupId = "g1",
            runs = listOf(
                FanOutRun(t0, Session(id = "s0", group = group), null),
                FanOutRun(t1, null, "Codex isn't signed in"),
            ),
        )
        val record = savedLaunch("Add rate limiting\nplease", result, { it.uppercase() }, { it == 0 }, now)
        assertEquals("Add rate limiting", record.label)
        assertEquals(listOf(0, 1), record.targets.map { it.index })
        val first = record.targets[0]
        assertEquals("s0", first.sessionId)
        assertNull(first.error)
        assertNull(first.mode) // Full auto is never kept for a retry.
        assertTrue(first.ultracode)
        assertTrue(first.worktree)
        val second = record.targets[1]
        assertEquals("M2", second.machineName)
        assertEquals("Codex isn't signed in", second.error)
        assertFalse(second.worktree)
    }

    @Test
    fun theMemoryIsPrunedAndRetriesAreRecorded() {
        val old = SavedLaunch("old", "p", null, startedAt = now - FanOutMemoryMs - 1, targets = emptyList())
        val fresh = launch(target(0, error = "boom"))
        var memory = FanOutMemory().withLaunch(old, now).withLaunch(fresh, now)
        assertEquals(setOf("g1"), memory.launches.keys)
        memory = memory.withRetry("g1", 0, sessionId = "s9", error = null)
        assertEquals("s9", memory.launches["g1"]?.targets?.single()?.sessionId)
        assertNull(memory.launches["g1"]?.targets?.single()?.error)
        memory = memory.withChoice("g1", FanOutChoice(winner = "m1/s9", at = now), now)
        assertEquals("m1/s9", memory.choices["g1"]?.winner)
        assertTrue(memory.withChoice("x", FanOutChoice(dismissed = true, at = 0), now).choices["x"] == null)
    }

    @Test
    fun wordsForRuns() {
        val board = buildFanOutBoard(
            "g1",
            listOf(run("s0", 0), run("s1", 1, status = SessionStatus.Idle), run("s2", 2, status = SessionStatus.Waiting, machine = "m2", agent = Agent.Codex)),
            emptyList(),
            launch(target(3, error = "nope")),
            null,
        )!!
        assertEquals("1 working · 1 needs you · 1 done · 1 didn't start", runCountsText(board))
        assertEquals(
            "Run 1, Claude Code on M1: working. Run 2, Claude Code on M1: done.",
            runDotsDescription(board.runs.take(2)),
        )
    }

    @Test
    fun keptRunsKeepTheTimesTheyHadWhenChosen() {
        val sessions = listOf(
            run("w", 0, status = SessionStatus.Running, created = now - 900_000),
            run("b", 1, status = SessionStatus.Ended, control = Control.History, created = now - 900_000, updated = now),
        )
        val choice = FanOutChoice(winner = "m1/w", at = now, elapsed = mapOf("m1/w" to 240_000L, "m1/b" to 300_000L))
        val board = buildFanOutBoard("g1", sessions, emptyList(), null, choice)!!
        assertEquals(240_000L, board.frozenElapsed["m1/w"])
        val winner = board.started.first()
        // The merge it works on now doesn't count; neither does the stop of the other run.
        assertEquals(240_000L, runFacts(winner, now, board.frozenElapsed[winner.key]).elapsedMs)
        assertEquals(900_000L, runFacts(winner, now).elapsedMs)
        // Without a kept run nothing is frozen.
        assertTrue(buildFanOutBoard("g1", sessions, emptyList(), null, FanOutChoice(dismissed = true, elapsed = choice.elapsed))!!.frozenElapsed.isEmpty())
    }

    @Test
    fun theStepsColumnOnlyShowsWhenARunHasSteps() {
        val plain = buildFanOutBoard("g1", listOf(run("a", 0), run("b", 1)), emptyList(), null, null)!!
        assertFalse(plain.showsSteps())
        val withSteps = run("c", 2).let { e -> e.copy(session = e.session.copy(progress = SessionProgress(1, 4))) }
        assertTrue(buildFanOutBoard("g1", listOf(run("a", 0), withSteps), emptyList(), null, null)!!.showsSteps())
    }

    @Test
    fun runsThatNeededAWorktreeInAPlainFolderCanStartWithoutOne() {
        val notGit = UnstartedRun(0, "g1", target(0, error = "notes isn't a git repository, so this run can't get its own worktree.").copy(worktree = true))
        assertTrue(notGit.canStartWithoutWorktree())
        // Without a worktree in the first place, or for other errors, there is nothing to drop.
        assertFalse(UnstartedRun(0, "g1", target(0, error = "not a git repository")).canStartWithoutWorktree())
        assertFalse(UnstartedRun(0, "g1", target(0, error = "Codex isn't signed in").copy(worktree = true)).canStartWithoutWorktree())
    }
}
