package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptRowsTest {

    private val t0 = 1_700_000_000_000L

    private fun tool(id: String, kind: ToolKind, ts: Long, status: ToolStatus = ToolStatus.Ok) =
        TranscriptItem(id = id, kind = ItemKind.Tool, ts = ts, tool = ToolCall(name = kind.name, kind = kind, title = id, status = status))

    private fun item(id: String, kind: ItemKind, ts: Long, text: String = id, streaming: Boolean? = null) =
        TranscriptItem(id = id, kind = kind, ts = ts, text = text, streaming = streaming)

    @Test
    fun groupsConsecutiveExplorationTools() {
        val rows = TranscriptRows.build(
            listOf(
                item("u1", ItemKind.User, t0),
                tool("r1", ToolKind.Read, t0 + 1_000),
                tool("r2", ToolKind.Read, t0 + 2_000),
                tool("s1", ToolKind.Search, t0 + 3_000, ToolStatus.Running),
                tool("e1", ToolKind.Edit, t0 + 4_000),
                tool("r3", ToolKind.Read, t0 + 5_000),
                item("a1", ItemKind.Assistant, t0 + 6_000),
            ),
        )
        // The group keeps its first call's key, so the row doesn't flicker when a second call joins it.
        assertEquals(listOf("time:u1", "u1", "r1", "e1", "r3", "a1"), rows.map { it.key })
        val explore = rows[2] as TranscriptRow.Explore
        assertEquals(2, explore.files)
        assertEquals(1, explore.searches)
        assertTrue(explore.running)
        assertTrue(rows[4] is TranscriptRow.Tool)
    }

    @Test
    fun timeHeadersOnLongGaps() {
        val rows = TranscriptRows.build(
            listOf(
                item("a", ItemKind.User, t0),
                item("b", ItemKind.Assistant, t0 + 60_000),
                item("c", ItemKind.User, t0 + 60_000 + TranscriptRows.TIME_GAP_MS + 1),
            ),
        )
        assertEquals(listOf("time:a", "a", "b", "time:c", "c"), rows.map { it.key })
    }

    @Test
    fun reasoningDuration() {
        val rows = TranscriptRows.build(
            listOf(
                item("think", ItemKind.Reasoning, t0),
                item("answer", ItemKind.Assistant, t0 + 12_000),
                item("think2", ItemKind.Reasoning, t0 + 13_000, streaming = true),
            ),
        )
        assertEquals(12_000L, (rows[1] as TranscriptRow.Reasoning).durationMs)
        assertNull((rows[3] as TranscriptRow.Reasoning).durationMs)
    }

    @Test
    fun toolItemWithoutCallBecomesSystemRow() {
        val rows = TranscriptRows.build(listOf(TranscriptItem(id = "x", kind = ItemKind.Tool, ts = 0)))
        assertTrue(rows.single() is TranscriptRow.System)
    }

    @Test
    fun exploreLabels() {
        assertEquals("Explored 3 files · 2 searches", TranscriptRows.exploreLabel(3, 2))
        assertEquals("Explored 1 file", TranscriptRows.exploreLabel(1, 0))
        assertEquals("Ran 1 search", TranscriptRows.exploreLabel(0, 1))
    }

    @Test
    fun toolsInCurrentTurn() {
        val items = listOf(
            tool("old", ToolKind.Shell, t0),
            item("u", ItemKind.User, t0 + 10_000),
            tool("t1", ToolKind.Shell, t0 + 11_000),
            tool("t2", ToolKind.Edit, t0 + 12_000),
        )
        assertEquals(2, TranscriptRows.toolsInTurn(items, t0 + 10_000))
        assertEquals(0, TranscriptRows.toolsInTurn(items, null))
    }

    @Test
    fun reuseKeepsIdentityOfUnchangedRows() {
        val a = item("a", ItemKind.User, t0)
        val b = item("b", ItemKind.Assistant, t0 + 1_000, text = "Hel", streaming = true)
        val first = TranscriptRows.build(listOf(a, b))
        val second = TranscriptRows.reuse(first, TranscriptRows.build(listOf(a, b.copy(text = "Hello"))))
        assertTrue(first[1] === second[1]) // "a" unchanged (index 0 is the time header)
        assertTrue(first[2] !== second[2])
        val third = TranscriptRows.reuse(second, TranscriptRows.build(listOf(a, b.copy(text = "Hello"))))
        assertTrue(third === second)
    }

    @Test
    fun duplicateIdsGetUniqueKeys() {
        val rows = TranscriptRows.build(
            listOf(
                item("x", ItemKind.User, t0),
                item("x", ItemKind.Assistant, t0 + 1_000),
                item("x", ItemKind.Assistant, t0 + 2_000),
            ),
        )
        val keys = rows.map { it.key }
        assertEquals(listOf("time:x", "x", "x#2", "x#3"), keys)
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun exploreGroupKeepsKeyWhenItGrows() {
        val one = TranscriptRows.build(listOf(tool("r1", ToolKind.Read, t0)))
        val two = TranscriptRows.build(listOf(tool("r1", ToolKind.Read, t0), tool("r2", ToolKind.Read, t0 + 1_000)))
        assertEquals("r1", one.last().key)
        assertTrue(one.last() is TranscriptRow.Tool)
        assertEquals("r1", two.last().key)
        assertTrue(two.last() is TranscriptRow.Explore)
    }

    @Test
    fun firstTimeHeaderIsSkippedWhenTheFooterShowsTheStart() {
        val items = listOf(item("a", ItemKind.User, t0 + 5_000), item("b", ItemKind.Assistant, t0 + 6_000))
        assertEquals(listOf("time:a", "a", "b"), TranscriptRows.build(items).map { it.key })
        assertEquals(listOf("a", "b"), TranscriptRows.build(items, sessionStart = t0).map { it.key })
        // A first item long after the start still gets its own header.
        val late = listOf(item("a", ItemKind.User, t0 + TranscriptRows.TIME_GAP_MS + 60_000))
        assertEquals(listOf("time:a", "a"), TranscriptRows.build(late, sessionStart = t0).map { it.key })
    }

    private fun edit(id: String, path: String, ts: Long, diff: String = "@@ -1,2 +1,3 @@\n a\n-b\n+c\n+d\n", status: ToolStatus = ToolStatus.Ok) =
        TranscriptItem(
            id = id,
            kind = ItemKind.Tool,
            ts = ts,
            tool = ToolCall(name = "Edit", kind = ToolKind.Edit, title = "Edit $path", status = status, diff = diff, path = path),
        )

    @Test
    fun finishedTurnsThatChangedFilesGetASummary() {
        val items = listOf(
            item("u1", ItemKind.User, t0),
            edit("e1", "src/a.kt", t0 + 1_000),
            edit("e2", "src/a.kt", t0 + 2_000),
            edit("e3", "src/b.kt", t0 + 3_000),
            item("a1", ItemKind.Assistant, t0 + 65_000),
            item("u2", ItemKind.User, t0 + 70_000),
            item("a2", ItemKind.Assistant, t0 + 71_000),
        )
        val rows = TranscriptRows.build(items, lastTurnOpen = false)
        val ends = rows.filterIsInstance<TranscriptRow.TurnEnd>()
        assertEquals(1, ends.size) // the second turn changed nothing
        val end = ends.single()
        assertEquals("turn:a1", end.key)
        assertEquals(listOf("e1", "e2", "e3"), end.editIds)
        assertEquals(2, end.files)
        assertEquals(6, end.added)
        assertEquals(3, end.removed)
        assertEquals(65_000L, end.durationMs)
        // It sits right after the turn's last item.
        assertEquals("turn:a1", rows[rows.indexOfFirst { it.key == "a1" } + 1].key)
    }

    @Test
    fun runningTurnHasNoSummaryYetAndQueuedMessagesDontSplitTurns() {
        val items = listOf(
            item("u1", ItemKind.User, t0),
            edit("e1", "src/a.kt", t0 + 1_000),
            TranscriptItem(id = "q", kind = ItemKind.User, ts = t0 + 2_000, text = "also this", via = MessageVia.Queued),
            edit("e2", "src/b.kt", t0 + 3_000),
        )
        assertTrue(TranscriptRows.build(items, lastTurnOpen = true).none { it is TranscriptRow.TurnEnd })
        val closed = TranscriptRows.build(items, lastTurnOpen = false).filterIsInstance<TranscriptRow.TurnEnd>()
        assertEquals(listOf("e1", "e2"), closed.single().editIds)
    }

    private fun nudge(id: String, ts: Long, turnId: String? = null) =
        TranscriptItem(id = id, kind = ItemKind.User, ts = ts, text = "Use the word computer", via = MessageVia.Nudge, from = "Baton", turnId = turnId)

    @Test
    fun aNudgeToAnAgentThatFinishedStartsItsOwnTurn() {
        // The edit turn took 2 minutes; 30 minutes later a nudge gets a one-line reply.
        val items = listOf(
            item("u1", ItemKind.User, t0),
            edit("e1", "pricing-faq.mdx", t0 + 30_000),
            item("a1", ItemKind.Assistant, t0 + 120_000),
            nudge("n1", t0 + 1_920_000),
            item("a2", ItemKind.Assistant, t0 + 1_925_000),
        )
        val rows = TranscriptRows.build(items, lastTurnOpen = false)
        val end = rows.filterIsInstance<TranscriptRow.TurnEnd>().single()
        // The summary stays under its own turn, with its own duration; the nudge's reply changed nothing.
        assertEquals("turn:a1", end.key)
        assertEquals(120_000L, end.durationMs)
        assertEquals(listOf("e1"), end.editIds)
        assertEquals("turn:a1", rows[rows.indexOfFirst { it.key == "a1" } + 1].key)
    }

    @Test
    fun aNudgeDeliveredBetweenToolCallsStaysInTheRunningTurn() {
        val items = listOf(
            item("u1", ItemKind.User, t0),
            edit("e1", "src/a.kt", t0 + 1_000),
            nudge("n1", t0 + 2_000),
            edit("e2", "src/b.kt", t0 + 3_000),
            item("a1", ItemKind.Assistant, t0 + 4_000),
        )
        val end = TranscriptRows.build(items, lastTurnOpen = false).filterIsInstance<TranscriptRow.TurnEnd>().single()
        assertEquals(listOf("e1", "e2"), end.editIds)
        assertEquals("turn:a1", end.key)
        // While the agent is still writing its message, a nudge joins the turn too.
        val streaming = listOf(
            item("u1", ItemKind.User, t0),
            edit("e1", "src/a.kt", t0 + 1_000),
            item("a1", ItemKind.Assistant, t0 + 2_000, streaming = true),
            nudge("n1", t0 + 3_000),
        )
        assertTrue(TranscriptRows.build(streaming, lastTurnOpen = false).filterIsInstance<TranscriptRow.TurnEnd>().single().editIds == listOf("e1"))
    }

    @Test
    fun turnIdsDecideWhenTheBridgeSendsThem() {
        val sameTurn = listOf(
            item("u1", ItemKind.User, t0).copy(turnId = "t1"),
            edit("e1", "src/a.kt", t0 + 1_000).copy(turnId = "t1"),
            item("a1", ItemKind.Assistant, t0 + 2_000).copy(turnId = "t1"),
            nudge("n1", t0 + 3_000, turnId = "t1"),
            edit("e2", "src/b.kt", t0 + 4_000).copy(turnId = "t1"),
        )
        assertEquals(listOf("e1", "e2"), TranscriptRows.build(sameTurn, lastTurnOpen = false).filterIsInstance<TranscriptRow.TurnEnd>().single().editIds)
    }

    @Test
    fun deniedOrFailedEditsChangeNothing() {
        val items = listOf(
            item("u1", ItemKind.User, t0),
            edit("e1", "src/a.kt", t0 + 1_000, status = ToolStatus.Denied),
            edit("e2", "src/a.kt", t0 + 2_000, status = ToolStatus.Error),
        )
        assertFalse(TranscriptRows.build(items, lastTurnOpen = false).any { it is TranscriptRow.TurnEnd })
    }

    @Test
    fun notesGoAfterTheItemTheyFollow() {
        val a = item("a", ItemKind.User, t0)
        val b = item("b", ItemKind.Assistant, t0 + 1_000)
        val note1 = item("n1", ItemKind.System, t0 + 2_000)
        val note2 = item("n2", ItemKind.System, t0 + 3_000)
        val merged = TranscriptRows.withNotes(listOf(a, b), listOf("a" to note1, "gone" to note2))
        assertEquals(listOf("a", "n1", "b", "n2"), merged.map { it.id })
        val same = listOf(a, b)
        assertTrue(TranscriptRows.withNotes(same, emptyList()) === same)
    }
}
