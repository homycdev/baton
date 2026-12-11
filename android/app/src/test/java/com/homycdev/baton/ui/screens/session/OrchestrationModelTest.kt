package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.AgentRunStatus
import com.homycdev.baton.data.protocol.Orchestration
import com.homycdev.baton.data.protocol.OrchestrationAgent
import com.homycdev.baton.data.protocol.OrchestrationPhase
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.PhaseStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrchestrationModelTest {

    private val t0 = 1_700_000_000_000L

    private fun agent(id: String, phase: String?, status: AgentRunStatus, start: Long? = null, end: Long? = null, tokens: Long? = null) =
        OrchestrationAgent(id = id, label = id, phase = phase, status = status, startedAt = start, endedAt = end, activity = "doing $id", tokens = tokens)

    private val running = Orchestration(
        name = "Design tokens",
        status = OrchestrationStatus.Running,
        phases = listOf(
            OrchestrationPhase("Inventory", PhaseStatus.Done, 2, 2),
            OrchestrationPhase("Migrate", PhaseStatus.Running, 1, 3),
            OrchestrationPhase("Verify", PhaseStatus.Pending, 0, 1),
        ),
        agents = listOf(
            agent("colors", "Inventory", AgentRunStatus.Done, t0, t0 + 30_000, 12_000),
            agent("spacing", "Inventory", AgentRunStatus.Done, t0, t0 + 40_000, 9_000),
            agent("checkout", "Migrate", AgentRunStatus.Done, t0 + 40_000, t0 + 90_000, 20_000),
            agent("account", "Migrate", AgentRunStatus.Running, t0 + 45_000),
            agent("shared", "Migrate", AgentRunStatus.Running, t0 + 50_000),
            agent("visual", "Verify", AgentRunStatus.Queued),
        ),
        agentsDone = 3,
        agentsTotal = 6,
        startedAt = t0,
    )

    @Test
    fun countsAndStatusLine() {
        val c = OrchestrationModel.counts(running)
        assertEquals(AgentCounts(done = 3, running = 2, queued = 1), c)
        assertEquals("2 agents working · 3 of 6 done", OrchestrationModel.statusLine(running))
        assertEquals("3 done · 2 working · 1 queued", OrchestrationModel.legend(c))
    }

    @Test
    fun trimmedAgentListsStillAddUp() {
        // The bridge sends at most 100 agents (newest first): the rest count as done, then queued.
        val trimmed = running.copy(agentsTotal = 10, agentsDone = 6)
        val c = OrchestrationModel.counts(trimmed)
        assertEquals(6, c.done)
        assertEquals(2, c.queued) // one listed queued agent + one unseen
        assertEquals(10, c.total)
        val glyphs = OrchestrationModel.glyphs(trimmed)
        assertEquals(10, glyphs.size)
        assertEquals(AgentRunStatus.Done, glyphs.first())
        assertEquals(AgentRunStatus.Queued, glyphs.last())
    }

    @Test
    fun phaseCaptionPointsAtTheRunningPhase() {
        assertEquals(1, OrchestrationModel.currentPhase(running))
        assertEquals("Phase 2 of 3 · Migrate · 1 of 3 done", OrchestrationModel.phaseCaption(running))
        assertEquals(1f, OrchestrationModel.phaseFraction(running.phases[0]))
        assertEquals(1f / 3f, OrchestrationModel.phaseFraction(running.phases[1]), 0.001f)
        assertNull(OrchestrationModel.phaseCaption(running.copy(phases = emptyList())))
    }

    @Test
    fun liveAgentsAreTheBusyOnesFirst() {
        val live = OrchestrationModel.liveAgents(running, 3)
        assertEquals(listOf("shared", "account", "checkout"), live.map { it.id })
        val finished = running.copy(
            status = OrchestrationStatus.Failed,
            agents = running.agents.map { if (it.id == "account") it.copy(status = AgentRunStatus.Failed, endedAt = t0 + 100_000) else it },
        )
        assertEquals("account", OrchestrationModel.liveAgents(finished, 3).first().id)
    }

    @Test
    fun groupsFollowPhaseOrderWithStrayAgentsLast() {
        val withStray = running.copy(agents = running.agents + agent("lost", null, AgentRunStatus.Done))
        val groups = OrchestrationModel.groupByPhase(withStray)
        assertEquals(listOf("Inventory", "Migrate", "Verify", "Other agents"), groups.map { it.title })
        assertEquals(listOf("shared", "account", "checkout"), groups[1].agents.map { it.id })
        assertEquals("Agents", OrchestrationModel.groupByPhase(running.copy(phases = emptyList())).single().title)
    }

    @Test
    fun durationsAndStatusTexts() {
        val now = t0 + 115_000
        val account = running.agents.first { it.id == "account" }
        assertEquals(70_000L, OrchestrationModel.agentDurationMs(account, now))
        assertEquals("Working · 1m 10s", OrchestrationModel.agentStatusText(account, now))
        assertEquals("Done in 30s", OrchestrationModel.agentStatusText(running.agents.first(), now))
        assertEquals("Queued", OrchestrationModel.agentStatusText(running.agents.last(), now))
        assertEquals(115_000L, OrchestrationModel.elapsedMs(running, now))
        assertEquals(41_000L, OrchestrationModel.totalTokens(running))
        assertEquals("41k tokens", OrchestrationModel.tokensText(41_000L))
    }

    @Test
    fun endedRuns() {
        val done = running.copy(
            status = OrchestrationStatus.Completed,
            agents = running.agents.map { it.copy(status = AgentRunStatus.Done) },
            agentsDone = 6,
        )
        assertEquals("Done · 6 agents", OrchestrationModel.statusLine(done))
        val cancelled = running.copy(status = OrchestrationStatus.Cancelled)
        assertTrue(OrchestrationModel.statusLine(cancelled).startsWith("Stopped"))
        assertEquals("Starting agents…", OrchestrationModel.statusLine(Orchestration(status = OrchestrationStatus.Running)))
    }

    @Test
    fun aSingleSubAgentSaysWhatItDoes() {
        val one = Orchestration(
            status = OrchestrationStatus.Running,
            agents = listOf(agent("explore", null, AgentRunStatus.Running, t0)),
            agentsTotal = 1,
        )
        assertEquals("Working", OrchestrationModel.statusLine(one))
        assertEquals("Done", OrchestrationModel.statusLine(one.copy(status = OrchestrationStatus.Completed, agents = listOf(agent("explore", null, AgentRunStatus.Done)))))
    }
}
