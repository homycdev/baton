package com.homycdev.baton.ui.screens.home

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionCapabilities
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.repo.SessionEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeModelTest {

    private val now = 10L * 24 * 60 * 60 * 1000

    private fun machine(id: String, name: String = id, link: LinkState = LinkState.Online, latency: Long? = null, lastSeen: Long? = null) =
        MachineState(
            machine = PairedMachine(
                id = id,
                name = name,
                hosts = listOf("10.0.0.2"),
                port = 7766,
                fingerprint = "00",
                token = "t",
                deviceId = "d",
                pairedAt = 0,
            ),
            link = link,
            latencyMs = latency,
            lastSeen = lastSeen,
        )

    private fun session(
        id: String,
        machineId: String = "m1",
        status: SessionStatus = SessionStatus.Idle,
        agent: Agent = Agent.Claude,
        updatedAt: Long = now - 60_000,
        control: Control = Control.Observed,
        online: Boolean = true,
        unread: Boolean = false,
        caps: SessionCapabilities = SessionCapabilities(),
        resume: String? = null,
    ) = SessionEntry(
        machineId = machineId,
        machineName = machineId.uppercase(),
        session = Session(
            id = id,
            agent = agent,
            title = "Session $id",
            status = status,
            control = control,
            updatedAt = updatedAt,
            capabilities = caps,
            resumeCommand = resume,
        ),
        online = online,
        unread = unread,
    )

    private fun approval(
        id: String,
        sessionId: String,
        kind: ApprovalKind = ApprovalKind.Command,
        risk: Risk = Risk.Medium,
        createdAt: Long = 0,
        machineId: String = "m1",
        agent: Agent = Agent.Claude,
    ) = ApprovalEntry(
        machineId = machineId,
        machineName = machineId.uppercase(),
        approval = Approval(id = id, sessionId = sessionId, kind = kind, risk = risk, createdAt = createdAt, agent = agent),
        session = null,
    )

    @Test
    fun approvalsSortPermissionKindsFirstThenRiskThenAge() {
        val approvals = listOf(
            approval("q", "s1", kind = ApprovalKind.Question, risk = Risk.High, createdAt = 0),
            approval("cmdMedium", "s2", risk = Risk.Medium, createdAt = 2),
            approval("cmdHigh", "s3", risk = Risk.High, createdAt = 3),
            approval("edit", "s4", kind = ApprovalKind.Edit, risk = Risk.Medium, createdAt = 1),
        )
        val model = buildHomeModel(listOf(machine("m1")), emptyList(), approvals, now)
        assertEquals(listOf("cmdHigh", "edit", "cmdMedium", "q"), model.approvals.map { it.approval.id })
    }

    @Test
    fun waitingSessionsWithoutApprovalNeedInputAndLeaveTheirSection() {
        val sessions = listOf(
            session("withApproval", status = SessionStatus.Waiting),
            session("waitingLong", status = SessionStatus.Waiting, updatedAt = now - 600_000),
            session("waitingShort", status = SessionStatus.Waiting, updatedAt = now - 10_000),
            session("idle"),
        )
        val model = buildHomeModel(
            listOf(machine("m1")),
            sessions,
            listOf(approval("a1", "withApproval")),
            now,
        )
        assertEquals(listOf("waitingLong", "waitingShort"), model.waiting.map { it.session.id })
        val computer = model.computers.single()
        assertEquals(4, computer.total)
        assertEquals(3, computer.needsYou)
        assertEquals(3, model.needsYou)
        // The dropdown lists every chat of the computer, waiting ones first.
        assertEquals(listOf("waitingShort", "withApproval", "waitingLong", "idle"), computer.recent.map { it.session.id })
    }

    @Test
    fun unreadListsFailuresFirstAndSkipsActiveSessions() {
        val sessions = listOf(
            session("doneOld", unread = true, updatedAt = now - 500_000),
            session("doneNew", unread = true, updatedAt = now - 5_000),
            session("failed", status = SessionStatus.Error, unread = true, updatedAt = now - 900_000),
            session("runningUnread", status = SessionStatus.Running, unread = true),
            session("offlineUnread", machineId = "m2", unread = true, online = false),
        )
        val model = buildHomeModel(listOf(machine("m1"), machine("m2", link = LinkState.Offline)), sessions, emptyList(), now)
        assertEquals(listOf("failed", "doneNew", "doneOld"), model.unread.map { it.session.id })
        val m1 = model.computers.first { it.machine.id == "m1" }
        assertEquals("runningUnread", m1.recent.first().session.id)
        // Finished and failed turns are new results, not "need you".
        assertEquals(0, m1.needsYou)
        assertEquals(3, m1.fresh)
        assertEquals(0, model.needsYou)
        assertEquals(3, model.fresh)
        assertEquals(1, m1.working)
        val m2 = model.computers.first { it.machine.id == "m2" }
        assertEquals(listOf("offlineUnread"), m2.recent.map { it.session.id })
        assertEquals(0, m2.needsYou)
    }

    @Test
    fun machinesSortOnlineFirstThenByName() {
        val machines = listOf(
            machine("a", name = "Zeta", link = LinkState.Offline),
            machine("b", name = "beta"),
            machine("c", name = "Alpha"),
            machine("d", name = "Gamma", link = LinkState.Connecting),
            machine("e", name = "Delta", link = LinkState.Unauthorized),
        )
        val model = buildHomeModel(machines, emptyList(), emptyList(), now)
        assertEquals(listOf("Alpha", "beta", "Gamma", "Delta", "Zeta"), model.computers.map { it.machine.displayName })
        assertEquals(2, model.onlineMachines)
        assertEquals(1, model.connectingMachines)
        assertEquals(2, model.offlineMachines)
    }

    @Test
    fun recentChatsPutLiveWorkFirstThenRecencyAndStopAtFive() {
        val sessions = listOf(
            session("old", status = SessionStatus.Ended, control = Control.History, updatedAt = now - 3 * 86_400_000L),
            session("idleNew", updatedAt = now - 10_000),
            session("idleOlder", updatedAt = now - 20_000),
            session("runningQuiet", status = SessionStatus.Running, updatedAt = now - 7_200_000),
            session("waiting", status = SessionStatus.Waiting, updatedAt = now - 600_000),
            session("idle3", updatedAt = now - 30_000),
            session("idle4", updatedAt = now - 40_000),
        )
        val computer = buildHomeModel(listOf(machine("m1")), sessions, emptyList(), now).computers.single()
        assertEquals(
            listOf("waiting", "runningQuiet", "idleNew", "idleOlder", "idle3"),
            computer.recent.map { it.session.id },
        )
        assertEquals(RecentChatsLimit, computer.recent.size)
        assertEquals(7, computer.total)
        assertEquals(now - 10_000, computer.lastActivity)
        assertEquals(listOf(Agent.Claude), computer.agentsInUse)
    }

    @Test
    fun offlineComputersOrderChatsByRecencyAlone() {
        val sessions = listOf(
            session("staleRunning", machineId = "m2", status = SessionStatus.Running, updatedAt = now - 9_000_000, online = false),
            session("newer", machineId = "m2", updatedAt = now - 60_000, online = false),
        )
        val computer = buildHomeModel(listOf(machine("m2", link = LinkState.Offline)), sessions, emptyList(), now)
            .computers.single()
        assertEquals(listOf("newer", "staleRunning"), computer.recent.map { it.session.id })
        assertFalse(computer.defaultExpanded)
        assertEquals(0, computer.working)
    }

    @Test
    fun cardsOpenByThemselvesOnlyWhileSomethingRunsOrWaits() {
        val busy = buildHomeModel(
            listOf(machine("m1"), machine("m2"), machine("m3")),
            listOf(
                session("r", machineId = "m1", status = SessionStatus.Running),
                session("w", machineId = "m2", status = SessionStatus.Waiting, agent = Agent.Codex),
                session("i", machineId = "m3"),
            ),
            emptyList(),
            now,
        )
        val byId = busy.computers.associateBy { it.id }
        assertTrue(byId.getValue("m1").defaultExpanded)
        assertTrue(byId.getValue("m2").defaultExpanded)
        assertFalse(byId.getValue("m3").defaultExpanded)
        assertEquals(listOf(Agent.Codex), byId.getValue("m2").agentsInUse)
        val empty = buildHomeModel(listOf(machine("m1")), emptyList(), emptyList(), now).computers.single()
        assertFalse(empty.defaultExpanded)
        assertEquals(null, empty.lastActivity)
        assertTrue(empty.recent.isEmpty())
    }

    @Test
    fun computerActivityLine() {
        val model = buildHomeModel(
            listOf(machine("m1"), machine("m2"), machine("m3", link = LinkState.Offline)),
            listOf(
                session("r", machineId = "m1", status = SessionStatus.Running),
                session("w", machineId = "m1", status = SessionStatus.Waiting),
                session("i", machineId = "m2"),
                session("j", machineId = "m2"),
                session("off", machineId = "m3", status = SessionStatus.Running, online = false),
            ),
            emptyList(),
            now,
        )
        val byId = model.computers.associateBy { it.id }
        assertEquals("1 working · 1 needs you", computerActivity(byId.getValue("m1"), "now"))
        assertEquals("2 chats · last active 3m", computerActivity(byId.getValue("m2"), "3m"))
        assertEquals("1 chat · active now", computerActivity(byId.getValue("m3"), "now"))
        val empty = buildHomeModel(listOf(machine("m4")), emptyList(), emptyList(), now).computers.single()
        assertEquals("No chats yet", computerActivity(empty, null))
    }

    @Test
    fun allChatsRowNamesTheComputer() {
        val few = buildHomeModel(listOf(machine("m1", name = "Studio")), listOf(session("a")), emptyList(), now)
        assertEquals("Open Studio", allChatsLabel(few.computers.single()))
        val many = buildHomeModel(
            listOf(machine("m1", name = "Studio")),
            (1..7).map { session("s$it", updatedAt = now - it * 60_000L) },
            emptyList(),
            now,
        )
        assertEquals("All 7 chats on Studio", allChatsLabel(many.computers.single()))
    }

    @Test
    fun triageMapping() {
        val approvals = listOf(
            approval("perm", "needsApproval"),
            approval("plan", "planned", kind = ApprovalKind.Plan),
        )
        assertEquals(Triage.NeedsApproval, triageOf(session("needsApproval", status = SessionStatus.Waiting), approvals))
        assertEquals(Triage.NeedsInput, triageOf(session("planned", status = SessionStatus.Waiting), approvals))
        assertEquals(Triage.NeedsInput, triageOf(session("waiting", status = SessionStatus.Waiting), approvals))
        assertEquals(Triage.Failed, triageOf(session("failed", status = SessionStatus.Error, unread = true), approvals))
        assertEquals(Triage.DoneUnread, triageOf(session("done", unread = true), approvals))
        assertEquals(Triage.Running, triageOf(session("running", status = SessionStatus.Running), approvals))
        assertEquals(Triage.Idle, triageOf(session("idle"), approvals))
        assertEquals(Triage.Ended, triageOf(session("ended", status = SessionStatus.Ended), approvals))
        assertEquals(Triage.Offline, triageOf(session("off", status = SessionStatus.Running, online = false), approvals))
    }

    @Test
    fun viewOnlyMeansObservedWithoutNudge() {
        assertTrue(session("a", control = Control.Observed).viewOnly)
        assertFalse(session("b", control = Control.Observed, caps = SessionCapabilities(nudge = true)).viewOnly)
        assertFalse(session("c", control = Control.Managed).viewOnly)
    }

    @Test
    fun subtitleSummarisesTheFleet() {
        assertEquals("No computers yet", homeSubtitle(HomeModel.Empty))
        val busy = buildHomeModel(
            listOf(machine("m1"), machine("m2", link = LinkState.Offline)),
            listOf(session("r", status = SessionStatus.Running), session("w", status = SessionStatus.Waiting)),
            emptyList(),
            now,
        )
        assertEquals("1 working · 1 needs you · 1 offline", homeSubtitle(busy))
        val quiet = buildHomeModel(listOf(machine("m1")), listOf(session("i")), emptyList(), now)
        assertEquals("All quiet", homeSubtitle(quiet))
        val offline = buildHomeModel(listOf(machine("m1", link = LinkState.Offline)), emptyList(), emptyList(), now)
        assertEquals("Your computer is offline", homeSubtitle(offline))
        val connecting = buildHomeModel(listOf(machine("m1", link = LinkState.Connecting)), emptyList(), emptyList(), now)
        assertEquals("Connecting…", homeSubtitle(connecting))
    }

    @Test
    fun prettyModelShortensClaudeIds() {
        assertEquals("opus-4.5", prettyModel("claude-opus-4-5-20251101"))
        assertEquals("sonnet-4.5", prettyModel("claude-sonnet-4-5"))
        assertEquals("gpt-5-codex", prettyModel("gpt-5-codex"))
        assertEquals(null, prettyModel(" "))
    }

    @Test
    fun commandHeuristic() {
        assertTrue(looksLikeCommand("npm test"))
        assertTrue(looksLikeCommand("./gradlew :app:test"))
        assertTrue(looksLikeCommand("NODE_ENV=test node index.js"))
        assertTrue(looksLikeCommand("$ make"))
        assertFalse(looksLikeCommand("Reading the auth middleware"))
        assertFalse(looksLikeCommand(null))
    }

    @Test
    fun quickActionsFollowCapabilities() {
        val full = SessionCapabilities(interrupt = true, takeover = true, rename = true)
        assertEquals(
            listOf(SessionQuickAction.Open, SessionQuickAction.Interrupt, SessionQuickAction.TakeOver, SessionQuickAction.CopyResume, SessionQuickAction.Rename),
            quickActionsFor(session("s", status = SessionStatus.Running, caps = full, resume = "claude --resume abc")),
        )
        // Offline: only what works without the computer.
        assertEquals(
            listOf(SessionQuickAction.Open, SessionQuickAction.CopyResume),
            quickActionsFor(session("s", status = SessionStatus.Running, caps = full, resume = "claude --resume abc", online = false)),
        )
        // Already managed by Baton: no take over; idle: no interrupt.
        assertEquals(
            listOf(SessionQuickAction.Open, SessionQuickAction.Rename),
            quickActionsFor(session("s", control = Control.Managed, caps = full)),
        )
    }

    @Test
    fun linkLabels() {
        assertEquals("Online · 24 ms", linkLabel(machine("m", latency = 24), now))
        assertEquals("Not paired anymore", linkLabel(machine("m", link = LinkState.Unauthorized), now))
        assertTrue(linkLabel(machine("m", link = LinkState.Offline, lastSeen = now - 60_000), now).startsWith("Offline since "))
        assertEquals("Offline", linkLabel(machine("m", link = LinkState.Offline), now))
    }

    @Test
    fun plainPreviewStripsMarkdownButKeepsIdentifiers() {
        assertEquals(
            "Start with the sample task. It shows what the tool adds",
            plainPreview("Start with the **sample task**. It shows what the tool adds"),
        )
        assertEquals("Run npm test in bridge", plainPreview("Run `npm test` in [bridge](https://x/y)"))
        assertEquals("Fixed snake_case_name and *.kt globs", plainPreview("Fixed snake_case_name and *.kt globs"))
        assertEquals("Plan done keep", plainPreview("## Plan\n- *done*\n- ~~keep~~"))
    }

    @Test
    fun aFanOutWaitingForAChoiceStandsInForItsFinishedRuns() {
        val sessions = listOf(
            session("run1", status = SessionStatus.Idle, unread = true),
            session("run2", status = SessionStatus.Idle, unread = true),
            session("solo", status = SessionStatus.Idle, unread = true),
        )
        val plain = buildHomeModel(listOf(machine("m1")), sessions, emptyList(), now)
        assertEquals(3, plain.unread.size)
        assertEquals(0, plain.needsYou)
        assertEquals(3, plain.fresh)
        val model = buildHomeModel(
            listOf(machine("m1")),
            sessions,
            emptyList(),
            now,
            fanOutsAwaiting = 1,
            fanOutSessionKeys = setOf("m1/run1", "m1/run2"),
        )
        // One card for the fan-out instead of two "done" cards.
        assertEquals(listOf("solo"), model.unread.map { it.session.id })
        assertEquals(2, model.fresh)
        assertFalse("nothing to answer", model.hasNeedsYou)
        assertEquals("2 new", homeSubtitle(model))
    }

    @Test
    fun needYouMeansTheSameNumberAsTheBadgeTheShadeAndTheTile() {
        val machines = listOf(machine("m1"), machine("m2"))
        val sessions = listOf(
            session("asks", status = SessionStatus.Waiting),
            session("terminal", machineId = "m2", status = SessionStatus.Waiting),
            session("done", unread = true),
            session("failed", machineId = "m2", status = SessionStatus.Error, unread = true),
            session("working", status = SessionStatus.Running),
        )
        val approvals = listOf(approval("a1", "asks"))
        val model = buildHomeModel(machines, sessions, approvals, now, fanOutsAwaiting = 1)
        val shade = com.homycdev.baton.system.StatusSummary.snapshot(machines, sessions, approvals)
        assertEquals(2, model.needsYou)
        assertEquals(shade.needsYou, model.needsYou)
        assertEquals(3, model.fresh)
        assertEquals("1 working · 2 need you · 3 new", homeSubtitle(model))
        // Per computer: the same rule.
        val byId = model.computers.associateBy { it.id }
        assertEquals(1, byId.getValue("m1").needsYou)
        assertEquals(1, byId.getValue("m1").fresh)
        assertEquals("1 working · 1 needs you · 1 new", computerActivity(byId.getValue("m1"), "now"))
        assertEquals("1 needs you · 1 new", computerActivity(byId.getValue("m2"), "now"))
    }

    @Test
    fun needsYouShowsTheMostUrgentRequestsAsCardsAndCapsTheRest() {
        val sessions = (1..4).map { session("s$it", status = SessionStatus.Waiting) } +
            listOf(session("term1", status = SessionStatus.Waiting), session("term2", status = SessionStatus.Waiting))
        val approvals = (1..4).map { approval("a$it", "s$it", createdAt = now - 10_000L * it) }
        val model = buildHomeModel(listOf(machine("m1")), sessions, approvals, now)
        assertEquals(6, model.needsYou)

        val (shown, hidden) = needsYouItems(model, showAll = false)
        assertEquals(HomeSectionPreview, shown.size)
        assertEquals(3, hidden)
        val requests = shown.filterIsInstance<NeedsItem.Request>()
        assertEquals(listOf(true, true, false), requests.map { it.full })
        assertEquals("Show all · 3 more", showAllLabel(hidden))

        val (all, none) = needsYouItems(model, showAll = true)
        assertEquals(6, all.size)
        assertEquals(0, none)
        // Only the first two requests are full cards; the sessions waiting elsewhere come last.
        assertEquals(2, all.count { it is NeedsItem.Request && it.full })
        assertEquals(listOf("term1", "term2").toSet(), all.filterIsInstance<NeedsItem.Waiting>().map { it.entry.session.id }.toSet())
        assertEquals("Show fewer", showAllLabel(0))
        assertEquals(all.size, all.map { it.key }.toSet().size)
    }

    @Test
    fun takingOverASessionThatRunsElsewhereAsksFirst() {
        val caps = SessionCapabilities(takeover = true)
        val terminal = session("t", control = Control.Observed, caps = caps)
        val history = session("h", control = Control.History, caps = caps)
        assertTrue(SessionQuickAction.TakeOver in quickActionsFor(terminal))
        // Like the session screen: a live terminal session may fork a copy in the same folder, so the card warns.
        assertTrue(takeoverNeedsConfirmation(terminal))
        // History resumes at once.
        assertTrue(SessionQuickAction.TakeOver in quickActionsFor(history))
        assertFalse(takeoverNeedsConfirmation(history))
    }

    @Test
    fun recentChatsKeepTheirPlacesWhileShown() {
        val a = session("a", updatedAt = now - 1_000)
        val b = session("b", updatedAt = now - 2_000)
        val c = session("c", updatedAt = now - 3_000)
        val first = stableRecentChats(emptyList(), listOf(a, b, c))
        assertEquals(listOf("a", "b", "c"), first.map { it.session.id })
        // "c" starts working and jumps to the top of the live order: on screen, the rows stay where they are.
        val live = listOf(c.copy(session = c.session.copy(status = SessionStatus.Running)), a, b)
        val shown = stableRecentChats(first.map { it.key }, live)
        assertEquals(listOf("a", "b", "c"), shown.map { it.session.id })
        assertEquals(SessionStatus.Running, shown.last().session.status)
        // A chat new to the list joins at the end; one that left it goes.
        val d = session("d", status = SessionStatus.Running)
        val next = stableRecentChats(shown.map { it.key }, listOf(d, c, a))
        assertEquals(listOf("a", "c", "d"), next.map { it.session.id })
    }

    @Test
    fun fanOutRunsOfferComparingTheirRuns() {
        val plain = session("s", status = SessionStatus.Idle)
        assertFalse(SessionQuickAction.Compare in quickActionsFor(plain))
        val run = plain.copy(session = plain.session.copy(group = com.homycdev.baton.data.protocol.SessionGroup("g1", "Task", 1, 3)))
        assertEquals(listOf(SessionQuickAction.Open, SessionQuickAction.Compare), quickActionsFor(run))
        assertEquals("Compare fan-out runs", SessionQuickAction.Compare.label())
    }
}
