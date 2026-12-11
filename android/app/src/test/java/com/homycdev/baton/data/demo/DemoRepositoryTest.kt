package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentRunStatus
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.DiffStats
import com.homycdev.baton.data.repo.FanOutTarget
import com.homycdev.baton.data.repo.MachineNames
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.data.repo.fanOutGroups
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoRepositoryTest {

    @Test
    fun seededWorldCoversEveryState() = withRepo { repo ->
        val sessions = repo.sessions.value
        assertEquals(3, repo.machines.value.size)
        assertEquals(listOf(true, true, false), repo.machines.value.map { it.online })
        assertEquals(SessionStatus.entries.toSet(), sessions.map { it.session.status }.toSet())
        assertEquals(Control.entries.toSet(), sessions.map { it.session.control }.toSet())
        assertEquals(setOf(Agent.Claude, Agent.Codex), sessions.map { it.session.agent }.toSet())
        assertTrue("an observed session that can be nudged", sessions.any { it.session.control == Control.Observed && it.session.capabilities.nudge })
        assertTrue("a view-only session", sessions.any { it.session.control == Control.Observed && !it.session.capabilities.nudge })
        assertTrue("an unread finished turn", sessions.any { it.unread && it.session.status == SessionStatus.Idle })
        assertTrue("running sessions report progress", sessions.any { it.session.status == SessionStatus.Running && it.session.progress != null })
        assertTrue("sessions on the offline computer are stale", sessions.filter { it.machineId == DemoIds.AIR }.all { !it.online })
        assertEquals("keys are unique", sessions.size, sessions.map { it.key }.toSet().size)
        assertEquals("newest activity first", sessions.sortedByDescending { it.session.updatedAt }, sessions)

        val approvals = repo.approvals.value
        assertEquals(setOf(ApprovalKind.Edit, ApprovalKind.Command, ApprovalKind.Question), approvals.map { it.approval.kind }.toSet())
        assertTrue(approvals.any { it.approval.risk == Risk.High && Decision.ALLOW_ALWAYS !in it.approval.decisions })
        assertTrue(approvals.any { it.approval.questions.orEmpty().any { q -> q.multiSelect } })
        assertEquals("oldest first", approvals.sortedBy { it.approval.createdAt }, approvals)
        approvals.forEach { a ->
            val session = sessions.first { it.machineId == a.machineId && it.session.id == a.approval.sessionId }.session
            assertEquals(SessionStatus.Waiting, session.status)
            assertEquals(1, session.pendingApprovals)
        }

        val inbox = repo.inbox.value
        assertTrue(inbox.isNotEmpty())
        assertEquals("newest first", inbox.sortedByDescending { it.notice.ts }, inbox)
        assertTrue(inbox.any { !it.read })
    }

    @Test
    fun transcriptsExerciseEveryItemAndToolKind() = withRepo { repo ->
        val itemKinds = mutableSetOf<ItemKind>()
        val toolKinds = mutableSetOf<ToolKind>()
        for (entry in repo.sessions.value) {
            repo.loadOlder(entry.machineId, entry.session.id)
            val state = repo.transcript(entry.machineId, entry.session.id).first { !it.loading }
            assertTrue("${entry.session.title} has a transcript", state.items.isNotEmpty())
            assertFalse(state.hasMore)
            assertEquals("item ids are unique in ${entry.session.title}", state.items.size, state.items.map { it.id }.toSet().size)
            itemKinds += state.items.map { it.kind }
            toolKinds += state.items.mapNotNull { it.tool?.kind }
        }
        assertEquals(ItemKind.entries.toSet(), itemKinds)
        assertTrue(
            toolKinds.containsAll(
                listOf(
                    ToolKind.Shell, ToolKind.Edit, ToolKind.Write, ToolKind.Read, ToolKind.Search, ToolKind.Web, ToolKind.Task,
                    ToolKind.Todo, ToolKind.Mcp, ToolKind.Plan, ToolKind.Workflow,
                ),
            ),
        )
    }

    @Test
    fun olderItemsLoadOnRequest() = withRepo { repo ->
        val haptics = repo.sessions.value.first { it.session.title == "Wire haptics into notifications" }
        val before = repo.transcript(haptics.machineId, haptics.session.id).first { !it.loading }
        assertTrue(before.hasMore)
        repo.loadOlder(haptics.machineId, haptics.session.id)
        val after = repo.transcript(haptics.machineId, haptics.session.id).first { !it.loading && !it.hasMore }
        assertTrue(after.items.size > before.items.size)
        assertTrue(after.items.any { it.tool?.kind == ToolKind.Plan })
    }

    @Test
    fun theFirstLiveRequestArrivesAfterAboutFifteenSeconds() = withRepo(timeScale = 10.0, autoplay = true) { repo ->
        val started = System.currentTimeMillis()
        val seeded = repo.approvals.value.map { it.key }.toSet()
        val first = withTimeout(10_000) {
            repo.events.first { it is RepoEvent.ApprovalRequested && it.entry.key !in seeded } as RepoEvent.ApprovalRequested
        }
        val storySeconds = (System.currentTimeMillis() - started) * 10 / 1000.0
        assertTrue("first request after $storySeconds s", storySeconds in 12.0..25.0)
        assertEquals(ApprovalKind.Tool, first.entry.approval.kind)
        assertEquals(SessionStatus.Waiting, session(repo, first.entry.machineId, first.entry.approval.sessionId)?.session?.status)
    }

    @Test
    fun answeringARequestContinuesTheStory() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val events = CopyOnWriteArrayList<RepoEvent>()
        val collector = launch(Dispatchers.Default) { repo.events.collect { events += it } }
        delay(50)
        val edit = repo.approvals.value.first { it.approval.kind == ApprovalKind.Edit }
        val result = repo.respond(edit.machineId, edit.approval.id, Decision.ALLOW_ALWAYS)
        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        assertFalse(repo.approvals.value.any { it.key == edit.key })
        eventually { events.filterIsInstance<RepoEvent.ApprovalResolved>().firstOrNull { it.approvalId == edit.approval.id } }
            .let { assertEquals("phone", it.resolvedBy) }
        // "Always" on an edit switches Claude to Auto-edit, so the story runs to the end without asking again.
        val done = eventually {
            session(repo, edit.machineId, edit.approval.sessionId)?.takeIf { it.session.status == SessionStatus.Idle }
        }
        assertEquals("acceptEdits", done.session.mode)
        // The finished-turn notice (inbox entry, event, unread mark) lands just after the status turns idle.
        eventually { session(repo, edit.machineId, edit.approval.sessionId)?.takeIf { it.unread } }
        eventually {
            repo.inbox.value.firstOrNull { it.notice.sessionId == edit.approval.sessionId && it.notice.kind == NoticeKind.TurnComplete }
        }
        eventually { events.firstOrNull { it is RepoEvent.NoticeReceived && it.notice.sessionId == edit.approval.sessionId } }
        val transcript = repo.transcript(edit.machineId, edit.approval.sessionId).first { !it.loading }
        assertTrue(transcript.items.none { it.tool?.status == ToolStatus.Pending })
        collector.cancel()
    }

    @Test
    fun denyingARequestEndsTheTurnPolitely() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val command = repo.approvals.value.first { it.approval.kind == ApprovalKind.Command }
        assertTrue(repo.respond(command.machineId, command.approval.id, Decision.DENY, message = "not on staging").isSuccess)
        val idle = eventually {
            session(repo, command.machineId, command.approval.sessionId)?.takeIf { it.session.status == SessionStatus.Idle }
        }
        val items = repo.transcript(idle.machineId, idle.session.id).first { !it.loading }.items
        assertTrue(items.any { item -> item.tool.let { it?.status == ToolStatus.Denied && it.output?.contains("not on staging") == true } })
        assertEquals(ItemKind.Assistant, items.last().kind)
    }

    @Test
    fun answeringAQuestionUsesTheAnswers() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val question = repo.approvals.value.first { it.approval.kind == ApprovalKind.Question }
        val missing = repo.respond(question.machineId, question.approval.id, Decision.ALLOW)
        assertEquals(ErrorCodes.BAD_REQUEST, (missing.exceptionOrNull() as BatonException).code)
        val answers = mapOf("store" to "In-process LRU", "envs" to "dev, staging")
        assertTrue(repo.respond(question.machineId, question.approval.id, Decision.ALLOW, answers = answers).isSuccess)
        // The design doc needs an edit approval in Ask mode; allow it too.
        val write = eventually { repo.approvals.value.firstOrNull { it.approval.sessionId == question.approval.sessionId } }
        assertEquals(ApprovalKind.Edit, write.approval.kind)
        assertTrue(write.approval.diff.orEmpty().contains("In-process LRU"))
        assertTrue(repo.respond(write.machineId, write.approval.id, Decision.ALLOW).isSuccess)
        val idle = eventually { session(repo, question.machineId, question.approval.sessionId)?.takeIf { it.session.status == SessionStatus.Idle } }
        assertTrue(idle.unread)
    }

    @Test
    fun invalidAnswersAreRejected() = withRepo { repo ->
        val high = repo.approvals.value.first { it.approval.risk == Risk.High }
        val always = repo.respond(high.machineId, high.approval.id, Decision.ALLOW_ALWAYS)
        assertEquals(ErrorCodes.BAD_REQUEST, (always.exceptionOrNull() as BatonException).code)
        val unknown = repo.respond(high.machineId, "ap_missing", Decision.ALLOW)
        assertEquals(ErrorCodes.NOT_FOUND, (unknown.exceptionOrNull() as BatonException).code)
    }

    @Test
    fun sendingAMessageGetsAReply() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val release = repo.sessions.value.first { it.session.title == "Release notes for 0.9" }
        val result = repo.send(release.machineId, release.session.id, "Run the tests")
        assertTrue(result.exceptionOrNull()?.message, result.isSuccess)
        val transcript = eventually {
            repo.transcript(release.machineId, release.session.id).first { !it.loading }
                .takeIf { state -> state.items.any { it.kind == ItemKind.User && it.text == "Run the tests" } && state.items.last().kind == ItemKind.Assistant }
        }
        assertTrue(transcript.items.any { item -> item.tool.let { it?.kind == ToolKind.Shell && it.status == ToolStatus.Ok } })
        eventually { session(repo, release.machineId, release.session.id)?.takeIf { it.session.status == SessionStatus.Idle } }

        val blank = repo.send(release.machineId, release.session.id, "   ")
        assertEquals(ErrorCodes.BAD_REQUEST, (blank.exceptionOrNull() as BatonException).code)
    }

    @Test
    fun nudgesAndViewOnlySessions() = withRepo { repo ->
        val observed = repo.sessions.value.first { it.session.control == Control.Observed && it.session.capabilities.nudge }
        assertTrue(repo.send(observed.machineId, observed.session.id, "use British spelling").isSuccess)
        val items = repo.transcript(observed.machineId, observed.session.id).first { !it.loading }.items
        // A nudge shows up as a user message labelled as coming from Baton, like the bridge reports it.
        val note = items.last { it.via == MessageVia.Nudge }
        assertEquals(ItemKind.User, note.kind)
        assertEquals("use British spelling", note.text)
        assertEquals("Baton", note.from)

        val viewOnly = repo.sessions.value.first { it.session.control == Control.Observed && !it.session.capabilities.nudge }
        val refused = repo.send(viewOnly.machineId, viewOnly.session.id, "hello")
        assertEquals(ErrorCodes.NOT_CONTROLLABLE, (refused.exceptionOrNull() as BatonException).code)
        val takeover = repo.takeover(viewOnly.machineId, viewOnly.session.id)
        assertEquals(ErrorCodes.NOT_CONTROLLABLE, (takeover.exceptionOrNull() as BatonException).code)
    }

    @Test
    fun takeoverForksTerminalSessionsAndResumesHistory() = withRepo { repo ->
        val observed = repo.sessions.value.first { it.session.control == Control.Observed && it.session.capabilities.takeover }
        val fork = repo.takeover(observed.machineId, observed.session.id).getOrThrow()
        assertNotEquals(observed.session.id, fork.id)
        assertEquals(Control.Managed, fork.control)
        assertTrue(fork.capabilities.send && fork.capabilities.interrupt)
        assertNotNull(session(repo, observed.machineId, fork.id))
        assertEquals(Control.Observed, session(repo, observed.machineId, observed.session.id)?.session?.control)

        val history = repo.sessions.value.first { it.session.control == Control.History && it.online }
        val resumed = repo.takeover(history.machineId, history.session.id).getOrThrow()
        assertEquals(history.session.id, resumed.id)
        assertEquals(Control.Managed, resumed.control)
        assertEquals(SessionStatus.Idle, resumed.status)

        val offline = repo.sessions.value.first { !it.online }
        assertEquals(ErrorCodes.TIMEOUT, (repo.takeover(offline.machineId, offline.session.id).exceptionOrNull() as BatonException).code)
    }

    @Test
    fun startInterruptAndStopASession() = withRepo(autoplay = true) { repo ->
        val started = repo.startSession(DemoIds.STUDIO, StartParams(Agent.Claude, "/Users/alex/code/baton", "Add a settings toggle for haptics")).getOrThrow()
        assertEquals(SessionStatus.Running, started.status)
        assertEquals(Control.Managed, started.control)
        assertEquals("Add a settings toggle for haptics", started.title)
        assertEquals("opus-5.5", started.model)
        assertEquals("default", started.mode)
        assertNotNull(session(repo, DemoIds.STUDIO, started.id))

        assertTrue(repo.interrupt(DemoIds.STUDIO, started.id).isSuccess)
        assertEquals(SessionStatus.Idle, session(repo, DemoIds.STUDIO, started.id)?.session?.status)
        val items = repo.transcript(DemoIds.STUDIO, started.id).first { !it.loading }.items
        assertEquals(ItemKind.User, items.first().kind)
        assertTrue(items.any { it.kind == ItemKind.System && it.text == "Interrupted from Baton" })
        assertTrue(items.none { it.streaming == true })

        assertTrue(repo.setMode(DemoIds.STUDIO, started.id, "acceptEdits").isSuccess)
        assertTrue(repo.setModel(DemoIds.STUDIO, started.id, "sonnet-5.5").isSuccess)
        assertEquals(ErrorCodes.BAD_REQUEST, (repo.setMode(DemoIds.STUDIO, started.id, "yolo").exceptionOrNull() as BatonException).code)
        assertTrue(repo.rename(DemoIds.STUDIO, started.id, "Haptics toggle").isSuccess)
        session(repo, DemoIds.STUDIO, started.id)!!.session.let {
            assertEquals("acceptEdits", it.mode)
            assertEquals("sonnet-5.5", it.model)
            assertEquals("Haptics toggle", it.title)
        }

        assertTrue(repo.stop(DemoIds.STUDIO, started.id).isSuccess)
        session(repo, DemoIds.STUDIO, started.id)!!.session.let {
            assertEquals(SessionStatus.Ended, it.status)
            assertEquals(Control.History, it.control)
        }
    }

    @Test
    fun offlineComputersRefuseWork() = withRepo { repo ->
        val code = (repo.startSession(DemoIds.AIR, StartParams(Agent.Codex, "/Users/alex/code/pulse-watch", "hi")).exceptionOrNull() as BatonException).code
        assertEquals(ErrorCodes.TIMEOUT, code)
        assertEquals(ErrorCodes.TIMEOUT, (repo.projects(DemoIds.AIR).exceptionOrNull() as BatonException).code)
    }

    @Test
    fun projectsAndFolders() = withRepo { repo ->
        val projects = repo.projects(DemoIds.STUDIO).getOrThrow()
        assertTrue(projects.any { it.name == "baton" && it.sessionCount >= 2 })
        assertEquals(projects.sortedByDescending { it.lastUsed }, projects)
        val home = repo.listDir(DemoIds.STUDIO).getOrThrow()
        assertEquals("/Users/alex", home.path)
        assertEquals("/Users", home.parent)
        assertTrue(home.entries.any { it.name == "code" })
        val code = repo.listDir(DemoIds.STUDIO, "/Users/alex/code").getOrThrow()
        assertTrue(code.entries.first { it.name == "baton" }.isProject)
        assertEquals(ErrorCodes.NOT_FOUND, (repo.listDir(DemoIds.STUDIO, "/nope").exceptionOrNull() as BatonException).code)
    }

    @Test
    fun computerSettingsChange() = withRepo { repo ->
        val away = repo.setAwayMode(DemoIds.STUDIO, com.homycdev.baton.data.protocol.AwayMode.Off).getOrThrow()
        assertEquals(com.homycdev.baton.data.protocol.AwayMode.Off, away.awayMode)
        assertEquals(false, repo.machines.value.first { it.id == DemoIds.STUDIO }.info?.away)
        assertTrue(repo.setCodexSharedServer(DemoIds.STUDIO, true).getOrThrow().codexSharedServer)
        assertTrue(repo.setHooksInstalled(DemoIds.DEVBOX, true).getOrThrow().hooksInstalled)
        repo.renameMachine(DemoIds.DEVBOX, "Build box")
        assertTrue(repo.sessions.value.filter { it.machineId == DemoIds.DEVBOX }.all { it.machineName == "Build box" })
        repo.forgetMachine(DemoIds.AIR)
        assertTrue(repo.machines.value.none { it.id == DemoIds.AIR })
        assertTrue(repo.sessions.value.none { it.machineId == DemoIds.AIR })
    }

    @Test
    fun pairingIsOffInDemoMode() = withRepo { repo ->
        val link = PairingLink(1, "m_new", "New", "ABCD-1234", "a".repeat(64), 22866, listOf("10.0.0.9"))
        val error = repo.pair(link).exceptionOrNull() as BatonException
        assertEquals(ErrorCodes.UNSUPPORTED, error.code)
        assertTrue(error.message!!.contains("demo"))
        assertTrue(repo.probeFingerprint("10.0.0.9", 22866).isFailure)
        assertTrue(repo.pairManual("10.0.0.9", 22866, "ABCD-1234", "a".repeat(64)).isFailure)
    }

    @Test
    fun markSeenAndInboxRead() = withRepo { repo ->
        val unread = repo.sessions.value.first { it.unread }
        repo.markSeen(unread.machineId, unread.session.id)
        eventually { session(repo, unread.machineId, unread.session.id)?.takeIf { !it.unread } }
        repo.markInboxRead()
        val inbox = eventually { repo.inbox.value.takeIf { list -> list.all { it.read } } }
        assertTrue(inbox.isNotEmpty())
    }

    @Test
    fun inactiveRepositoryPausesTheStory() = withRepo(timeScale = 40.0, autoplay = true) { repo ->
        val haptics = repo.sessions.value.first { it.session.title == "Wire haptics into notifications" }
        val watch = launch(Dispatchers.Default) { repo.transcript(haptics.machineId, haptics.session.id).collect {} }
        delay(300)
        repo.setActive(false)
        delay(150) // let the step in flight finish
        val frozen = snapshot(repo, haptics)
        delay(600) // 24 s of story time
        assertEquals(frozen, snapshot(repo, haptics))
        repo.setActive(true)
        eventually { snapshot(repo, haptics).takeIf { it != frozen } }
        watch.cancel()
    }

    @Test
    fun cancellingTheScopeStopsTheSimulation() = runBlocking {
        val parent = CoroutineScope(SupervisorJob())
        val repo = DemoRepository(parent, timeScale = 40.0, autoplay = true)
        delay(300)
        parent.cancel()
        delay(150)
        val sessions = repo.sessions.value
        val approvals = repo.approvals.value
        delay(600)
        assertEquals(sessions, repo.sessions.value)
        assertEquals(approvals, repo.approvals.value)
    }

    @Test
    fun theWorldIsReproducible() {
        val a = useRepo(seed = 7) { repo -> repo.sessions.value.map { it.session.id to it.session.title } }
        val b = useRepo(seed = 7) { repo -> repo.sessions.value.map { it.session.id to it.session.title } }
        val c = useRepo(seed = 8) { repo -> repo.sessions.value.map { it.session.id to it.session.title } }
        assertEquals(a, b)
        assertNotEquals(a.map { it.first }, c.map { it.first })
        assertEquals(a.map { it.second }.toSet(), c.map { it.second }.toSet())
    }

    @Test
    fun theStoriesAskForEveryKindOfApproval() {
        val world = DemoWorld(System.currentTimeMillis(), DemoRepository.DEFAULT_SEED)
        val stories = DemoStories(kotlin.random.Random(1))
        val kinds = world.sessions.mapNotNull { it.pending?.kind }.toMutableSet()
        for (seed in world.sessions) {
            stories.continuation(seed.slot, seed.session).filterIsInstance<Beat.Ask>().forEach { kinds += it.spec.kind }
        }
        assertEquals(ApprovalKind.entries.toSet(), kinds)
    }


    @Test
    fun seededWorldShowsEffortUltracodeAndAFanOut() = withRepo { repo ->
        val sessions = repo.sessions.value
        assertTrue("every session carries its effort", sessions.all { it.session.effort != null })
        val agents = repo.machines.value.first { it.id == DemoIds.STUDIO }.info!!.agents
        assertEquals("high", agents.claude.defaultEffort)
        assertTrue(agents.claude.ultracode)
        assertEquals("medium", agents.codex.defaultEffort)
        assertFalse(agents.codex.ultracode)

        val managed = sessions.filter { it.session.control == Control.Managed }
        assertTrue(managed.filter { it.session.agent == Agent.Claude }.all { it.session.capabilities.setEffort && it.session.capabilities.ultracode })
        assertTrue(managed.filter { it.session.agent == Agent.Codex }.all { it.session.capabilities.setEffort && !it.session.capabilities.ultracode })
        assertTrue(sessions.filter { it.session.control != Control.Managed }.none { it.session.capabilities.setEffort || it.session.capabilities.ultracode })

        // A running Claude session in the middle of an Ultracode workflow, after a sub-agent mapped the code.
        val ultra = sessions.single { it.session.ultracode == true }
        assertEquals(Agent.Claude, ultra.session.agent)
        assertEquals(SessionStatus.Running, ultra.session.status)
        val items = repo.transcript(ultra.machineId, ultra.session.id).first { !it.loading }.items
        val workflow = items.single { it.tool?.kind == ToolKind.Workflow }.tool!!
        assertEquals(ToolStatus.Running, workflow.status)
        val orchestration = workflow.orchestration!!
        assertEquals(3, orchestration.phases.size)
        assertEquals(6, orchestration.agentsTotal)
        assertEquals(setOf(AgentRunStatus.Queued, AgentRunStatus.Running, AgentRunStatus.Done), orchestration.agents.map { it.status }.toSet())
        assertEquals(1, items.single { it.tool?.kind == ToolKind.Task }.tool!!.orchestration!!.agentsTotal)

        // A finished fan-out: three runs in their own worktrees, with different results.
        val group = sessions.fanOutGroups().single()
        assertEquals("Make product search faster", group.label)
        assertEquals(listOf(0, 1, 2), group.runs.map { it.session.group!!.index })
        assertEquals(listOf(SessionStatus.Idle, SessionStatus.Idle, SessionStatus.Error), group.runs.map { it.session.status })
        assertTrue(group.runs.all { it.session.capabilities.discardWorktree })
        assertEquals(3, group.runs.mapNotNull { it.session.worktree?.path }.toSet().size)
        assertTrue(group.runs.all { run -> run.session.worktree.let { it != null && run.session.cwd == it.path && run.session.gitBranch == it.branch } })
        val stats = group.runs.map { DiffStats.of(transcriptOf(repo, it)) }
        assertEquals("diff stats differ", 3, stats.toSet().size)
        val quickest = group.runs.filter { it.session.status == SessionStatus.Idle }.minBy { it.session.updatedAt - it.session.createdAt }
        assertEquals(Agent.Codex, quickest.session.agent)
        val storefront = repo.projects(DemoIds.STUDIO).getOrThrow().first { it.name == "storefront" }
        assertEquals("3 sessions in the folder and 3 runs in worktrees of it", 6, storefront.sessionCount)
    }

    @Test
    fun seededTranscriptsShowANudgeAndAQueuedMessage() = withRepo(timeScale = 100.0) { repo ->
        val all = repo.sessions.value.flatMap { transcriptOf(repo, it) }
        val nudge = all.single { it.via == MessageVia.Nudge }
        assertEquals(ItemKind.User, nudge.kind)
        assertEquals("Baton", nudge.from)
        assertEquals(ItemKind.User, all.single { it.via == MessageVia.Queued }.kind)
    }

    @Test
    fun messagesSentWhileBusyAreQueued() = withRepo { repo ->
        val busy = repo.sessions.value.first { it.session.title == "Wire haptics into notifications" }
        assertTrue(repo.send(busy.machineId, busy.session.id, "also cover the errors channel").isSuccess)
        assertEquals(MessageVia.Queued, transcriptOf(repo, busy).last { it.text == "also cover the errors channel" }.via)
        val idle = repo.sessions.value.first { it.session.title == "Release notes for 0.9" }
        assertTrue(repo.send(idle.machineId, idle.session.id, "what changed since 0.8?").isSuccess)
        assertNull(transcriptOf(repo, idle).last { it.text == "what changed since 0.8?" }.via)
    }

    @Test
    fun effortAndUltracodeChange() = withRepo { repo ->
        val release = repo.sessions.value.first { it.session.title == "Release notes for 0.9" }
        assertTrue(repo.setEffort(release.machineId, release.session.id, "max").isSuccess)
        assertTrue(repo.setUltracode(release.machineId, release.session.id, true).isSuccess)
        session(repo, release.machineId, release.session.id)!!.session.let {
            assertEquals("max", it.effort)
            assertEquals(true, it.ultracode)
        }
        val notes = transcriptOf(repo, release).filter { it.kind == ItemKind.System }.map { it.text.orEmpty() }
        assertTrue(notes.any { it.startsWith("Effort set to Max") })
        assertTrue(notes.any { it.startsWith("Ultracode on") })
        assertTrue(repo.setUltracode(release.machineId, release.session.id, false).isSuccess)
        assertEquals(false, session(repo, release.machineId, release.session.id)!!.session.ultracode)
        assertEquals(ErrorCodes.BAD_REQUEST, (repo.setEffort(release.machineId, release.session.id, "turbo").exceptionOrNull() as BatonException).code)

        val codex = repo.sessions.value.first { it.session.agent == Agent.Codex && it.session.control == Control.Managed && it.online }
        assertTrue(repo.setEffort(codex.machineId, codex.session.id, "xhigh").isSuccess)
        assertEquals("xhigh", session(repo, codex.machineId, codex.session.id)!!.session.effort)
        assertEquals(ErrorCodes.BAD_REQUEST, (repo.setEffort(codex.machineId, codex.session.id, "max").exceptionOrNull() as BatonException).code)
        assertEquals(ErrorCodes.UNSUPPORTED, (repo.setUltracode(codex.machineId, codex.session.id, true).exceptionOrNull() as BatonException).code)

        val observed = repo.sessions.value.first { it.session.control == Control.Observed }
        assertEquals(ErrorCodes.NOT_CONTROLLABLE, (repo.setEffort(observed.machineId, observed.session.id, "low").exceptionOrNull() as BatonException).code)
    }

    @Test
    fun newSessionsStartWithEffortAndUltracode() = withRepo { repo ->
        val claude = repo.startSession(DemoIds.STUDIO, StartParams(Agent.Claude, "/Users/alex/code/baton", "Tidy the README", effort = "low", ultracode = true)).getOrThrow()
        assertEquals("low", claude.effort)
        assertEquals(true, claude.ultracode)
        val codex = repo.startSession(DemoIds.STUDIO, StartParams(Agent.Codex, "/Users/alex/code/baton", "Tidy the README", ultracode = true)).getOrThrow()
        assertEquals("medium", codex.effort)
        assertNull("Codex has no Ultracode", codex.ultracode)
        val bad = repo.startSession(DemoIds.STUDIO, StartParams(Agent.Codex, "/Users/alex/code/baton", "Tidy the README", effort = "max"))
        assertEquals(ErrorCodes.BAD_REQUEST, (bad.exceptionOrNull() as BatonException).code)
    }

    @Test
    fun theSeededWorkflowPlaysToTheEnd() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val ultra = repo.sessions.value.single { it.session.ultracode == true }
        val progress = mutableSetOf<Int>()
        val items = eventually(timeoutMs = 20_000) {
            val now = transcriptOf(repo, ultra)
            val orchestration = now.single { it.tool?.kind == ToolKind.Workflow }.tool!!.orchestration!!
            progress += orchestration.agentsDone
            now.takeIf { orchestration.status == OrchestrationStatus.Completed }
        }
        assertTrue("saw the agents finish one by one: $progress", progress.size >= 3)
        val workflow = items.single { it.tool?.kind == ToolKind.Workflow }.tool!!
        assertEquals(ToolStatus.Ok, workflow.status)
        assertTrue(workflow.orchestration!!.agents.all { it.status == AgentRunStatus.Done && it.endedAt != null })
        eventually { session(repo, ultra.machineId, ultra.session.id)?.takeIf { it.session.status == SessionStatus.Idle } }
        eventually { repo.inbox.value.firstOrNull { it.notice.sessionId == ultra.session.id && it.notice.kind == NoticeKind.TurnComplete } }
        assertEquals(ItemKind.Assistant, transcriptOf(repo, ultra).last().kind)
    }

    @Test
    fun withUltracodeOnClaudeAnswersWithAWorkflow() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val release = repo.sessions.value.first { it.session.title == "Release notes for 0.9" }
        assertTrue(repo.setUltracode(release.machineId, release.session.id, true).isSuccess)
        assertTrue(repo.send(release.machineId, release.session.id, "Add a contributors section").isSuccess)
        val idle = eventually(timeoutMs = 20_000) {
            session(repo, release.machineId, release.session.id)?.takeIf { it.session.status == SessionStatus.Idle && it.session.updatedAt > release.session.updatedAt }
        }
        val orchestration = transcriptOf(repo, idle).last { it.tool?.kind == ToolKind.Workflow }.tool!!.orchestration!!
        assertEquals(OrchestrationStatus.Completed, orchestration.status)
        assertEquals(listOf("Explore", "Change", "Check"), orchestration.phases.map { it.title })
    }

    @Test
    fun aFanOutRunsEveryTargetItsOwnWay() = withRepo(timeScale = 100.0, autoplay = true) { repo ->
        val events = CopyOnWriteArrayList<RepoEvent>()
        val collector = launch(Dispatchers.Default) { repo.events.collect { events += it } }
        delay(50)
        val storefront = "/Users/alex/code/storefront"
        val targets = listOf(
            FanOutTarget(DemoIds.STUDIO, Agent.Claude, storefront, mode = "acceptEdits"),
            FanOutTarget(DemoIds.STUDIO, Agent.Codex, storefront),
            FanOutTarget(DemoIds.STUDIO, Agent.Claude, storefront, model = "sonnet-5.5", mode = "acceptEdits"),
            FanOutTarget(DemoIds.DEVBOX, Agent.Claude, "/home/alex/billing-svc", mode = "acceptEdits", effort = "xhigh"),
        )
        val result = repo.startFanOut("Add request logging\nLog method, path, status and duration.", targets, isolate = true).getOrThrow()
        assertEquals(4, result.started.size)
        val runs = result.runs.map { it.session!! }
        runs.forEachIndexed { i, s ->
            assertEquals(SessionGroup(result.groupId, "Add request logging", i, 4), s.group)
        }
        // The three storefront runs share a folder, so each gets a worktree; billing-svc is alone on devbox.
        assertTrue(runs.take(3).all { it.capabilities.discardWorktree && it.cwd.startsWith("/Users/alex/.baton/worktrees/storefront-") })
        assertEquals(3, runs.take(3).map { it.worktree!!.branch }.toSet().size)
        assertTrue(runs.take(3).all { it.worktree!!.repoPath == storefront && it.projectName == "storefront" })
        assertNull(runs[3].worktree)
        assertEquals("xhigh", runs[3].effort)

        val finished = eventually(timeoutMs = 25_000) {
            result.runs.map { session(repo, it.target.machineId, it.session!!.id) }
                .takeIf { list -> list.all { it != null && (it.session.status == SessionStatus.Idle || it.session.status == SessionStatus.Error) } }
                ?.filterNotNull()
        }
        // Outcomes by position: thorough, quick, fails, steady.
        assertEquals(listOf(SessionStatus.Idle, SessionStatus.Idle, SessionStatus.Error, SessionStatus.Idle), finished.map { it.session.status })
        val quick = finished[1]
        assertEquals(quick, finished.filter { it.session.status == SessionStatus.Idle }.minBy { it.session.updatedAt })
        val stats = finished.map { DiffStats.of(transcriptOf(repo, it)) }
        assertEquals("diff stats differ: $stats", 4, stats.toSet().size)
        assertTrue(transcriptOf(repo, finished[2]).last().kind == ItemKind.Error)
        for (run in finished) {
            val notice = eventually { repo.inbox.value.firstOrNull { it.notice.sessionId == run.session.id && it.notice.kind != NoticeKind.SessionStarted } }
            assertEquals(if (run.session.status == SessionStatus.Error) NoticeKind.Error else NoticeKind.TurnComplete, notice.notice.kind)
        }
        assertTrue(events.count { it is RepoEvent.NoticeReceived && it.notice.sessionId in runs.map { r -> r.id } } >= 4)
        assertEquals(4, repo.sessions.value.fanOutGroups().first { it.id == result.groupId }.runs.size)
        collector.cancel()
    }

    @Test
    fun runsOutsideAGitRepositoryCannotGetWorktrees() = withRepo { repo ->
        val targets = List(2) { FanOutTarget(DemoIds.STUDIO, Agent.Claude, "/Users/alex/notes") }
        val isolated = repo.startFanOut("Summarize the meeting notes", targets, isolate = true).getOrThrow()
        assertTrue(isolated.started.isEmpty())
        assertTrue(isolated.runs.all { it.error.orEmpty().startsWith("notes isn't a git repository") })
        val sideBySide = repo.startFanOut("Summarize the meeting notes", targets, isolate = false).getOrThrow()
        assertEquals(2, sideBySide.started.size)
        assertTrue(sideBySide.started.all { it.session!!.worktree == null })
    }

    @Test
    fun discardingAWorktreeEndsTheRun() = withRepo { repo ->
        val runs = repo.sessions.value.fanOutGroups().single().runs
        // Stopping a run keeps its worktree until it is discarded.
        val stopped = runs[1]
        assertTrue(repo.stop(stopped.machineId, stopped.session.id).isSuccess)
        session(repo, stopped.machineId, stopped.session.id)!!.session.let {
            assertEquals(Control.History, it.control)
            assertTrue(it.capabilities.discardWorktree)
            assertNotNull(it.worktree)
        }
        val run = runs[2]
        val branch = run.session.worktree!!.branch
        assertTrue(repo.discardWorktree(run.machineId, run.session.id, deleteBranch = true).isSuccess)
        session(repo, run.machineId, run.session.id)!!.session.let {
            assertNull(it.worktree)
            assertFalse(it.capabilities.discardWorktree)
            assertFalse(it.capabilities.takeover)
            assertEquals(SessionStatus.Ended, it.status)
        }
        assertEquals("Worktree removed and branch $branch deleted", transcriptOf(repo, run).last().text)
        assertEquals(ErrorCodes.BAD_REQUEST, (repo.discardWorktree(run.machineId, run.session.id, deleteBranch = false).exceptionOrNull() as BatonException).code)
        val plain = repo.sessions.value.first { it.session.worktree == null && it.online && it.session.control == Control.Managed }
        assertEquals(ErrorCodes.BAD_REQUEST, (repo.discardWorktree(plain.machineId, plain.session.id, deleteBranch = false).exceptionOrNull() as BatonException).code)
    }

    @Test
    fun renamingAComputer() = withRepo { repo ->
        assertTrue(repo.renameMachine(DemoIds.STUDIO, "  Studio\nMax ").isSuccess)
        repo.machines.value.first { it.id == DemoIds.STUDIO }.let {
            assertEquals("Studio Max", it.displayName)
            assertEquals("Studio Max", it.info!!.name)
            assertFalse(it.nameSyncPending)
        }
        assertTrue(repo.sessions.value.filter { it.machineId == DemoIds.STUDIO }.all { it.machineName == "Studio Max" })
        assertTrue(repo.renameMachine(DemoIds.STUDIO, "").isSuccess)
        assertEquals("alex-studio", repo.machines.value.first { it.id == DemoIds.STUDIO }.displayName)

        // Offline: kept on this phone and sent when the computer is back.
        val offline = repo.renameMachine(DemoIds.AIR, "Old Air").exceptionOrNull() as BatonException
        assertEquals(BatonException.SAVED_ON_PHONE, offline.code)
        assertEquals(MachineNames.SAVED_ON_PHONE_MESSAGE, offline.message)
        repo.machines.value.first { it.id == DemoIds.AIR }.let {
            assertEquals("Old Air", it.displayName)
            assertTrue(it.nameSyncPending)
            assertEquals("Air", it.info!!.name)
        }
        assertTrue(repo.inbox.value.filter { it.machineId == DemoIds.AIR }.all { it.machineName == "Old Air" })
        assertEquals(ErrorCodes.NOT_FOUND, (repo.renameMachine("m_missing", "x").exceptionOrNull() as BatonException).code)
    }

    @Test
    fun projectsCarryWorkspaceTrust() = withRepo { repo ->
        val projects = repo.projects(DemoIds.STUDIO).getOrThrow()
        assertEquals(listOf("dotfiles"), projects.filter { it.trusted == false }.map { it.name })
        assertTrue(projects.all { it.trusted != null })
        val code = repo.listDir(DemoIds.STUDIO, "/Users/alex/code").getOrThrow()
        assertEquals(false, code.entries.first { it.name == "dotfiles" }.trusted)
        assertEquals(true, code.entries.first { it.name == "baton" }.trusted)
        assertNull(code.entries.first { it.name == "experiments" }.trusted)

        val untrusted = repo.startSession(DemoIds.STUDIO, StartParams(Agent.Claude, "/Users/alex/code/dotfiles", "Add my zsh aliases")).getOrThrow()
        val notice = repo.inbox.value.first { it.notice.sessionId == untrusted.id && it.notice.kind == NoticeKind.Info }.notice
        assertEquals("Folder settings not loaded · dotfiles", notice.title)
        val trusted = repo.startSession(DemoIds.STUDIO, StartParams(Agent.Claude, "/Users/alex/code/baton", "Add a changelog entry")).getOrThrow()
        assertTrue(repo.inbox.value.none { it.notice.sessionId == trusted.id && it.notice.kind == NoticeKind.Info })
    }

    // ------------------------------------------------------------------------------- helpers

    /** Runs a test against a fresh repository. Returns Unit so JUnit accepts the test method. */
    private fun withRepo(
        seed: Long = DemoRepository.DEFAULT_SEED,
        timeScale: Double = 1.0,
        autoplay: Boolean = false,
        block: suspend CoroutineScope.(DemoRepository) -> Unit,
    ) {
        useRepo(seed, timeScale, autoplay, block)
    }

    private fun <T> useRepo(
        seed: Long = DemoRepository.DEFAULT_SEED,
        timeScale: Double = 1.0,
        autoplay: Boolean = false,
        block: suspend CoroutineScope.(DemoRepository) -> T,
    ): T = runBlocking {
        val parent = CoroutineScope(SupervisorJob())
        try {
            withTimeout(30_000) { block(DemoRepository(parent, seed, timeScale, autoplay)) }
        } finally {
            parent.cancel()
        }
    }

    private suspend fun <T : Any> eventually(timeoutMs: Long = 15_000, check: suspend () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            check()?.let { return it }
            if (System.currentTimeMillis() > deadline) throw AssertionError("Condition not met within $timeoutMs ms")
            delay(15)
        }
    }

    private fun session(repo: DemoRepository, machineId: String, sessionId: String): SessionEntry? =
        repo.sessions.value.firstOrNull { it.machineId == machineId && it.session.id == sessionId }

    private suspend fun transcriptOf(repo: DemoRepository, entry: SessionEntry): List<TranscriptItem> =
        repo.transcript(entry.machineId, entry.session.id).first { !it.loading }.items

    private suspend fun snapshot(repo: DemoRepository, entry: SessionEntry): Any =
        Triple(
            repo.sessions.value.map { it.session },
            repo.approvals.value,
            repo.transcript(entry.machineId, entry.session.id).first { !it.loading }.items,
        )
}
