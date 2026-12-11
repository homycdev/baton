package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.AgentRunStatus
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.PhaseStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DemoWorkflowTest {

    private val start = 1_800_000_000_000L
    private val clock = { offset: Long -> start + offset }
    private val script = DemoWorkflows.designTokens

    @Test
    fun theDesignTokensWorkflowHasThreePhasesAndSixAgents() {
        assertEquals(listOf("Inventory", "Migrate", "Verify"), script.phases)
        assertEquals(6, script.agents.size)
        assertEquals(186_000L, script.durationMs)
        assertEquals(script.changePoints.sorted(), script.changePoints)
        assertEquals(script.durationMs, script.changePoints.last())
    }

    @Test
    fun agentsMoveFromQueuedToRunningToDone() {
        val first = script.at(0, clock)
        assertEquals(OrchestrationStatus.Running, first.status)
        assertEquals(listOf(PhaseStatus.Running, PhaseStatus.Pending, PhaseStatus.Pending), first.phases.map { it.status })
        assertEquals(AgentRunStatus.Running, first.agents.first().status)
        assertEquals(5, first.agents.count { it.status == AgentRunStatus.Queued })
        assertEquals(start, first.startedAt)
        assertNull(first.endedAt)

        // Where the seeded session is: inventory done, migration under way, verification waiting.
        val seeded = script.at(DemoWorkflows.DESIGN_TOKENS_SEEDED_MS, clock)
        assertEquals(listOf(PhaseStatus.Done, PhaseStatus.Running, PhaseStatus.Pending), seeded.phases.map { it.status })
        assertEquals(2, seeded.agentsDone)
        assertEquals(6, seeded.agentsTotal)
        assertEquals(setOf(AgentRunStatus.Done, AgentRunStatus.Running, AgentRunStatus.Queued), seeded.agents.map { it.status }.toSet())
        val running = seeded.agents.first { it.status == AgentRunStatus.Running }
        assertEquals(start + script.agents.first { it.id == running.id }.startMs, running.startedAt)
        val activity = running.activity.orEmpty()
        assertTrue(activity.isNotBlank() && activity.length <= WorkflowScript.ACTIVITY_MAX)
        assertTrue((running.tokens ?: 0) > 0)
        val done = seeded.agents.first { it.status == AgentRunStatus.Done }
        assertEquals(script.agents.first { it.id == done.id }.tokens, done.tokens)

        val end = script.at(script.durationMs, clock)
        assertEquals(OrchestrationStatus.Completed, end.status)
        assertTrue(end.agents.all { it.status == AgentRunStatus.Done && it.endedAt != null })
        assertTrue(end.phases.all { it.status == PhaseStatus.Done && it.done == it.total })
        assertEquals(start + script.durationMs, end.endedAt)
    }

    @Test
    fun progressNeverGoesBackwards() {
        var last = -1
        for (point in listOf(0L) + script.changePoints) {
            val o = script.at(point, clock)
            assertTrue(o.agentsDone >= last)
            assertEquals(o.agentsDone, o.phases.sumOf { it.done })
            last = o.agentsDone
        }
        assertEquals(6, last)
    }

    @Test
    fun timestampsAreWhenThingsReallyHappened() {
        // The story paused for a minute after the first agent finished: later moments are recorded as they happen.
        val happened = mapOf(38_000L to start + 38_000, 44_000L to start + 104_000)
        val o = script.at(44_000) { offset -> happened[offset] ?: (start + offset) }
        assertEquals(start + 104_000, o.agents.first { it.id == "inv-spacing" }.endedAt)
        assertEquals(start + 38_000, o.agents.first { it.id == "inv-colors" }.endedAt)
    }

    @Test
    fun headlinesFollowTheBusiestAgent() {
        assertEquals("Colors: Grep \"#[0-9a-fA-F]{3,6}\" in src", script.headline(0))
        assertTrue(script.headline(60_000).startsWith("Shared components: "))
        assertEquals("Move storefront to design tokens · 6/6 agents done", script.headline(script.durationMs))
    }

    @Test
    fun stoppingSkipsWhatHadNotFinished() {
        val stopped = script.at(60_000, clock).cancelled(at = start + 61_000)
        assertEquals(OrchestrationStatus.Cancelled, stopped.status)
        assertEquals(2, stopped.agentsDone)
        assertTrue(stopped.agents.filter { it.phase != "Inventory" }.all { it.status == AgentRunStatus.Skipped })
        assertEquals(start + 61_000, stopped.endedAt)
        val finished = script.at(script.durationMs, clock)
        assertEquals(finished, finished.cancelled(at = start))
    }

    @Test
    fun subAgentsHaveOneAgentCards() {
        val template = subAgentRun("Map the theme", label = "Explore", activity = "Read tokens.ts", tokens = 9_000)
        assertEquals(OrchestrationStatus.Completed, template.status)
        val running = template.retimed(startedAt = start, endedAt = null)
        assertEquals(OrchestrationStatus.Running, running.status)
        assertEquals(AgentRunStatus.Running, running.agents.single().status)
        assertEquals(0, running.agentsDone)
        val done = template.retimed(startedAt = start, endedAt = start + 5_000)
        assertEquals(AgentRunStatus.Done, done.agents.single().status)
        assertEquals(1, done.agentsDone)
        assertEquals(9_000L, done.agents.single().tokens)
        assertEquals("Map the theme", done.name)
    }

    @Test
    fun smallWorkflowsForUltracodeTurns() {
        val w = DemoWorkflows.forTask("Add a dark mode toggle", "src/app.ts", "test/app.test.ts", "npm test", "theme")
        assertEquals(listOf("Explore", "Change", "Check"), w.phases)
        assertEquals(5, w.agents.size)
        assertEquals(OrchestrationStatus.Completed, w.at(w.durationMs, clock).status)
    }

    @Test
    fun fanOutOutcomesAlwaysIncludeAFailureAndAQuickRun() {
        assertEquals(listOf(RunOutcome.Steady), (0 until 1).map { fanOutOutcome(it, 1) })
        assertEquals(listOf(RunOutcome.Quick, RunOutcome.Fails), (0 until 2).map { fanOutOutcome(it, 2) })
        assertEquals(listOf(RunOutcome.Thorough, RunOutcome.Quick, RunOutcome.Fails), (0 until 3).map { fanOutOutcome(it, 3) })
        assertEquals(RunOutcome.Steady, fanOutOutcome(4, 5))
        assertEquals(RunOutcome.Steady, fanOutOutcome(-1, 3))
        for (size in 2..6) {
            val outcomes = (0 until size).map { fanOutOutcome(it, size) }
            assertEquals(1, outcomes.count { it == RunOutcome.Fails })
            assertEquals(1, outcomes.count { it == RunOutcome.Quick })
        }
    }
}
