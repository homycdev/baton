package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.ModelOption
import com.homycdev.baton.data.protocol.Project
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FanOutDraftTest {

    private val both = setOf(Agent.Claude, Agent.Codex)
    private fun host(id: String, agents: Set<Agent> = both, online: Boolean = true) = FanOutHost(id, id.uppercase(), online, agents)

    @Test
    fun theDefaultUsesBothAgentsOnTheChosenComputer() {
        val draft = defaultFanOut(listOf(host("studio"), host("air")), primary = "studio", agent = Agent.Claude, primaryCwd = "/w/baton")
        assertEquals(listOf("studio", "air"), draft.computers.map { it.machineId })
        assertEquals(1, draft.computer("studio")?.claude)
        assertEquals(1, draft.computer("studio")?.codex)
        assertEquals(0, draft.computer("air")?.total)
        assertEquals("/w/baton", draft.computer("studio")?.cwd)
        assertTrue(draft.computer("studio")?.folderChosen == true)
        assertTrue(draft.sharesAFolder())
    }

    @Test
    fun withOneAgentPerComputerTheDefaultSpreadsAcrossComputers() {
        val draft = defaultFanOut(
            listOf(host("studio", setOf(Agent.Claude)), host("air", setOf(Agent.Claude))),
            primary = "studio",
            agent = Agent.Claude,
            primaryCwd = null,
        )
        assertEquals(1, draft.computer("studio")?.claude)
        assertEquals(1, draft.computer("air")?.claude)
        assertFalse(draft.sharesAFolder())
    }

    @Test
    fun aSingleComputerWithOneAgentGetsTwoRunsInWorktrees() {
        val draft = defaultFanOut(listOf(host("studio", setOf(Agent.Codex))), primary = "studio", agent = Agent.Claude, primaryCwd = "/w")
        assertEquals(2, draft.computer("studio")?.codex)
        assertEquals(0, draft.computer("studio")?.claude)
        assertTrue(draft.sharesAFolder())
    }

    @Test
    fun countsAreClampedPerAgentAndOverall() {
        var draft = FanOutDraft(computers = listOf(DraftComputer("a"), DraftComputer("b")))
        draft = draft.withCount("a", Agent.Claude, 9)
        assertEquals(MaxRunsPerAgent, draft.computer("a")?.claude)
        draft = draft.withCount("a", Agent.Codex, 4).withCount("b", Agent.Claude, 3)
        assertEquals(MaxRuns, draft.totalRuns)
        assertEquals(0, draft.computer("b")?.claude)
        draft = draft.withCount("a", Agent.Codex, -2)
        assertEquals(0, draft.computer("a")?.codex)
        // A computer not listed yet is added.
        assertEquals(1, draft.withCount("c", Agent.Codex, 1).computer("c")?.codex)
    }

    @Test
    fun runsAreNumberedPerComputerAndAgent() {
        val draft = FanOutDraft(computers = listOf(DraftComputer("a", claude = 2, codex = 1), DraftComputer("b", codex = 1)))
        assertEquals(
            listOf("a/claude/1", "a/claude/2", "a/codex/1", "b/codex/1"),
            draft.runs().map { it.key },
        )
        assertEquals(listOf(Agent.Claude, Agent.Codex), draft.agentsInUse())
    }

    @Test
    fun sharedAndPerRunSettings() {
        val base = FanOutDraft(
            computers = listOf(DraftComputer("a", claude = 2, cwd = "/w")),
            shared = mapOf("claude" to RunOptions(effort = "high")),
        )
        val runs = base.runs()
        assertEquals("high", base.optionsFor(runs[1]).effort)
        // With shared settings a change applies to every run of the agent.
        val shared = base.withOptions(runs[0], RunOptions(effort = "max"))
        assertTrue(shared.runs().all { shared.optionsFor(it).effort == "max" })
        // Per run: each starts from the shared settings and changes alone.
        val perRun = base.withSameSettings(false).let { it.withOptions(it.runs()[1], RunOptions(effort = "low")) }
        assertEquals("high", perRun.optionsFor(perRun.runs()[0]).effort)
        assertEquals("low", perRun.optionsFor(perRun.runs()[1]).effort)
    }

    @Test
    fun targetsCarryCheckedSettingsAndTheComputersFolder() {
        val claude = AgentInfo(available = true, models = listOf(ModelOption("opus")), efforts = listOf("high", "max"), ultracode = true)
        val codex = AgentInfo(available = true, efforts = listOf("low", "high"))
        val draft = FanOutDraft(
            computers = listOf(DraftComputer("a", claude = 1, codex = 1, cwd = "/w/baton"), DraftComputer("b", claude = 1)),
            shared = mapOf(
                "claude" to RunOptions(model = "opus", effort = "max", ultracode = true),
                "codex" to RunOptions(effort = "max", ultracode = true),
            ),
        )
        val targets = draft.targets { _, agent -> if (agent == Agent.Claude) claude else codex }
        // Computer b has no folder yet: its run isn't a target.
        assertEquals(2, targets.size)
        val (first, second) = targets
        assertEquals(Agent.Claude, first.agent)
        assertEquals("/w/baton", first.cwd)
        assertEquals("opus", first.model)
        assertEquals("max", first.effort)
        assertTrue(first.ultracode)
        assertEquals(Agent.Codex, second.agent)
        assertNull(second.effort) // Codex offers no "max".
        assertFalse(second.ultracode)
    }

    @Test
    fun blockersExplainWhatIsMissing() {
        val hosts = listOf(host("a"), host("b", setOf(Agent.Claude)), host("c", online = false))
        val one = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1, cwd = "/w")))
        assertEquals("Add at least two runs", fanOutBlocker(one, hosts))
        val noFolder = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1, cwd = "/w"), DraftComputer("b", claude = 1)))
        assertEquals("Choose a folder on B", fanOutBlocker(noFolder, hosts))
        val missingAgent = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1, cwd = "/w"), DraftComputer("b", codex = 1, cwd = "/w")))
        assertEquals("Codex isn't available on B", fanOutBlocker(missingAgent, hosts))
        val offline = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1, cwd = "/w"), DraftComputer("c", claude = 1, cwd = "/w")))
        assertEquals("C is offline", fanOutBlocker(offline, hosts))
        val ready = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1, codex = 1, cwd = "/w")))
        assertNull(fanOutBlocker(ready, hosts))
    }

    @Test
    fun otherComputersStartInTheProjectWithTheSameName() {
        val projects = listOf(
            Project(path = "/home/me/src/site", name = "site", lastUsed = 30),
            Project(path = "/home/me/src/Baton", name = "Baton", lastUsed = 10),
            Project(path = "/home/me/src/api", name = "api", lastUsed = 20),
        )
        assertEquals("/home/me/src/Baton", matchingFolder("/Users/me/code/baton", projects, null)?.path)
        // No project of that name: the folder used last there, else the most recent one.
        assertEquals("/home/me/src/api", matchingFolder("/Users/me/code/other", projects, "/home/me/src/api/")?.path)
        assertEquals("/home/me/src/site", matchingFolder("/Users/me/code/other", projects, null)?.path)
        assertNull(matchingFolder("/x", emptyList(), null))
    }

    @Test
    fun aRememberedFanOutComesBackOnTheComputersThatAreOnline() {
        val saved = FanOutPrefs(
            runs = listOf(SavedRunCount("air", Agent.Codex, 1), SavedRunCount("studio", Agent.Claude, 1), SavedRunCount("gone", Agent.Claude, 2)),
            isolate = false,
            sameSettings = false,
        )
        val restored = restoredFanOut(saved, listOf(host("studio"), host("air")), mapOf("air" to "/home/me/baton"))!!
        assertEquals(listOf("air", "studio"), restored.computers.map { it.machineId })
        assertEquals(2, restored.totalRuns)
        assertEquals("/home/me/baton", restored.computer("air")?.cwd)
        assertFalse(restored.isolate)
        assertFalse(restored.sameSettings)
        // Fewer than two runs left: nothing to restore.
        assertNull(restoredFanOut(saved, listOf(host("studio")), emptyMap()))
    }

    @Test
    fun keepingTheComputerListInStep() {
        val draft = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1), DraftComputer("b")))
        val next = draft.withComputers(listOf("a", "c"))
        assertEquals(listOf("a", "c"), next.computers.map { it.machineId })
        assertEquals(1, next.computer("a")?.claude)
    }

    @Test
    fun summariesAndJson() {
        val draft = FanOutDraft(computers = listOf(DraftComputer("a", claude = 1, codex = 1, cwd = "/w"), DraftComputer("b", claude = 1)))
        assertEquals("3 runs on 2 computers", fanOutSummary(draft) { it.uppercase() })
        assertEquals("2 runs on A", fanOutSummary(draft.withCount("b", Agent.Claude, 0)) { it.uppercase() })
        assertEquals("No runs yet", fanOutSummary(FanOutDraft()) { it })
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(draft, json.decodeFromString(FanOutDraft.serializer(), json.encodeToString(FanOutDraft.serializer(), draft)))
    }
}
