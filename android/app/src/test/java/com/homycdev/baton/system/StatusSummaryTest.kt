package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionProgress
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.repo.SessionEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusSummaryTest {

    private val studio = machine("m1", "Studio")
    private val devbox = machine("m2", "devbox")

    @Test
    fun quietWhenNothingRuns() {
        val idle = session("s1", SessionStatus.Idle)
        val p = present(listOf(studio, devbox), listOf(entry(studio, idle)))
        assertEquals("All quiet", p.title)
        assertEquals("Connected to Studio and devbox", p.text)
        assertNull(p.chip)
        assertFalse(p.active)
        val tile = tile(listOf(studio, devbox), listOf(entry(studio, idle)))
        assertEquals("All quiet", tile.subtitle)
        assertFalse(tile.active)
        assertEquals(TileTarget.Inbox, tile.target)
    }

    @Test
    fun aSingleRequestIsAQuietStatusNotALiveUpdate() {
        val waiting = session("s1", SessionStatus.Waiting)
        val approvals = listOf(approval(studio, waiting, ApprovalKind.Command))
        val p = present(listOf(studio), listOf(entry(studio, waiting)), approvals)
        assertNull("approvals never get a status-bar chip", p.chip)
        assertFalse("approvals are never promoted", p.active)
        assertFalse(StatusSummary.shouldPromote(p, liveUpdates = true, unpinned = null))
        assertEquals("Claude needs you", p.title)
        assertEquals("An agent needs you", p.publicTitle)
        assertEquals("baton · npm test", p.text)
        assertEquals(SessionRef("m1", "s1"), p.focus)
        val tile = tile(listOf(studio), listOf(entry(studio, waiting)), approvals)
        assertTrue(tile.active)
        assertEquals("1 needs you", tile.subtitle)
        assertEquals(TileTarget.Session, tile.target)
        assertEquals(SessionRef("m1", "s1"), tile.session)
    }

    @Test
    fun questionsAndPlansAreNeverPromotedEither() {
        val waiting = session("s1", SessionStatus.Waiting)
        for (kind in listOf(ApprovalKind.Question, ApprovalKind.Plan, ApprovalKind.Permissions)) {
            val p = present(listOf(studio), listOf(entry(studio, waiting)), listOf(approval(studio, waiting, kind)))
            assertNull(p.chip)
            assertFalse(p.active)
        }
    }

    @Test
    fun severalRequestsAreCountedOneByOneEverywhere() {
        val a = session("s1", SessionStatus.Waiting)
        val b = session("s2", SessionStatus.Waiting, agent = Agent.Codex)
        val approvals = listOf(
            approval(studio, a, id = "a1", createdAt = 1),
            approval(studio, a, id = "a2", createdAt = 2),
            approval(devbox, b, id = "a3", createdAt = 3),
        )
        val sessions = listOf(entry(studio, a), entry(devbox, b))
        val snapshot = StatusSummary.snapshot(listOf(studio, devbox), sessions, approvals)
        val p = StatusSummary.presentation(snapshot)
        assertNull(p.chip)
        assertEquals(3, p.needsYou)
        assertEquals("3 requests need you", p.title)
        // The approvals group summary uses the same words and the same number.
        assertEquals(p.title, StatusSummary.needsTitle(snapshot))
        assertEquals("3 requests need you", p.publicTitle)
        assertEquals("Claude · baton: npm test", p.text)
        assertNull(p.focus)
        val tile = tile(listOf(studio, devbox), sessions, approvals)
        assertEquals("3 need you", tile.subtitle)
        assertEquals(TileTarget.Inbox, tile.target)
        assertNull(tile.session)
    }

    @Test
    fun singleRunningSessionWithPlanShowsItsSteps() {
        val running = session("s1", SessionStatus.Running, progress = SessionProgress(3, 7, "Wire channels"))
        val p = present(listOf(studio), listOf(entry(studio, running)))
        assertEquals("3/7", p.chip)
        assertEquals("Claude · baton", p.title)
        assertEquals("Step 4 of 7 · Wire channels", p.text)
        assertEquals(ProgressInfo(3, 7, "Wire channels", waiting = false), p.progress)
        assertEquals(350, p.progress!!.position)
        assertNull(p.chronometerBase)
        assertEquals(SessionRef("m1", "s1"), p.focus)
        assertTrue(p.active)
    }

    @Test
    fun singleRunningSessionWithoutPlanUsesATimer() {
        val running = session("s1", SessionStatus.Running).copy(turnStartedAt = 1_000, lastActivity = "npm test")
        val p = present(listOf(studio), listOf(entry(studio, running)))
        assertEquals("Claude is working", p.title)
        assertEquals("baton · npm test", p.text)
        assertNull(p.chip)
        assertEquals(1_000L, p.chronometerBase)
    }

    @Test
    fun aLiveUpdateIsAboutTheRunningWorkEvenWhenSomethingWaits() {
        val r1 = session("s1", SessionStatus.Running, updatedAt = 2)
        val r2 = session("s2", SessionStatus.Running, agent = Agent.Codex, updatedAt = 1)
        val w = session("s3", SessionStatus.Waiting)
        val sessions = listOf(entry(studio, r1), entry(devbox, r2), entry(studio, w))
        val p = present(listOf(studio, devbox), sessions, listOf(approval(studio, w)))
        assertEquals("2 agents working", p.title)
        assertEquals("2 agents working", p.publicTitle)
        assertEquals("2 busy", p.chip)
        assertEquals(2, p.working)
        assertEquals(1, p.needsYou)
        assertTrue(p.active)
        assertNull(p.progress)
        assertNull("two running sessions: a tap opens Home", p.focus)
        assertEquals(setOf(SessionRef("m1", "s1"), SessionRef("m2", "s2")), p.running)
        // The tile still points at what needs the user.
        val tile = tile(listOf(studio, devbox), sessions, listOf(approval(studio, w)))
        assertEquals("1 needs you", tile.subtitle)
        assertEquals(SessionRef("m1", "s3"), tile.session)
    }

    @Test
    fun aRunningPlanKeepsItsProgressWhileAnotherSessionWaits() {
        val running = session("s1", SessionStatus.Running, progress = SessionProgress(1, 4, "Write tests"))
        val waiting = session("s2", SessionStatus.Waiting)
        val p = present(listOf(studio), listOf(entry(studio, running), entry(studio, waiting)), listOf(approval(studio, waiting)))
        assertEquals("1/4", p.chip)
        assertEquals(ProgressInfo(1, 4, "Write tests", waiting = false), p.progress)
        assertEquals(SessionRef("m1", "s1"), p.focus)
    }

    @Test
    fun unpinningKeepsTheseSessionsOutOfTheStatusBarUntilAnotherStarts() {
        val r1 = session("s1", SessionStatus.Running)
        val p = present(listOf(studio), listOf(entry(studio, r1)))
        assertTrue(StatusSummary.shouldPromote(p, liveUpdates = true, unpinned = null))
        assertFalse(StatusSummary.shouldPromote(p, liveUpdates = false, unpinned = null))
        assertFalse(StatusSummary.shouldPromote(p, liveUpdates = true, unpinned = p.running))
        val r2 = session("s2", SessionStatus.Running)
        val more = present(listOf(studio), listOf(entry(studio, r1), entry(studio, r2)))
        assertTrue(StatusSummary.shouldPromote(more, liveUpdates = true, unpinned = p.running))
    }

    @Test
    fun manyRunningSessionsAreCounted() {
        val sessions = (1..3).map { entry(studio, session("s$it", SessionStatus.Running)) }
        val p = present(listOf(studio), sessions)
        assertEquals("3 busy", p.chip)
        assertEquals("3 agents working", p.title)
        assertEquals("3 working", tile(listOf(studio), sessions).subtitle)
    }

    @Test
    fun waitingWithoutAPhoneAnswerableRequestNeedsInput() {
        val w = session("s1", SessionStatus.Waiting, waitingFor = "permission prompt in Terminal")
        val p = present(listOf(studio), listOf(entry(studio, w)))
        assertNull(p.chip)
        assertFalse(p.active)
        assertEquals(1, p.needsYou)
        assertEquals("Claude needs you", p.title)
        assertEquals("baton · waiting for permission prompt in Terminal", p.text)
        assertEquals(SessionRef("m1", "s1"), p.focus)
    }

    @Test
    fun requestsAndTerminalWaitsAddUp() {
        val w = session("s1", SessionStatus.Waiting, waitingFor = "permission prompt")
        val a = session("s2", SessionStatus.Waiting)
        val snapshot = StatusSummary.snapshot(listOf(studio), listOf(entry(studio, w), entry(studio, a)), listOf(approval(studio, a)))
        assertEquals(2, snapshot.needsYou)
        assertEquals("2 requests need you", StatusSummary.needsTitle(snapshot))
        assertEquals("2 need you", StatusSummary.tile(snapshot).subtitle)
    }

    @Test
    fun chipAlwaysFitsTheStatusBar() {
        for (waiting in 0..12) {
            for (running in listOf(0, 1, 2, 9, 10, 99, 100, 150)) {
                val sessions = (0 until waiting).map { entry(studio, session("w$it", SessionStatus.Waiting)) } +
                    (0 until running).map { entry(devbox, session("r$it", SessionStatus.Running, progress = SessionProgress(1234, 99999))) }
                val approvals = (0 until waiting).map { approval(studio, sessions[it].session, id = "a$it") }
                val p = present(listOf(studio, devbox), sessions, approvals)
                assertTrue("chip '${p.chip}' for $waiting waiting / $running running", (p.chip?.length ?: 0) <= 6)
                if (running == 0) assertNull("no chip without running work", p.chip)
            }
        }
        val crowd = (1..12).map { entry(devbox, session("r$it", SessionStatus.Running)) }
        assertEquals("Busy", present(listOf(devbox), crowd).chip)
        val single = session("s1", SessionStatus.Running, progress = SessionProgress(1234, 99999))
        assertEquals("1%", present(listOf(studio), listOf(entry(studio, single))).chip)
    }

    @Test
    fun sessionsOnOfflineComputersAreIgnored() {
        val offline = machine("m3", "Air", LinkState.Offline)
        val running = session("s1", SessionStatus.Running)
        val p = present(listOf(studio, offline), listOf(entry(offline, running, online = false)))
        assertEquals("All quiet", p.title)
        assertEquals(0, p.working)

        val connecting = machine("m4", "Mini", LinkState.Connecting)
        val none = present(listOf(offline, connecting), emptyList())
        assertEquals("Connecting…", none.title)
        assertEquals("Connecting…", tile(listOf(offline, connecting), emptyList()).subtitle)
        assertEquals("Not connected", present(listOf(offline), emptyList()).title)
    }

    @Test
    fun nothingPairedPointsToComputers() {
        val tile = tile(emptyList(), emptyList())
        assertEquals("Not paired", tile.subtitle)
        assertEquals(TileTarget.Machines, tile.target)
        assertEquals("Baton", present(emptyList(), emptyList()).title)
    }

    @Test
    fun lockScreenTitleNeverNamesAProject() {
        val running = session("s1", SessionStatus.Running, project = "secret-project", progress = SessionProgress(1, 3))
        val p = present(listOf(studio), listOf(entry(studio, running)))
        assertTrue(p.title.contains("secret-project"))
        assertFalse(p.publicTitle.contains("secret-project"))
        assertEquals("1 agent working", p.publicTitle)
    }

    @Test
    fun oneLineCollapsesWhitespaceAndEllipsizes() {
        assertEquals("a b c", "  a\n\tb   c ".oneLine())
        assertEquals("abcd…", "abcdefgh".oneLine(5))
    }

    // ------------------------------------------------------------------------------- fixtures

    private fun present(
        machines: List<MachineState>,
        sessions: List<SessionEntry>,
        approvals: List<ApprovalEntry> = emptyList(),
    ) = StatusSummary.presentation(StatusSummary.snapshot(machines, sessions, approvals))

    private fun tile(
        machines: List<MachineState>,
        sessions: List<SessionEntry>,
        approvals: List<ApprovalEntry> = emptyList(),
    ) = StatusSummary.tile(StatusSummary.snapshot(machines, sessions, approvals))

    private fun machine(id: String, name: String, link: LinkState = LinkState.Online) = MachineState(
        machine = PairedMachine(
            id = id, name = name, hosts = listOf("10.0.0.2"), port = 22866,
            fingerprint = "f".repeat(64), token = "token", deviceId = "dev", pairedAt = 0,
        ),
        link = link,
    )

    private fun session(
        id: String,
        status: SessionStatus,
        agent: Agent = Agent.Claude,
        project: String = "baton",
        progress: SessionProgress? = null,
        updatedAt: Long = 0,
        waitingFor: String? = null,
    ) = Session(
        id = id, agent = agent, title = "Session $id", projectName = project, status = status,
        control = Control.Managed, updatedAt = updatedAt, progress = progress, waitingFor = waitingFor,
    )

    private fun entry(m: MachineState, s: Session, online: Boolean = m.online) = SessionEntry(m.id, m.displayName, s, online)

    private fun approval(
        m: MachineState,
        s: Session,
        kind: ApprovalKind = ApprovalKind.Command,
        id: String = "a-${s.id}",
        createdAt: Long = 0,
    ) = ApprovalEntry(
        machineId = m.id,
        machineName = m.displayName,
        approval = Approval(id = id, sessionId = s.id, agent = s.agent, kind = kind, title = "Run command", summary = "npm test", createdAt = createdAt),
        session = s,
    )
}
