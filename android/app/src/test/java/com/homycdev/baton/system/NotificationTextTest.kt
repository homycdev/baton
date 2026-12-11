package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.ApprovalQuestion
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.QuestionOption
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTextTest {

    @Test
    fun titlesSayWhatTheAgentWants() {
        assertEquals("Claude wants to run a command", NotificationText.approvalTitle(approval(ApprovalKind.Command, summary = "npm test")))
        assertEquals("Codex wants to edit auth.ts", NotificationText.approvalTitle(approval(ApprovalKind.Edit, summary = "src/middleware/auth.ts", agent = Agent.Codex)))
        assertEquals("Claude wants to edit a file", NotificationText.approvalTitle(approval(ApprovalKind.Edit, summary = "several files changed")))
        assertEquals("Claude wants to use WebFetch", NotificationText.approvalTitle(approval(ApprovalKind.Tool, title = "Use WebFetch")))
        assertEquals("Claude wants to use a tool", NotificationText.approvalTitle(approval(ApprovalKind.Tool, title = "Fetch a page")))
        assertEquals("Codex asks for more access", NotificationText.approvalTitle(approval(ApprovalKind.Permissions, agent = Agent.Codex)))
        assertEquals("Claude has a plan for you", NotificationText.approvalTitle(approval(ApprovalKind.Plan)))
        assertEquals("Claude has a question", NotificationText.approvalTitle(approval(ApprovalKind.Question, questions = listOf(question("q1")))))
        assertEquals("Claude has 2 questions", NotificationText.approvalTitle(approval(ApprovalKind.Question, questions = listOf(question("q1"), question("q2")))))
    }

    @Test
    fun lockScreenTitlesRevealNothing() {
        val a = approval(ApprovalKind.Command, summary = "rm -rf build")
        assertEquals("Claude needs your approval", NotificationText.publicApprovalTitle(a))
        assertFalse(NotificationText.publicApprovalTitle(a).contains("rm"))
    }

    @Test
    fun questionTextUsesTheFirstQuestion() {
        val a = approval(ApprovalKind.Question, summary = "fallback", questions = listOf(question("q1", "Which store?")))
        assertEquals("Which store?", NotificationText.approvalText(a))
    }

    @Test
    fun detailsForAHighRiskCommand() {
        val a = approval(ApprovalKind.Command, summary = "kubectl delete pod -l app=api", risk = Risk.High, reason = "Pods are stuck.", cwd = "/home/alex/infra")
        val d = NotificationText.approvalDetails(entry(a))
        assertEquals("kubectl delete pod -l app=api", d.summary)
        assertEquals("Pods are stuck.", d.reason)
        assertEquals("High risk · ~/infra", d.footer)
        assertTrue(d.extra.isEmpty())
    }

    @Test
    fun detailsForAnEditShowLineCounts() {
        val diff = "--- a/x.ts\n+++ b/x.ts\n@@ -1,2 +1,3 @@\n-old\n+new\n+newer\n context"
        val a = approval(ApprovalKind.Edit, summary = "x.ts").copy(diff = diff)
        assertEquals(listOf("+2 −1"), NotificationText.approvalDetails(entry(a)).extra)
    }

    @Test
    fun detailsForQuestionsListOptionsAndMore() {
        val q1 = ApprovalQuestion(
            id = "store", question = "Which store?", multiSelect = true,
            options = listOf(QuestionOption("Redis", "Shared"), QuestionOption("Postgres")),
        )
        val a = approval(ApprovalKind.Question, questions = listOf(q1, question("envs")))
        val d = NotificationText.approvalDetails(entry(a))
        assertEquals("Which store?", d.summary)
        assertEquals(
            listOf("• Redis — Shared", "• Postgres", "Pick one or more in Baton", "+1 more question in Baton"),
            d.extra,
        )
        assertNull("questions carry no risk label", d.footer?.takeIf { it.contains("risk") })
    }

    @Test
    fun diffStatsIgnoreHeaders() {
        assertEquals(3 to 2, NotificationText.diffStats("--- a/f\n+++ b/f\n@@ -1 +1 @@\n+a\n+b\n+c\n-d\n-e\n f"))
        assertEquals(0 to 0, NotificationText.diffStats(""))
    }

    @Test
    fun markdownExcerptFlattensAndTruncates() {
        val md = "# Plan\n\n1. **Outbox** store\n- see [docs](https://x.dev)\n```kotlin\nval hidden = 1\n```\nUse `code` here"
        assertEquals("Plan\n1. Outbox store\n• see docs\nUse code here", NotificationText.markdownExcerpt(md, 200))
        val long = NotificationText.markdownExcerpt("word ".repeat(100), 20)
        assertTrue(long.length <= 20)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun sendingTextMatchesTheDecision() {
        assertEquals("Allowing…", NotificationText.sendingText(Decision.ALLOW, ApprovalKind.Command))
        assertEquals("Denying…", NotificationText.sendingText(Decision.DENY, ApprovalKind.Command))
        assertEquals("Sending your answer…", NotificationText.sendingText(Decision.ALLOW, ApprovalKind.Question))
        assertEquals("Approving the plan…", NotificationText.sendingText(Decision.ALLOW, ApprovalKind.Plan))
        assertEquals("Sending feedback…", NotificationText.sendingText(Decision.DENY, ApprovalKind.Plan))
    }

    @Test
    fun noticeTextFallsBackWhenEmpty() {
        val n = Notice(id = "n1", kind = NoticeKind.TurnComplete, title = "", body = null)
        assertEquals("Turn finished", NotificationText.noticeTitle(n))
        assertEquals("Ready for your next message", NotificationText.noticeText(n))
        assertEquals("Done", NotificationText.noticeText(n.copy(body = "  Done \n")))
    }

    @Test
    fun shortPathAbbreviatesHomes() {
        assertEquals("~/code/app", NotificationText.shortPath("/Users/alex/code/app"))
        assertEquals("~/infra", NotificationText.shortPath("/home/alex/infra"))
        assertEquals("/srv/app", NotificationText.shortPath("/srv/app"))
    }

    @Test
    fun whereNamesComputerAndProject() {
        val a = approval(ApprovalKind.Command)
        assertEquals("Studio · storefront", NotificationText.where(entry(a)))
        assertEquals("Studio", NotificationText.where(entry(a).copy(session = null)))
    }

    // ------------------------------------------------------------------------------- fixtures

    private fun approval(
        kind: ApprovalKind,
        summary: String = "",
        title: String = "",
        agent: Agent = Agent.Claude,
        risk: Risk = Risk.Medium,
        reason: String? = null,
        cwd: String? = null,
        questions: List<ApprovalQuestion>? = null,
    ) = Approval(
        id = "a1", sessionId = "s1", agent = agent, kind = kind, title = title, summary = summary,
        risk = risk, reason = reason, cwd = cwd, questions = questions,
    )

    private fun question(id: String, text: String = "Question $id?") =
        ApprovalQuestion(id = id, question = text, options = listOf(QuestionOption("Yes"), QuestionOption("No")))

    private fun entry(a: Approval) = ApprovalEntry(
        machineId = "m1",
        machineName = "Studio",
        approval = a,
        session = Session(id = "s1", projectName = "storefront", cwd = "/Users/alex/code/storefront"),
    )
}
