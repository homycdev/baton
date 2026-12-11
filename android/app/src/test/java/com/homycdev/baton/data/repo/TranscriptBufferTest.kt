package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptBufferTest {

    private fun item(id: String, ts: Long, text: String? = id, kind: ItemKind = ItemKind.Assistant) =
        TranscriptItem(id = id, kind = kind, ts = ts, text = text)

    private fun tool(id: String, ts: Long, output: String? = null) = TranscriptItem(
        id = id,
        kind = ItemKind.Tool,
        ts = ts,
        tool = ToolCall(name = "Bash", kind = ToolKind.Shell, status = ToolStatus.Running, output = output),
    )

    private fun TranscriptBuffer.ids() = snapshot().map { it.id }

    @Test
    fun addedItemsAppendInArrivalOrder() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 10), isNew = true)
        buffer.upsert(item("b", 30), isNew = true)
        buffer.upsert(item("c", 20), isNew = true) // arrival order wins for added items
        assertEquals(listOf("a", "b", "c"), buffer.ids())
    }

    @Test
    fun updatedReplacesInPlace() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 1), item("b", 2), item("c", 3)), cursor = null)
        buffer.upsert(item("b", 2, text = "edited"), isNew = false)
        val snapshot = buffer.snapshot()
        assertEquals(listOf("a", "b", "c"), snapshot.map { it.id })
        assertEquals("edited", snapshot[1].text)
    }

    @Test
    fun deltasAppendTextAndSnapshotsStayImmutable() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 1, text = "Hel"), isNew = true)
        assertEquals(TranscriptBuffer.DeltaResult.Applied, buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, "lo", 0))
        val first = buffer.snapshot()
        assertEquals("Hello", first.single().text)
        buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, ", world", 0)
        assertEquals("Hello", first.single().text) // earlier snapshot unchanged
        assertEquals("Hello, world", buffer.snapshot().single().text)
    }

    @Test
    fun emptyDeltaIsIgnored() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 1, text = "x"), isNew = true)
        assertEquals(TranscriptBuffer.DeltaResult.Ignored, buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, "", 0))
        assertEquals("x", buffer.snapshot().single().text)
    }

    @Test
    fun manyDeltasProduceTheFullText() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 1, text = ""), isNew = true)
        val expected = StringBuilder()
        repeat(20_000) { i ->
            val chunk = "w$i "
            expected.append(chunk)
            buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, chunk, 0)
            if (i % 1_000 == 0) buffer.snapshot() // periodic snapshots as the repository publishes them
        }
        assertEquals(expected.toString(), buffer.snapshot().single().text)
    }

    @Test
    fun deltaForUnknownItemCreatesStreamingPlaceholderThatTheUpdateReplaces() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 1), isNew = true)
        assertEquals(TranscriptBuffer.DeltaResult.Created, buffer.appendDelta("b", TranscriptBuffer.FIELD_TEXT, "Hi", 99))
        buffer.appendDelta("b", TranscriptBuffer.FIELD_TEXT, " there", 99)
        val placeholder = buffer.snapshot().last()
        assertEquals("b", placeholder.id)
        assertEquals("Hi there", placeholder.text)
        assertEquals(true, placeholder.streaming)
        assertEquals(ItemKind.Assistant, buffer.kindOf("b"))

        buffer.upsert(TranscriptItem(id = "b", kind = ItemKind.Assistant, ts = 5, text = "Hi there!", streaming = false), isNew = false)
        val final = buffer.snapshot()
        assertEquals(listOf("a", "b"), final.map { it.id })
        assertEquals("Hi there!", final.last().text)
        assertEquals(false, final.last().streaming)
    }

    @Test
    fun updateDiscardsPendingDeltaText() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 1, text = "Hel"), isNew = true)
        buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, "lo", 0)
        buffer.upsert(item("a", 1, text = "Hello."), isNew = false) // complete text from the bridge
        assertEquals("Hello.", buffer.snapshot().single().text)
        buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, " More", 0)
        assertEquals("Hello. More", buffer.snapshot().single().text)
    }

    @Test
    fun outputDeltasAppendToToolOutput() {
        val buffer = TranscriptBuffer()
        buffer.upsert(tool("t", 1, output = "line1\n"), isNew = true)
        assertEquals(TranscriptBuffer.DeltaResult.Applied, buffer.appendDelta("t", TranscriptBuffer.FIELD_OUTPUT, "line2\n", 0))
        assertEquals("line1\nline2\n", buffer.snapshot().single().tool?.output)
    }

    @Test
    fun outputDeltaForUnknownOrNonToolItemIsIgnored() {
        val buffer = TranscriptBuffer()
        buffer.upsert(item("a", 1), isNew = true)
        assertEquals(TranscriptBuffer.DeltaResult.Ignored, buffer.appendDelta("missing", TranscriptBuffer.FIELD_OUTPUT, "x", 0))
        assertEquals(TranscriptBuffer.DeltaResult.Ignored, buffer.appendDelta("a", TranscriptBuffer.FIELD_OUTPUT, "x", 0))
        assertEquals(listOf("a"), buffer.ids())
        assertEquals("a", buffer.snapshot().single().text)
    }

    @Test
    fun streamedToolOutputKeepsOnlyTheTail() {
        val buffer = TranscriptBuffer()
        buffer.upsert(tool("t", 1, output = ""), isNew = true)
        val chunk = "x".repeat(10_000)
        repeat(10) { buffer.appendDelta("t", TranscriptBuffer.FIELD_OUTPUT, chunk, 0) }
        buffer.appendDelta("t", TranscriptBuffer.FIELD_OUTPUT, "END", 0)
        val output = buffer.snapshot().single().tool?.output.orEmpty()
        assertEquals(TranscriptBuffer.MAX_OUTPUT_CHARS, output.length)
        assertTrue(output.endsWith("END"))
    }

    @Test
    fun outOfOrderUpdateBeforeAddDoesNotDuplicate() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 10), item("c", 30)), cursor = null)
        // item.updated for an item we haven't seen yet: placed by timestamp…
        buffer.upsert(item("b", 20, text = "v2"), isNew = false)
        assertEquals(listOf("a", "b", "c"), buffer.ids())
        // …and the late item.added replaces it in place instead of appending a duplicate.
        buffer.upsert(item("b", 20, text = "v1"), isNew = true)
        assertEquals(listOf("a", "b", "c"), buffer.ids())
        assertEquals("v1", buffer.snapshot()[1].text)
    }

    @Test
    fun updateWithEqualTimestampGoesAfterExistingItems() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 10), item("b", 20), item("c", 30)), cursor = null)
        buffer.upsert(item("x", 20), isNew = false)
        assertEquals(listOf("a", "b", "x", "c"), buffer.ids())
        buffer.upsert(item("y", 99), isNew = false)
        assertEquals(listOf("a", "b", "x", "c", "y"), buffer.ids())
        assertTrue(buffer.contains("y"))
    }

    @Test
    fun updateForHistoryThatIsNotLoadedIsIgnored() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("m", 100), item("n", 200)), cursor = "older")
        assertFalse(buffer.upsert(item("old", 50), isNew = false))
        assertEquals(listOf("m", "n"), buffer.ids())
        // Without a cursor the beginning is loaded, so the item belongs at the front.
        val complete = TranscriptBuffer()
        complete.replaceAll(listOf(item("m", 100), item("n", 200)), cursor = null)
        assertTrue(complete.upsert(item("old", 50), isNew = false))
        assertEquals(listOf("old", "m", "n"), complete.ids())
    }

    @Test
    fun replaceAllDeduplicatesKeepingFirstPositionAndLastContent() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 1, "a1"), item("b", 2), item("a", 1, "a2")), cursor = "c1")
        val snapshot = buffer.snapshot()
        assertEquals(listOf("a", "b"), snapshot.map { it.id })
        assertEquals("a2", snapshot[0].text)
        assertEquals("c1", buffer.olderCursor)
    }

    @Test
    fun prependOlderSkipsItemsAlreadyLoaded() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("c", 3), item("d", 4)), cursor = "page2")
        buffer.prependOlder(listOf(item("a", 1), item("b", 2), item("c", 3, "dup")), cursor = null)
        val snapshot = buffer.snapshot()
        assertEquals(listOf("a", "b", "c", "d"), snapshot.map { it.id })
        assertEquals("c", snapshot[2].text) // the loaded copy is kept
        assertNull(buffer.olderCursor)
        // The index follows the shift: a delta still lands on the right item.
        buffer.appendDelta("d", TranscriptBuffer.FIELD_TEXT, "!", 0)
        assertEquals("d!", buffer.snapshot()[3].text)
    }

    @Test
    fun mergeReloadKeepsOlderPagesWhenTheTailOverlaps() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("c", 3), item("d", 4), item("e", 5)), cursor = "p2")
        buffer.prependOlder(listOf(item("a", 1), item("b", 2)), cursor = null) // user scrolled up
        // Reconnect: the bridge returns the latest tail (d, e updated, f new) with its own cursor.
        buffer.mergeReload(listOf(item("d", 4), item("e", 5, "e2"), item("f", 6)), freshCursor = "tail")
        val snapshot = buffer.snapshot()
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), snapshot.map { it.id })
        assertEquals("e2", snapshot[4].text)
        assertNull(buffer.olderCursor) // older pages already loaded: keep our cursor
    }

    @Test
    fun mergeReloadAtTheFirstItemTakesTheFreshCursor() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 1), item("b", 2)), cursor = "stale")
        buffer.mergeReload(listOf(item("a", 1), item("b", 2), item("c", 3)), freshCursor = null)
        assertEquals(listOf("a", "b", "c"), buffer.ids())
        assertNull(buffer.olderCursor)
    }

    @Test
    fun mergeReloadWithoutOverlapReplacesEverything() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 1), item("b", 2)), cursor = null)
        buffer.mergeReload(listOf(item("x", 10), item("y", 11)), freshCursor = "more")
        assertEquals(listOf("x", "y"), buffer.ids())
        assertEquals("more", buffer.olderCursor)
    }

    @Test
    fun mergeReloadMaterializesPendingDeltasFirst() {
        val buffer = TranscriptBuffer()
        buffer.replaceAll(listOf(item("a", 1, "x"), item("b", 2, "y")), cursor = null)
        buffer.appendDelta("a", TranscriptBuffer.FIELD_TEXT, "z", 0)
        buffer.mergeReload(listOf(item("b", 2, "y2")), freshCursor = "c")
        val snapshot = buffer.snapshot()
        assertEquals(listOf("a", "b"), snapshot.map { it.id })
        assertEquals("xz", snapshot[0].text)
        assertEquals("y2", snapshot[1].text)
    }
}
