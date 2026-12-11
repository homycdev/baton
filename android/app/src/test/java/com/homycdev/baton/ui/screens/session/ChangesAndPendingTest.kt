package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangesAndPendingTest {

    private val t0 = 1_700_000_000_000L

    private fun change(id: String, path: String?, ts: Long, kind: ToolKind = ToolKind.Edit, diff: String? = DIFF, input: String? = null, status: ToolStatus = ToolStatus.Ok, title: String = "Edit $path") =
        TranscriptItem(
            id = id,
            kind = ItemKind.Tool,
            ts = ts,
            tool = ToolCall(name = kind.name, kind = kind, title = title, status = status, diff = diff, input = input, path = path),
        )

    private fun user(id: String, text: String, via: MessageVia? = null) = TranscriptItem(id = id, kind = ItemKind.User, ts = t0, text = text, via = via)

    // ---------------------------------------------------------------------------- changes

    @Test
    fun changesAreGroupedByFileNewestFirst() {
        val items = listOf(
            change("e1", "src/a.kt", t0),
            change("e2", "src/b.kt", t0 + 1_000),
            change("e3", "src/a.kt", t0 + 2_000),
            change("w1", "docs/new.md", t0 + 3_000, kind = ToolKind.Write, diff = null, input = "# Title\nLine\n"),
            change("x", "src/c.kt", t0 + 4_000, status = ToolStatus.Denied),
        )
        val files = ChangesModel.collect(items)
        assertEquals(listOf("docs/new.md", "src/a.kt", "src/b.kt"), files.map { it.path })
        val a = files[1]
        assertEquals(listOf("e1", "e3"), a.edits.map { it.itemId })
        assertEquals(4, a.added)
        assertEquals(2, a.removed)
        assertEquals("a.kt", a.name)
        assertEquals("src", a.folder)
        assertTrue(files[0].created)
        assertEquals(2, files[0].added)
        assertEquals(3, ChangesModel.changedFiles(items))
        assertEquals("3 files · +8 −3", ChangesModel.summary(files))
    }

    @Test
    fun oneTurnOnly() {
        val items = listOf(change("e1", "src/a.kt", t0), change("e2", "src/b.kt", t0 + 1_000))
        assertEquals(listOf("src/b.kt"), ChangesModel.collect(items, onlyIds = setOf("e2")).map { it.path })
    }

    @Test
    fun pathFallsBackOnTheDiffHeaderThenTheTitle() {
        val withHeader = ToolCall(kind = ToolKind.Edit, title = "Edit", diff = "--- a/x/y.kt\n+++ b/x/y.kt\n@@ -1 +1 @@\n-a\n+b\n")
        assertEquals("x/y.kt", ChangesModel.pathOf(withHeader))
        assertEquals("README.md", ChangesModel.pathOf(ToolCall(kind = ToolKind.Write, title = "Write README.md")))
    }

    // ---------------------------------------------------------------------------- pending messages

    private fun pending(id: Long, text: String, known: Set<String> = emptySet(), state: PendingState = PendingState.Sent) =
        PendingMessage(id = id, text = text, createdAt = t0, state = state, knownUserIds = known)

    @Test
    fun aMessageLeavesWhenItsEchoArrives() {
        val p = listOf(pending(1, "Run the  tests"), pending(2, "Then commit"))
        val items = listOf(user("u1", "Run the tests\n"))
        val left = PendingMessages.reconcile(p, items)
        assertEquals(listOf(2L), left.map { it.id })
    }

    @Test
    fun olderMessagesWithTheSameTextDontCount() {
        val p = listOf(pending(1, "Continue", known = setOf("old")))
        val items = listOf(user("old", "Continue"))
        assertSame(p, PendingMessages.reconcile(p, items))
        val echoed = PendingMessages.reconcile(p, items + user("new", "Continue"))
        assertTrue(echoed.isEmpty())
    }

    @Test
    fun eachEchoMatchesOneMessage() {
        val p = listOf(pending(1, "Yes"), pending(2, "Yes"))
        val left = PendingMessages.reconcile(p, listOf(user("u1", "Yes")))
        assertEquals(listOf(2L), left.map { it.id })
    }

    @Test
    fun notesAndFailedMessages() {
        // A note delivered from Baton may be wrapped by the bridge; long texts match inside it.
        val note = listOf(pending(1, "Keep the tone warm, please"))
        assertTrue(PendingMessages.reconcile(note, listOf(user("n", "[from Baton] Keep the tone warm, please", MessageVia.Nudge))).isEmpty())
        // A failed message waits for Retry or Edit even if the same text shows up.
        val failed = listOf(pending(1, "Ship it", state = PendingState.Failed))
        assertEquals(1, PendingMessages.reconcile(failed, listOf(user("u", "Ship it"))).size)
        assertFalse(PendingMessages.userIds(listOf(user("u", "x"), change("e", "a", t0))).contains("e"))
    }

    private companion object {
        val DIFF = """
            @@ -1,2 +1,3 @@
             keep
            -old
            +new
            +more
        """.trimIndent() + "\n"
    }
}
