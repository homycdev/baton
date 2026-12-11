package com.homycdev.baton.ui.screens.computer

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.Worktree
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.repo.SessionEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerModelTest {

    private val now = 30L * 24 * 60 * 60 * 1000
    private val day = 24L * 60 * 60 * 1000

    private fun chat(
        id: String,
        cwd: String = "/Users/me/code/alpha",
        project: String = cwd.trimEnd('/').substringAfterLast('/'),
        status: SessionStatus = SessionStatus.Idle,
        control: Control = Control.Observed,
        agent: Agent = Agent.Claude,
        updatedAt: Long = now - 60_000,
        title: String = "Chat $id",
        branch: String? = null,
        activity: String? = null,
        online: Boolean = true,
        unread: Boolean = false,
        worktree: Worktree? = null,
    ) = SessionEntry(
        machineId = "m1",
        machineName = "Box",
        session = Session(
            id = id,
            agent = agent,
            title = title,
            cwd = cwd,
            projectName = project,
            gitBranch = branch,
            status = status,
            control = control,
            updatedAt = updatedAt,
            lastActivity = activity,
            worktree = worktree,
        ),
        online = online,
        unread = unread,
    )

    private fun machine(link: LinkState, latency: Long? = null, host: String? = null, error: String? = null, lastSeen: Long? = null) =
        MachineState(
            machine = PairedMachine(
                id = "m1",
                name = "Box",
                hosts = listOf("10.0.0.2"),
                port = 22866,
                fingerprint = "00",
                token = "t",
                deviceId = "d",
                pairedAt = 0,
            ),
            link = link,
            latencyMs = latency,
            activeHost = host,
            error = error,
            lastSeen = lastSeen,
        )

    private fun groups(
        sessions: List<SessionEntry>,
        filter: ChatFilter = ChatFilter.All,
        query: String = "",
        approvals: Set<String> = emptySet(),
    ) = buildProjectGroups(sessions, approvals, filter, query, now)

    @Test
    fun projectKeysAndNamesComeFromTheFolder() {
        val s = chat("a", cwd = "/Users/me/code/alpha/").session
        assertEquals("/Users/me/code/alpha", projectKeyOf(s))
        assertEquals("alpha", projectNameOf(s))
        val home = chat("h", cwd = "/Users/me", project = "me").session
        assertEquals("Home", projectNameOf(home))
        assertTrue(isHomeFolder("/home/me/"))
        assertFalse(isHomeFolder("/home/me/code"))
        val named = chat("n", cwd = "", project = "beta").session
        assertEquals("name:beta", projectKeyOf(named))
        assertEquals("beta", projectNameOf(named))
        val nowhere = chat("x", cwd = " ", project = "").session
        assertEquals(OtherProjectKey, projectKeyOf(nowhere))
        assertNull(projectNameOf(nowhere))
        assertEquals("/", projectKeyOf(chat("r", cwd = "/", project = "").session))
    }

    @Test
    fun chatsGroupByFolderNewestProjectFirstAndOtherLast() {
        val result = groups(
            listOf(
                chat("a1", cwd = "/Users/me/code/alpha", updatedAt = now - 50_000),
                chat("b1", cwd = "/Users/me/code/beta", updatedAt = now - 10_000),
                chat("a2", cwd = "/Users/me/code/alpha/", updatedAt = now - 5_000),
                chat("o1", cwd = "", project = "", updatedAt = now - 1_000),
                chat("b2", cwd = "/Users/me/code/beta", updatedAt = now - 90_000),
            ),
        )
        assertEquals(listOf("alpha", "beta", "Other"), result.map { it.name })
        assertEquals(listOf("a2", "a1"), result[0].sessions.map { it.session.id })
        assertEquals(listOf("b1", "b2"), result[1].sessions.map { it.session.id })
        assertEquals("/Users/me/code/alpha", result[0].path)
        assertNull(result[2].path)
        assertTrue(result[2].isOther)
        assertEquals(now - 5_000, result[0].lastActivity)
    }

    @Test
    fun fanOutRunsInWorktreesStayWithTheirRepository() {
        val repo = "/Users/me/code/alpha"
        val run = { i: Int ->
            chat(
                "run$i",
                cwd = "/Users/me/.baton/worktrees/alpha-1a2b3c4d-$i",
                branch = "baton/1a2b3c4d-$i",
                worktree = Worktree(path = "/Users/me/.baton/worktrees/alpha-1a2b3c4d-$i", branch = "baton/1a2b3c4d-$i", repoPath = "$repo/"),
                updatedAt = now - i * 1_000L,
            )
        }
        val result = groups(listOf(chat("plain", cwd = repo, updatedAt = now - 90_000), run(0), run(1)))
        val alpha = result.single()
        assertEquals(repo, alpha.key)
        assertEquals("alpha", alpha.name)
        assertEquals(repo, alpha.path)
        assertEquals(listOf("run0", "run1", "plain"), alpha.sessions.map { it.session.id })
        assertEquals("alpha", projectNameOf(run(3).session))
    }

    @Test
    fun endedChatsOlderThanADaySitBehindShowOlder() {
        val group = groups(
            listOf(
                chat("recentEnded", status = SessionStatus.Ended, control = Control.History, updatedAt = now - 3_600_000),
                chat("oldEnded", status = SessionStatus.Ended, control = Control.History, updatedAt = now - 2 * day),
                chat("oldButLive", status = SessionStatus.Idle, updatedAt = now - 3 * day),
                chat("running", status = SessionStatus.Running, updatedAt = now - 1_000),
            ),
        ).single()
        assertEquals(listOf("running", "recentEnded", "oldButLive"), group.recent.map { it.session.id })
        assertEquals(listOf("oldEnded"), group.older.map { it.session.id })
        assertTrue(group.defaultExpanded)
        assertEquals(1, group.working)
        assertEquals(listOf("running", "recentEnded", "oldButLive"), visibleChats(group, showOlder = false, narrowed = false).map { it.session.id })
        assertEquals(4, visibleChats(group, showOlder = true, narrowed = false).size)
        assertTrue(offersShowOlder(group, narrowed = false))
        assertFalse(offersShowOlder(group, narrowed = true))
        assertEquals(4, visibleChats(group, showOlder = false, narrowed = true).size)
    }

    @Test
    fun sectionsWithOnlyHistoryStartClosedAndListTheirHistory() {
        val group = groups(
            listOf(
                chat("old1", status = SessionStatus.Ended, control = Control.History, updatedAt = now - 5 * day),
                chat("old2", status = SessionStatus.Ended, control = Control.History, updatedAt = now - 2 * day),
            ),
        ).single()
        assertFalse(group.defaultExpanded)
        assertTrue(group.recent.isEmpty())
        assertFalse(offersShowOlder(group, narrowed = false))
        assertEquals(listOf("old2", "old1"), visibleChats(group, showOlder = false, narrowed = false).map { it.session.id })
    }

    @Test
    fun filtersNarrowTheGroupsAndCountsFollowTheRules() {
        val sessions = listOf(
            chat("approval", cwd = "/w/alpha", status = SessionStatus.Running),
            chat("waiting", cwd = "/w/alpha", status = SessionStatus.Waiting, agent = Agent.Codex),
            chat("unreadDone", cwd = "/w/beta", unread = true),
            chat("unreadRunning", cwd = "/w/beta", status = SessionStatus.Running, unread = true),
            chat("staleWaiting", cwd = "/w/gamma", status = SessionStatus.Waiting, online = false),
            chat("codexIdle", cwd = "/w/gamma", agent = Agent.Codex),
        )
        val approvals = setOf("m1/approval")
        // "Needs you" is what an agent waits on: a request or a waiting session. A finished turn is new, not "needs you".
        val needsYou = groups(sessions, ChatFilter.NeedsYou, approvals = approvals)
        assertEquals(setOf("approval", "waiting"), needsYou.flatMap { g -> g.sessions.map { it.session.id } }.toSet())
        assertEquals(2, needsYou.first { it.name == "alpha" }.needsYou)
        val all = groups(sessions, approvals = approvals)
        assertEquals(1, all.first { it.name == "beta" }.fresh)
        assertEquals(0, all.first { it.name == "beta" }.needsYou)

        val working = groups(sessions, ChatFilter.Working, approvals = approvals)
        assertEquals(listOf("approval", "unreadRunning"), working.flatMap { g -> g.sessions.map { it.session.id } }.sorted())

        val codex = groups(sessions, ChatFilter.Codex)
        assertEquals(setOf("waiting", "codexIdle"), codex.flatMap { g -> g.sessions.map { it.session.id } }.toSet())

        val counts = chatCounts(sessions, approvals)
        assertEquals(ChatCounts(all = 6, needsYou = 2, working = 2, claude = 4, codex = 2), counts)
        assertEquals(2, counts[ChatFilter.NeedsYou])
        assertEquals(6, counts[ChatFilter.All])
    }

    @Test
    fun searchMatchesEveryWordAcrossTitleProjectBranchAndActivity() {
        val sessions = listOf(
            chat("t", cwd = "/w/storefront", title = "Fix flaky checkout test"),
            chat("b", cwd = "/w/infra", branch = "feat/cache-layer"),
            chat("a", cwd = "/w/notes", activity = "Ran npm test in bridge"),
        )
        fun ids(query: String) = groups(sessions, query = query).flatMap { g -> g.sessions.map { it.session.id } }.sorted()
        assertEquals(listOf("t"), ids("CHECKOUT flaky"))
        assertEquals(listOf("t"), ids("storefront"))
        assertEquals(listOf("b"), ids("cache"))
        assertEquals(listOf("a"), ids("npm bridge"))
        assertEquals(emptyList<String>(), ids("checkout infra"))
        assertEquals(listOf("a", "b", "t"), ids("   "))
    }

    @Test
    fun projectSummaryCountsChatsWorkAndAttention() {
        val group = groups(
            listOf(
                chat("r", status = SessionStatus.Running),
                chat("w", status = SessionStatus.Waiting),
                chat("i"),
            ),
        ).single()
        assertEquals("3 chats · 1 working · 1 needs you", projectSummary(group))
        val single = groups(listOf(chat("only"))).single()
        assertEquals("1 chat", projectSummary(single))
        // A turn that finished while you were away is new, not "needs you" (it used to read "1 chat · 1 needs you").
        val ready = groups(listOf(chat("done", unread = true))).single()
        assertEquals("1 chat · 1 new", projectSummary(ready))
    }

    @Test
    fun computerNamesAreValidatedLikeTheBridgeDoes() {
        assertEquals(NameCheck.Empty, checkComputerName("   ", "Box"))
        assertEquals(NameCheck.Unchanged, checkComputerName("  Box ", "Box"))
        assertEquals(NameCheck.Ok("Mac Studio"), checkComputerName(" Mac\n\tStudio ", "Box"))
        assertEquals(NameCheck.Ok("Lab box"), checkComputerName("Lab\u0007 box", "Box"))
        assertEquals(NameCheck.TooLong(65), checkComputerName("x".repeat(65), "Box"))
        assertEquals(NameCheck.Ok("x".repeat(64)), checkComputerName("x".repeat(64), "Box"))
        // An emoji is one character, not two UTF-16 units.
        val emoji = "🚀".repeat(64)
        assertEquals(NameCheck.Ok(emoji), checkComputerName(emoji, "Box"))
        assertEquals("Use Box’s own name", ownNameLabel("Box"))
    }

    @Test
    fun subtitleDescribesTheLink() {
        assertEquals("Online · 7 ms · LAN", computerSubtitle(machine(LinkState.Online, latency = 7, host = "192.168.1.20"), now))
        assertEquals("Online", computerSubtitle(machine(LinkState.Online), now))
        assertEquals("Connecting…", computerSubtitle(machine(LinkState.Connecting), now))
        assertTrue(computerSubtitle(machine(LinkState.Offline, lastSeen = now - 60_000), now).startsWith("Offline since "))
        assertEquals("This phone was removed", computerSubtitle(machine(LinkState.Unauthorized), now))
        assertEquals("Identity changed", computerSubtitle(machine(LinkState.Error, error = "Certificate fingerprint mismatch"), now))
        assertEquals("Can't connect", computerSubtitle(machine(LinkState.Error, error = "timeout"), now))
    }
}
