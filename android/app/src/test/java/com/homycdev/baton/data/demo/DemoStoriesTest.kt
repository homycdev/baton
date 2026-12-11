package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.TodoStatus
import com.homycdev.baton.data.protocol.ToolKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DemoStoriesTest {

    @Test
    fun affirmativeRepliesAreRecognised() {
        listOf("yes", "Sure, go ahead", "ok!", "do it", "sounds good", "LGTM").forEach { assertTrue(it, affirmative(it)) }
        listOf("no", "don't do it", "stop", "explain the diff", "").forEach { assertFalse(it, affirmative(it)) }
    }

    @Test
    fun titlesComeFromTheFirstSentence() {
        assertEquals("Fix the login bug", titleFrom("please fix the login bug. It started yesterday."))
        assertEquals("New session", titleFrom("   "))
        val long = titleFrom("Refactor the notification pipeline so that approvals, completions and errors share one builder")
        assertTrue(long.length <= 48)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun commandPrefixesForAlwaysRules() {
        assertEquals("npm test", commandPrefix("npm test -- auth"))
        assertEquals("ls", commandPrefix("  ls  "))
    }

    @Test
    fun diffsAreWellFormed() {
        assertEquals("--- a/x\n+++ b/x\n@@ -1 +1 @@\n \n-a\n+b", normalizeDiff("--- a/x\n+++ b/x\n@@ -1 +1 @@\n\n-a\n+b\n"))
        val created = newFileDiff("docs/a.md", "# A\n\ntext\n")
        assertEquals("--- /dev/null\n+++ b/docs/a.md\n@@ -0,0 +1,3 @@\n+# A\n+\n+text", created)
    }

    @Test
    fun checklistMarksProgress() {
        val list = checklist(listOf("a", "b", "c"), done = 1)
        assertEquals(listOf(TodoStatus.Completed, TodoStatus.InProgress, TodoStatus.Pending), list.map { it.status })
        assertTrue(checklist(listOf("a"), done = 1).all { it.status == TodoStatus.Completed })
    }

    @Test
    fun guardedCommandsBecomeApprovals() {
        val tool = Tools(Agent.Claude).shell("kubectl delete pod -l app=api", "deleted")
        val high = askFor(tool, Agent.Claude, "infra", Risk.High, "why")
        assertEquals(ApprovalKind.Command, high.kind)
        assertEquals(listOf(Decision.ALLOW, Decision.DENY), high.decisions)
        assertNull(high.alwaysLabel)
        val edit = askFor(Tools(Agent.Claude).edit("src/a.ts", "+x"), Agent.Claude, "storefront", Risk.Medium, null)
        assertEquals(ApprovalKind.Edit, edit.kind)
        assertEquals("src/a.ts", edit.summary)
        assertEquals("Allow all edits in storefront this session", edit.alwaysLabel)
        assertTrue(Decision.ALLOW_ALWAYS in edit.decisions)
    }

    @Test
    fun codexReadsThroughTheShell() {
        assertEquals(ToolKind.Shell, Tools(Agent.Codex).read("a.ts", "x").kind)
        assertEquals(ToolKind.Read, Tools(Agent.Claude).read("a.ts", "x").kind)
        assertEquals("commandExecution", Tools(Agent.Codex).shell("ls", "").name)
    }

    @Test
    fun repliesFollowTheIntent() {
        val stories = DemoStories(Random(3))
        val s = Session(id = "claude:1", agent = Agent.Claude, projectName = "storefront", mode = "default")
        fun tools(beats: List<Beat>) = beats.mapNotNull {
            when (it) {
                is Beat.Use -> it.tool
                is Beat.Gate -> it.tool
                else -> null
            }
        }
        assertTrue(tools(stories.reply(s, "run the tests")).any { it.input == "npm test" })
        assertTrue(tools(stories.reply(s, "commit this")).any { it.input.orEmpty().startsWith("git commit") })
        assertTrue(stories.reply(s, "explain how it works").any { it is Beat.Say })
        assertTrue(tools(stories.reply(s, "continue")).any { it.kind == ToolKind.Edit })
        assertTrue(stories.reply(s, "make the header sticky").last() is Beat.Expect)
    }

    @Test
    fun planModeOpensWithAPlan() {
        val stories = DemoStories(Random(3))
        val s = Session(id = "claude:1", agent = Agent.Claude, projectName = "baton", mode = "plan")
        val ask = stories.opening(s, "Plan a dark mode").filterIsInstance<Beat.Ask>().single()
        assertEquals(ApprovalKind.Plan, ask.spec.kind)
        assertTrue(ask.spec.detail.orEmpty().startsWith("# Plan"))
    }
}
