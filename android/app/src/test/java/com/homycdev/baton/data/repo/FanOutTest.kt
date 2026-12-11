package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.StartParams
import java.util.Collections
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FanOutTest {

    private val started = Collections.synchronizedList(ArrayList<Pair<String, StartParams>>())

    private fun start(machineId: String, params: StartParams): Result<Session> {
        started += machineId to params
        return when {
            params.cwd.endsWith("/notes") && params.isolate == "worktree" ->
                Result.failure(BatonException(ErrorCodes.BAD_REQUEST, "${params.cwd} is not a git repository"))
            machineId == "m_off" -> Result.failure(BatonException("offline", "Air is offline."))
            else -> Result.success(Session(id = "${params.agent.wire}:${started.size}", agent = params.agent, cwd = params.cwd, group = params.group))
        }
    }

    @Test
    fun everyRunJoinsOneGroupAndSharedFoldersGetWorktrees() = runBlocking {
        val targets = listOf(
            FanOutTarget("m_studio", Agent.Claude, "/Users/alex/code/storefront"),
            FanOutTarget("m_studio", Agent.Codex, "/Users/alex/code/storefront/", effort = "high"),
            FanOutTarget("m_studio", Agent.Claude, "/Users/alex/code/baton", ultracode = true, model = "opus-5.5"),
            FanOutTarget("m_devbox", Agent.Claude, "/Users/alex/code/storefront"),
        )
        val result = runFanOut("Make search faster\nKeep results identical.", targets, isolate = true, newGroupId = { "g-1234567890" }) { m, p -> start(m, p) }
            .getOrThrow()
        assertEquals("g-1234567890", result.groupId)
        assertEquals(4, result.started.size)
        val byIndex = started.sortedBy { it.second.group!!.index }
        byIndex.forEachIndexed { i, (_, p) ->
            assertEquals(SessionGroup("g-1234567890", "Make search faster", i, 4), p.group)
            assertEquals("Make search faster\nKeep results identical.", p.prompt)
        }
        // Two runs share storefront on the studio (trailing slash or not); the devbox copy is a different computer.
        assertEquals(listOf("worktree", "worktree", null, null), byIndex.map { it.second.isolate })
        assertEquals("high", byIndex[1].second.effort)
        assertEquals(true, byIndex[2].second.ultracode)
        assertNull(byIndex[0].second.ultracode)
        assertEquals("opus-5.5", byIndex[2].second.model)
    }

    @Test
    fun withoutIsolationNoRunGetsAWorktree() = runBlocking {
        val targets = List(2) { FanOutTarget("m_studio", Agent.Claude, "/Users/alex/code/storefront") }
        runFanOut("Fix the flaky test", targets, isolate = false) { m, p -> start(m, p) }.getOrThrow()
        assertTrue(started.all { it.second.isolate == null })
        assertEquals(1, started.map { it.second.group!!.id }.toSet().size)
    }

    @Test
    fun runsThatCannotStartSayWhy() = runBlocking {
        val targets = listOf(
            FanOutTarget("m_studio", Agent.Claude, "/Users/alex/notes"),
            FanOutTarget("m_studio", Agent.Codex, "/Users/alex/notes"),
            FanOutTarget("m_off", Agent.Claude, "/Users/alex/code/pulse-watch"),
        )
        val result = runFanOut("Summarize the notes", targets, isolate = true) { m, p -> start(m, p) }.getOrThrow()
        assertTrue(result.started.isEmpty())
        val errors = result.runs.map { it.error.orEmpty() }
        assertTrue(errors[0], errors[0].startsWith("notes isn't a git repository"))
        assertTrue(errors[1].contains("worktree"))
        assertEquals("Air is offline.", errors[2])
    }

    @Test
    fun emptyRequestsFailAsAWhole() = runBlocking {
        val none = runFanOut("Do it", emptyList(), isolate = true) { m, p -> start(m, p) }
        assertEquals(ErrorCodes.BAD_REQUEST, (none.exceptionOrNull() as BatonException).code)
        val blank = runFanOut("  \n ", listOf(FanOutTarget("m", Agent.Claude, "/x")), isolate = true) { m, p -> start(m, p) }
        assertEquals(ErrorCodes.BAD_REQUEST, (blank.exceptionOrNull() as BatonException).code)
        assertTrue(started.isEmpty())
    }

    @Test
    fun labelsAreTheFirstLineShortened() {
        assertEquals("Fix the login bug", groupLabel("\n  Fix the login bug  \nIt started yesterday."))
        val long = groupLabel("x".repeat(100))!!
        assertEquals(GROUP_LABEL_MAX, long.length)
        assertTrue(long.endsWith("…"))
        assertNull(groupLabel("   "))
    }

    @Test
    fun groupsAreAssembledAcrossComputers() {
        fun entry(machine: String, id: String, group: SessionGroup?, createdAt: Long, status: SessionStatus = SessionStatus.Idle) =
            SessionEntry(machine, machine, Session(id = id, createdAt = createdAt, status = status, group = group), online = true)
        val older = "g-old"
        val newer = "g-new"
        val sessions = listOf(
            entry("m1", "claude:a", SessionGroup(newer, "Speed up search", 1, 3), createdAt = 2_000, status = SessionStatus.Running),
            entry("m2", "codex:b", SessionGroup(newer, null, 0, 3), createdAt = 2_100),
            entry("m1", "claude:plain", null, createdAt = 5_000),
            entry("m1", "claude:c", SessionGroup(older, "Old one", 0, 2), createdAt = 1_000),
        )
        val groups = sessions.fanOutGroups()
        assertEquals(listOf(newer, older), groups.map { it.id })
        val g = groups.first()
        assertEquals("Speed up search", g.label)
        assertEquals(3, g.size)
        assertEquals(listOf("codex:b", "claude:a"), g.runs.map { it.session.id })
        assertEquals(listOf("claude:a"), g.active.map { it.session.id })
        assertEquals(2_000, g.startedAt)
        assertEquals(2, groups[1].size)
    }
}
