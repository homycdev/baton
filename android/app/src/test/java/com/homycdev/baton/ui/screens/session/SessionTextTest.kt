package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTextTest {

    @Test
    fun shellTitlesKeepALeadingPathPrefixWithItsWordAndBreakAtSpaces() {
        val wj = "\u2060"
        val zwsp = "\u200B"
        // "./gradlew :app:x" could only break after "./" (no break before ":" even after a space, UAX #14 LB13).
        assertEquals("./${wj}gradlew $zwsp:app:testDebugUnitTest", SessionText.shellTitleBreaks("./gradlew :app:testDebugUnitTest"))
        assertEquals("../${wj}scripts/build.sh", SessionText.shellTitleBreaks("../scripts/build.sh"))
        assertEquals("cat ${zwsp}~/${wj}notes.md", SessionText.shellTitleBreaks("cat ~/notes.md"))
        // Slashes inside a path stay breakable; a lone "/" argument is left alone.
        assertEquals("ls ${zwsp}src/main/java", SessionText.shellTitleBreaks("ls src/main/java"))
        assertEquals("cd ${zwsp}/", SessionText.shellTitleBreaks("cd /"))
        // Nothing visible changes.
        val shown = SessionText.shellTitleBreaks("./gradlew :app:assembleDebug --no-daemon")
        assertEquals("./gradlew :app:assembleDebug --no-daemon", shown.replace(wj, "").replace(zwsp, ""))
    }

    @Test
    fun theStatusStripNamesTheKindOfRequestWaitingBelow() {
        assertEquals("Question waiting below", SessionText.pendingBelow(listOf(ApprovalKind.Question)))
        assertEquals("Plan waiting below", SessionText.pendingBelow(listOf(ApprovalKind.Plan)))
        assertEquals("Approval waiting below", SessionText.pendingBelow(listOf(ApprovalKind.Command)))
        assertEquals("2 approvals waiting below", SessionText.pendingBelow(listOf(ApprovalKind.Edit, ApprovalKind.Tool)))
        assertEquals("2 questions waiting below", SessionText.pendingBelow(listOf(ApprovalKind.Question, ApprovalKind.Question)))
        assertEquals("3 requests waiting below", SessionText.pendingBelow(listOf(ApprovalKind.Command, ApprovalKind.Question, ApprovalKind.Plan)))
    }

    @Test
    fun effortLabels() {
        assertEquals("Low", SessionText.effortLabel("low"))
        assertEquals("Extra high", SessionText.effortLabel("xhigh"))
        assertEquals("Max", SessionText.effortLabel("max"))
        assertEquals("Very deep", SessionText.effortLabel("very_deep"))
    }

    @Test
    fun effortMeaningsTradeSpeedForDepth() {
        assertTrue(SessionText.effortMeaning("low", 0, 5).contains("Faster"))
        assertTrue(SessionText.effortMeaning("max", 4, 5).contains("Slowest"))
        // Unknown levels fall back on their place in the list.
        assertTrue(SessionText.effortMeaning("turbo", 0, 3).contains("Fastest"))
        assertTrue(SessionText.effortMeaning("galaxy", 2, 3).contains("Deepest"))
        assertEquals("Balanced speed and depth", SessionText.effortMeaning("mid", 1, 3))
    }

    @Test
    fun effortIndexIgnoresCase() {
        val levels = listOf("low", "medium", "high")
        assertEquals(2, SessionText.effortIndex(levels, "HIGH"))
        assertEquals(-1, SessionText.effortIndex(levels, "max"))
        assertEquals(-1, SessionText.effortIndex(levels, null))
    }

    @Test
    fun ruleScopeAndLabels() {
        assertEquals(RuleScope.Session, SessionText.ruleScope("Allow all edits in storefront this session"))
        assertEquals(RuleScope.Always, SessionText.ruleScope("Always allow Bash(npm test:*) in this project"))
        assertEquals(RuleScope.Always, SessionText.ruleScope(null))
        assertEquals("This session", SessionText.alwaysButtonLabel(RuleScope.Session))
        assertEquals("Always allow", SessionText.alwaysActionLabel(RuleScope.Always))
    }

    @Test
    fun ruleLineIsNeverDoubled() {
        assertEquals(
            "Always allow WebFetch(domain:developer.android.com) in baton",
            SessionText.alwaysRuleLine("Always: Always allow WebFetch(domain:developer.android.com) in baton"),
        )
        assertEquals("Allow all edits in storefront this session", SessionText.alwaysRuleLine("Allow all edits in storefront this session"))
        assertEquals("Always allow Bash(npm test:*)", SessionText.alwaysRuleLine("Bash(npm test:*)"))
    }

    @Test
    fun composerWordsMatchWhatTheAgentDoes() {
        assertEquals("Queue", SessionText.busyVerb(Agent.Claude))
        assertEquals("Steer", SessionText.busyVerb(Agent.Codex))
        assertEquals("Queue a message for Claude…", SessionText.placeholder(Agent.Claude, nudge = false, running = true))
        assertEquals("Steer Codex…", SessionText.placeholder(Agent.Codex, nudge = false, running = true))
        assertEquals("Nudge Claude…", SessionText.placeholder(Agent.Claude, nudge = true, running = true))
        assertEquals("Message Codex…", SessionText.placeholder(Agent.Codex, nudge = false, running = false))
        assertEquals("Queue message", SessionText.sendLabel(Agent.Claude, nudge = false, running = true))
    }

    @Test
    fun questionDetection() {
        assertTrue(SessionText.endsWithQuestion("Want me to tag `v0.9.0` and open the release PR?"))
        assertTrue(SessionText.endsWithQuestion("Shall I go on?**\n"))
        assertTrue(SessionText.endsWithQuestion("Ready? 🚀"))
        assertFalse(SessionText.endsWithQuestion("Done. Tests pass."))
        assertFalse(SessionText.endsWithQuestion(null))
    }

    @Test
    fun quickRepliesFollowTheConversation() {
        val asked = SessionText.quickReplies(SessionStatus.Idle, "Should I commit this?")
        assertEquals(listOf("Yes", "No"), asked.take(2).map { it.label })
        val plain = SessionText.quickReplies(SessionStatus.Idle, "All done.")
        assertEquals("Continue", plain.first().label)
        assertEquals("Try again", SessionText.quickReplies(SessionStatus.Error, null).first().label)
        assertTrue(SessionText.quickReplies(SessionStatus.Running, "Why?").isEmpty())
    }

    @Test
    fun observedCopyIsTrueToStatus() {
        assertEquals("Open in Terminal on Studio", SessionText.observedTitle(Origin.Cli, Agent.Claude, "Studio"))
        assertEquals("Claude Desktop", SessionText.originName(Origin.Desktop, Agent.Claude))
        assertEquals("Claude is ready for the next message", SessionText.observedStatus(Agent.Claude, SessionStatus.Idle, Origin.Cli))
        assertNotEquals(
            SessionText.observedStatus(Agent.Claude, SessionStatus.Running, Origin.Cli),
            SessionText.observedStatus(Agent.Claude, SessionStatus.Waiting, Origin.Cli),
        )
    }

    @Test
    fun fanOutChipCountsFromOne() {
        assertEquals("Fan-out 2/3", SessionText.fanOutChip(SessionGroup(id = "g", index = 1, size = 3)))
        assertEquals("Fan-out 1/1", SessionText.fanOutChip(SessionGroup(id = "g", index = 5, size = 0)))
    }

    @Test
    fun resumeCommandChangesFolderFirst() {
        assertEquals("cd /Users/me/code/baton && claude --resume abc", SessionText.resumeWithCd("/Users/me/code/baton", "claude --resume abc"))
        assertEquals("cd '/Users/me/My Code' && codex resume x", SessionText.resumeWithCd("/Users/me/My Code", "codex resume x"))
        assertEquals("claude --resume abc", SessionText.resumeWithCd("", "claude --resume abc"))
        assertEquals("'it'\\''s'", SessionText.shellQuote("it's"))
    }

    @Test
    fun modelLabelsComeFromTheAgentsList() {
        val models = listOf(
            com.homycdev.baton.data.protocol.ModelOption("sonnet-5.5", "Sonnet 5.5"),
            com.homycdev.baton.data.protocol.ModelOption("opus-5.5", "Opus 5.5", isDefault = true),
        )
        assertEquals("Sonnet 5.5", modelLabel(models, "sonnet-5.5"))
        assertEquals("gpt-x", modelLabel(models, "gpt-x"))
        assertEquals("Opus 5.5", modelLabel(models, null))
        assertNull(modelLabel(emptyList(), null))
    }

    @Test
    fun mcpServerNames() {
        assertEquals("github", mcpServer("mcp__github__list_pull_requests"))
        assertNull(mcpServer("Bash"))
    }

    @Test
    fun resolvedNotesSayWhoAnsweredAndHow() {
        assertEquals("Run command · allowed from Baton", SessionText.resolvedNote("Run command", "allow", "phone", "Studio"))
        assertEquals("Edit file · denied on Studio", SessionText.resolvedNote("Edit file", "deny", "local", "Studio"))
        assertEquals("Use WebFetch · allowed, rule saved from Baton", SessionText.resolvedNote("Use WebFetch", "allowAlways", "phone", "Studio"))
        assertEquals("Request · timed out", SessionText.resolvedNote("", "deny", "timeout", "Studio"))
        assertEquals("Run command · withdrawn by the agent", SessionText.resolvedNote("Run command", "cancelled", "cancelled", "Studio"))
    }
}
