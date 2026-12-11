package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import org.junit.Assert.assertEquals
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
        assertEquals(listOf("time:u1", "u1", "explore:r1", "e1", "r3", "a1"), rows.map { it.key })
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
}
