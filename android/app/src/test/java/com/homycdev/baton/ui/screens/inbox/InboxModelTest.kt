package com.homycdev.baton.ui.screens.inbox

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.InboxEntry
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.system.DecisionRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class InboxModelTest {

    private val utc = TimeZone.getTimeZone("UTC")

    /** Thu, Dec 10 2026, 15:00 UTC. */
    private val now = Calendar.getInstance(utc).apply {
        clear()
        set(2026, Calendar.DECEMBER, 10, 15, 0, 0)
    }.timeInMillis
    private val hour = 3_600_000L
    private val day = 24 * hour

    @Test
    fun noticeTitlesDropTheProjectThatHasItsOwnLine() {
        assertEquals("Claude finished" to "landing", splitNoticeTitle("Claude finished · landing", "landing", hasSession = true))
        // The session's project wins over a different title suffix, and the title stays whole then.
        assertEquals("Claude finished · old" to "landing", splitNoticeTitle("Claude finished · old", "landing", hasSession = true))
        // Unknown session (already gone): the suffix is the project.
        assertEquals("Codex failed" to "storefront", splitNoticeTitle("Codex failed · storefront", null, hasSession = true))
        // Computer-level notices keep their title.
        assertEquals("Air went offline" to null, splitNoticeTitle("Air went offline", null, hasSession = false))
        assertEquals("Build · deploy · done" to null, splitNoticeTitle("Build · deploy · done", null, hasSession = false))
    }

    @Test
    fun decisionsReadAsWhoDidWhat() {
        assertEquals("You allowed a command", decisionHeadline(record(ApprovalKind.Command, Decision.ALLOW)))
        assertEquals("You always allowed WebFetch", decisionHeadline(record(ApprovalKind.Tool, Decision.ALLOW_ALWAYS, title = "Use WebFetch")))
        assertEquals("You denied an edit to auth.ts", decisionHeadline(record(ApprovalKind.Edit, Decision.DENY, summary = "src/middleware/auth.ts")))
        assertEquals("You answered a question", decisionHeadline(record(ApprovalKind.Question, Decision.ALLOW)))
        assertEquals("You dismissed a question", decisionHeadline(record(ApprovalKind.Question, Decision.DENY)))
        assertEquals("You approved a plan", decisionHeadline(record(ApprovalKind.Plan, Decision.ALLOW)))
        assertEquals("You approved a plan with auto-edit", decisionHeadline(record(ApprovalKind.Plan, Decision.ALLOW_ALWAYS)))
        assertEquals("You sent a plan back", decisionHeadline(record(ApprovalKind.Plan, Decision.DENY)))
        assertEquals("Allowed on Studio", decisionHeadline(record(ApprovalKind.Command, Decision.ALLOW, by = "local")))
        assertEquals("Denied on Studio", decisionHeadline(record(ApprovalKind.Command, Decision.DENY, by = "local")))
        assertEquals("No answer in time", decisionHeadline(record(ApprovalKind.Command, Decision.DENY, by = "timeout")))
        assertEquals("Codex withdrew more access", decisionHeadline(record(ApprovalKind.Permissions, "cancelled", by = "cancelled", agent = Agent.Codex)))
    }

    @Test
    fun aSessionRuleIsNotRecordedAsAnAlwaysRule() {
        // The card's button read "This session": the history must not claim a permanent rule.
        val forSession = record(ApprovalKind.Edit, Decision.ALLOW_ALWAYS, summary = "src/invoiceReminders.ts", alwaysLabel = "Allow edits for this session")
        assertEquals(DecisionOutcome.AllowedForSession, outcomeOf(forSession))
        assertEquals("You allowed an edit to invoiceReminders.ts for this session", decisionHeadline(forSession))
        val claude = record(ApprovalKind.Command, Decision.ALLOW_ALWAYS, alwaysLabel = "Always allow `npm test` for this session")
        assertEquals("You allowed a command for this session", decisionHeadline(claude))
        // A rule for good, and older records without the bridge's words, stay "always".
        assertEquals("You always allowed a command", decisionHeadline(record(ApprovalKind.Command, Decision.ALLOW_ALWAYS, alwaysLabel = "Always allow npm test")))
        assertEquals(DecisionOutcome.AllowedAlways, outcomeOf(record(ApprovalKind.Command, Decision.ALLOW_ALWAYS)))
    }

    @Test
    fun aRequestSettledWhileThePhoneWasAwayIsNotCalledWithdrawn() {
        val settled = record(ApprovalKind.Command, "unknown", by = "unknown")
        assertEquals(DecisionOutcome.Settled, outcomeOf(settled))
        assertEquals("A command was settled without Baton", decisionHeadline(settled))
        assertEquals("Answered elsewhere, expired or withdrawn", decisionSource(settled))
        // The agent withdrawing it (the bridge says so) still reads as before.
        assertEquals(DecisionOutcome.Withdrawn, outcomeOf(record(ApprovalKind.Command, "cancelled", by = "cancelled")))
    }

    @Test
    fun decisionSourceSaysWhereTheAnswerCameFrom() {
        assertEquals("From a notification", decisionSource(record(ApprovalKind.Command, Decision.ALLOW, viaNotification = true)))
        assertEquals("In Baton", decisionSource(record(ApprovalKind.Command, Decision.ALLOW)))
        assertNull(decisionSource(record(ApprovalKind.Command, Decision.ALLOW, by = "local")))
    }

    @Test
    fun rowsMixNoticesAndDecisionsNewestFirstWithProjects() {
        val session = Session(id = "s1", projectName = "landing", cwd = "/Users/me/code/landing")
        val sessions = listOf(SessionEntry("m1", "Studio", session, online = true))
        val notices = listOf(
            notice("n1", "Claude finished · landing", sessionId = "s1", ts = now - 5 * 60_000),
            notice("n2", "Air went offline", sessionId = null, ts = now - 3 * hour, read = true),
        )
        val decisions = listOf(record(ApprovalKind.Command, Decision.ALLOW, at = now - 60_000, sessionId = "s1"))
        val rows = buildInboxRows(notices, decisions, sessions)
        assertEquals(listOf("d:m1/a1", "n:m1/n1", "n:m1/n2"), rows.map { it.key })
        val first = rows[1] as InboxRow.Notice
        assertEquals("Claude finished", first.headline)
        assertEquals("landing", first.project)
        assertTrue(first.unread)
        assertNull((rows[2] as InboxRow.Notice).project)
        assertFalse((rows[2] as InboxRow.Notice).unread)
        assertEquals("landing", (rows[0] as InboxRow.Decision).project)
    }

    @Test
    fun noticesSeenThisVisitStayEmphasised() {
        val rows = buildInboxRows(listOf(notice("n1", "Done", sessionId = null, ts = now, read = true)), emptyList(), emptyList(), freshKeys = setOf("n:m1/n1"))
        assertTrue((rows.single() as InboxRow.Notice).unread)
    }

    @Test
    fun daysAreTodayYesterdayWeekdaysThenDates() {
        val rows = listOf(
            notice("a", "a", null, now - hour),
            notice("b", "b", null, now - day),
            notice("c", "c", null, now - 3 * day),
            notice("d", "d", null, now - 20 * day),
            notice("e", "e", null, now - 400 * day),
        ).let { buildInboxRows(it, emptyList(), emptyList()) }
        val days = groupByDay(rows, now, utc, Locale.US)
        assertEquals(listOf("Today", "Yesterday", "Monday", "Fri, Nov 20", "Nov 5, 2025"), days.map { it.title })
        assertTrue(days.all { it.rows.size == 1 })
        assertEquals(days.map { it.key }.distinct().size, days.size)
    }

    @Test
    fun midnightSplitsDays() {
        val todayStart = startOfDay(now, utc)
        val rows = buildInboxRows(
            listOf(notice("late", "late", null, todayStart + 1), notice("before", "before", null, todayStart - 1)),
            emptyList(),
            emptyList(),
        )
        val days = groupByDay(rows, now, utc, Locale.US)
        assertEquals(listOf("Today", "Yesterday"), days.map { it.title })
    }

    @Test
    fun subtitleCountsWaitingAndNew() {
        assertEquals("3 waiting · 2 new", inboxSubtitle(3, 2, true))
        assertEquals("1 request waiting", inboxSubtitle(1, 0, true))
        assertEquals("4 requests waiting", inboxSubtitle(4, 0, false))
        assertEquals("2 new", inboxSubtitle(0, 2, true))
        assertEquals("Up to date", inboxSubtitle(0, 0, true))
        assertEquals("Nothing yet", inboxSubtitle(0, 0, false))
    }

    @Test
    fun noticesAreMarkedReadOnlyOnceAllUnreadOnesWereSeen() {
        assertFalse(allUnreadSeen(emptySet(), setOf("a")))
        assertFalse(allUnreadSeen(setOf("a", "b"), setOf("a")))
        assertTrue(allUnreadSeen(setOf("a", "b"), setOf("a", "b", "c")))
    }

    @Test
    fun aRowCountsAsSeenWhenMostlyOnScreen() {
        // Viewport 0..1000.
        assertTrue(mostlyVisible(offset = 100, size = 200, viewportStart = 0, viewportEnd = 1000))
        assertTrue(mostlyVisible(offset = 900, size = 200, viewportStart = 0, viewportEnd = 1000)) // half shown
        assertFalse(mostlyVisible(offset = 950, size = 200, viewportStart = 0, viewportEnd = 1000)) // a sliver
        assertFalse(mostlyVisible(offset = -180, size = 200, viewportStart = 0, viewportEnd = 1000))
        assertTrue(mostlyVisible(offset = -500, size = 3000, viewportStart = 0, viewportEnd = 1000)) // taller than the list
        assertFalse(mostlyVisible(offset = 0, size = 0, viewportStart = 0, viewportEnd = 1000))
    }

    @Test
    fun waitingPreviewShowsTheOldestFew() {
        val approvals = (1..5).map { i -> approval("a$i", createdAt = (10 - i).toLong()) }
        val (shown, more) = waitingPreview(approvals)
        assertEquals(listOf("a5", "a4", "a3"), shown.map { it.approval.id })
        assertEquals(2, more)
        assertEquals(0, waitingPreview(approvals.take(2)).second)
    }

    // ------------------------------------------------------------------------------- fixtures

    private fun notice(id: String, title: String, sessionId: String?, ts: Long, read: Boolean = false) = InboxEntry(
        machineId = "m1",
        machineName = "Studio",
        notice = Notice(id = id, kind = NoticeKind.TurnComplete, title = title, sessionId = sessionId, ts = ts),
        read = read,
    )

    private fun record(
        kind: ApprovalKind,
        decision: String,
        by: String = "phone",
        title: String = "Run command",
        summary: String = "npm test",
        agent: Agent = Agent.Claude,
        viaNotification: Boolean = false,
        at: Long = now,
        sessionId: String = "s9",
        alwaysLabel: String? = null,
    ) = DecisionRecord(
        machineId = "m1", machineName = "Studio", approvalId = "a1", sessionId = sessionId, agent = agent, kind = kind,
        title = title, summary = summary, risk = Risk.Medium, session = null, decision = decision, resolvedBy = by,
        viaNotification = viaNotification, at = at, alwaysLabel = alwaysLabel,
    )

    private fun approval(id: String, createdAt: Long) = ApprovalEntry(
        machineId = "m1",
        machineName = "Studio",
        approval = Approval(id = id, sessionId = "s1", createdAt = createdAt),
        session = null,
    )
}
