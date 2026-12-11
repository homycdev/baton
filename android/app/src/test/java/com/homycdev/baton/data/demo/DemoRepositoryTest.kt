package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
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
                listOf(ToolKind.Shell, ToolKind.Edit, ToolKind.Write, ToolKind.Read, ToolKind.Search, ToolKind.Web, ToolKind.Task, ToolKind.Todo, ToolKind.Mcp, ToolKind.Plan),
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
        assertTrue(done.unread)
        assertTrue(repo.inbox.value.any { it.notice.sessionId == edit.approval.sessionId && it.notice.kind == NoticeKind.TurnComplete })
        assertTrue(events.any { it is RepoEvent.NoticeReceived && it.notice.sessionId == edit.approval.sessionId })
        val transcript = repo.transcript(edit.machineId, edit.approval.sessionId).first { !it.loading }
        assertTrue(transcript.items.none { it.tool?.status == com.homycdev.baton.data.protocol.ToolStatus.Pending })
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
        assertTrue(items.any { it.tool?.status == com.homycdev.baton.data.protocol.ToolStatus.Denied && it.tool?.output?.contains("not on staging") == true })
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
        assertTrue(transcript.items.any { it.tool?.kind == ToolKind.Shell && it.tool?.status == com.homycdev.baton.data.protocol.ToolStatus.Ok })
        eventually { session(repo, release.machineId, release.session.id)?.takeIf { it.session.status == SessionStatus.Idle } }

        val blank = repo.send(release.machineId, release.session.id, "   ")
        assertEquals(ErrorCodes.BAD_REQUEST, (blank.exceptionOrNull() as BatonException).code)
    }

    @Test
    fun nudgesAndViewOnlySessions() = withRepo { repo ->
        val observed = repo.sessions.value.first { it.session.control == Control.Observed && it.session.capabilities.nudge }
        assertTrue(repo.send(observed.machineId, observed.session.id, "use British spelling").isSuccess)
        val items = repo.transcript(observed.machineId, observed.session.id).first { !it.loading }.items
        assertTrue(items.any { it.kind == ItemKind.System && it.text == "Note from Baton: use British spelling" })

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

    private suspend fun snapshot(repo: DemoRepository, entry: SessionEntry): Any =
        Triple(
            repo.sessions.value.map { it.session },
            repo.approvals.value,
            repo.transcript(entry.machineId, entry.session.id).first { !it.loading }.items,
        )
}
