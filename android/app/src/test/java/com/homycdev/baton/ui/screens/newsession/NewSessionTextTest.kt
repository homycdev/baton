package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.repo.BatonException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewSessionTextTest {

    @Test
    fun breadcrumbsCollapseTheHomeFolder() {
        assertEquals(
            listOf(Crumb("~", "/Users/me"), Crumb("code", "/Users/me/code"), Crumb("baton", "/Users/me/code/baton")),
            breadcrumbs("/Users/me/code/baton"),
        )
        assertEquals(listOf(Crumb("~", "/home/dev")), breadcrumbs("/home/dev/"))
        assertEquals(listOf(Crumb("/", "/"), Crumb("opt", "/opt"), Crumb("src", "/opt/src")), breadcrumbs("/opt/src"))
        assertEquals(listOf(Crumb("/", "/")), breadcrumbs("/"))
        assertEquals(emptyList<Crumb>(), breadcrumbs(""))
    }

    @Test
    fun breadcrumbsHandleWindowsPaths() {
        assertEquals(
            listOf(Crumb("~", "C:\\Users\\me"), Crumb("src", "C:\\Users\\me\\src")),
            breadcrumbs("C:\\Users\\me\\src"),
        )
        assertEquals(listOf(Crumb("D:", "D:\\"), Crumb("work", "D:\\work")), breadcrumbs("D:/work"))
    }

    @Test
    fun parentPathWalksUpAndStopsAtRoots() {
        assertEquals("/Users/me/code", parentPath("/Users/me/code/baton"))
        assertEquals("/Users/me/code", parentPath("/Users/me/code/baton/"))
        assertEquals("/", parentPath("/opt"))
        assertNull(parentPath("/"))
        assertEquals("C:\\", parentPath("C:\\src"))
        assertNull(parentPath("C:\\"))
    }

    @Test
    fun fullAutoModesAreRecognised() {
        assertTrue(isFullAuto("bypassPermissions"))
        assertTrue(isFullAuto("never"))
        assertTrue(isFullAuto("custom", "Full auto"))
        assertFalse(isFullAuto("default", "Ask"))
        assertFalse(isFullAuto(null))
    }

    @Test
    fun projectsAreSortedAndFiltered() {
        val projects = listOf(
            Project(path = "/Users/me/code/api", name = "api", lastUsed = 10),
            Project(path = "/Users/me/code/baton", name = "baton", lastUsed = 30),
            Project(path = "/Users/me/site", name = "site", lastUsed = 20),
        )
        assertEquals(listOf("baton", "site", "api"), filterProjects(projects, "").map { it.name })
        assertEquals(listOf("baton", "api"), filterProjects(projects, "code").map { it.name })
        assertEquals(listOf("site"), filterProjects(projects, " SITE ").map { it.name })
    }

    @Test
    fun folderNamesAndEffortLabels() {
        assertEquals("baton", folderName("/Users/me/code/baton/"))
        assertEquals("src", folderName("C:\\Users\\me\\src"))
        assertEquals("Extra high", effortLabel("xhigh"))
        assertEquals("Medium", effortLabel("medium"))
    }

    @Test
    fun startErrorsAreExplained() {
        val missing = describeStartError(BatonException("bad_request", "Folder does not exist: /x"), Agent.Claude, "Studio")
        assertTrue(missing.message.contains("doesn't exist"))
        val notInstalled = describeStartError(BatonException("agent_unavailable", "codex is not installed on this computer"), Agent.Codex, "Studio")
        assertEquals("codex is not installed on this computer", notInstalled.message)
        assertEquals("codex", notInstalled.command)
        val signIn = describeStartError(BatonException("agent_unavailable", "Not logged in"), Agent.Claude, "Studio")
        assertTrue(signIn.message.contains("signed in"))
        val other = describeStartError(IllegalStateException("boom"), Agent.Claude, "Studio")
        assertEquals("boom", other.message)
    }

    @Test
    fun effortPhrasesAndNoneStartedMessage() {
        assertEquals("High effort", effortPhrase("high"))
        assertEquals("Extra high effort", effortPhrase("xhigh"))
        val message = noneStartedMessage(
            listOf(
                RunFailure(Agent.Claude, "Studio", "baton isn't a git repository"),
                RunFailure(Agent.Codex, "Air", null),
            ),
        )
        assertEquals(
            "None of the runs started.\n" +
                "Run 1, Claude on Studio: baton isn't a git repository\n" +
                "Run 2, Codex on Air: didn't start",
            message,
        )
    }

    @Test
    fun samePathIgnoresATrailingSeparator() {
        assertTrue(samePath("/Users/me/code/baton", "/Users/me/code/baton/"))
        assertTrue(samePath("/", "/"))
        assertFalse(samePath("/Users/me/code/baton", "/Users/me/code/bat"))
        assertFalse(samePath(null, "/x"))
    }

    @Test
    fun theChosenProjectIsAlwaysListed() {
        val projects = (1..8).map { Project(path = "/w/p$it", name = "p$it", lastUsed = 100L - it) }
        // In the first five already: unchanged.
        assertEquals(projects.take(5), visibleProjects(projects, "/w/p2", showAll = false, limit = 5))
        // Further down: moves to the top, the list stays five long.
        assertEquals(
            listOf("p7", "p1", "p2", "p3", "p4"),
            visibleProjects(projects, "/w/p7/", showAll = false, limit = 5).map { it.name },
        )
        // Not a listed project (a browsed folder) or nothing chosen: the first five.
        assertEquals(projects.take(5), visibleProjects(projects, "/elsewhere", showAll = false, limit = 5))
        assertEquals(projects.take(5), visibleProjects(projects, null, showAll = false, limit = 5))
        assertEquals(projects, visibleProjects(projects, "/w/p7", showAll = true, limit = 5))
    }
}
