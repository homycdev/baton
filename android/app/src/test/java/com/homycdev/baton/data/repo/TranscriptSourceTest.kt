package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.store.TranscriptCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptSourceTest {

    private fun item(id: String, text: String = id) = TranscriptItem(id = id, kind = ItemKind.Assistant, ts = 1, text = text)

    private fun disk(vararg ids: String, cursor: String? = "old-cursor", truncated: Boolean = false) = TranscriptCopy(
        machineId = "m1", sessionId = "s1", savedAt = 500, items = ids.map { item(it, "saved $it") }, cursor = cursor, truncated = truncated,
    )

    private fun TranscriptBuffer.ids() = snapshot().map { it.id }

    @Test
    fun aCopyFromDiskFillsAnEmptyTranscriptUntilTheComputerAnswers() {
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        assertTrue(source.seedFromDisk(buffer, disk("a", "b", "c")))
        assertEquals(listOf("a", "b", "c"), buffer.ids())
        assertEquals(500L, source.savedAt)
        assertFalse(source.live)
        // Its old cursor is never used to page: the computer's transcript brings older items.
        assertNull(source.pagingCursor(buffer))
        assertTrue(source.hasMore(buffer))
        assertTrue(source.olderNeedsComputer)
    }

    @Test
    fun aStaleCopyNeverOverwritesLiveData() {
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        source.applyLive(buffer, listOf(item("x"), item("y")), cursor = "live")
        // The disk read finished after the computer answered: ignored.
        assertFalse(source.seedFromDisk(buffer, disk("a", "b")))
        assertEquals(listOf("x", "y"), buffer.ids())
        assertNull(source.savedAt)
        assertEquals("live", source.pagingCursor(buffer))
        // Nor does a copy land on items that are already there.
        val other = TranscriptBuffer().apply { upsert(item("z"), isNew = true) }
        assertFalse(TranscriptSource().seedFromDisk(other, disk("a")))
        assertEquals(listOf("z"), other.ids())
    }

    @Test
    fun liveDataReplacesACopyFromDiskWhole() {
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        source.seedFromDisk(buffer, disk("a", "b", "c", "d"))
        // The computer's newest page overlaps the copy: nothing of the copy survives, not even the items before.
        source.applyLive(buffer, listOf(item("c", "live c"), item("d", "live d"), item("e")), cursor = "before-c")
        assertEquals(listOf("c", "d", "e"), buffer.ids())
        assertEquals("live c", buffer.snapshot().first().text)
        assertTrue(source.live)
        assertNull(source.savedAt)
        assertEquals("before-c", source.pagingCursor(buffer))
        assertFalse(source.olderNeedsComputer)
    }

    @Test
    fun liveDataMergesIntoACopyFromThisRun() {
        // Closed a minute ago with an older page loaded (same bridge, same cursors): that page stays.
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        source.seedFromMemory(
            buffer,
            TranscriptSource.MemoryCopy(listOf(item("a"), item("b"), item("c")), cursor = "before-a", savedAt = 900, fromDisk = false, truncated = false),
        )
        assertEquals(900L, source.savedAt)
        assertEquals("before-a", source.pagingCursor(buffer))
        source.applyLive(buffer, listOf(item("b", "live b"), item("c"), item("d")), cursor = "before-b")
        assertEquals(listOf("a", "b", "c", "d"), buffer.ids())
        assertEquals("live b", buffer.snapshot()[1].text)
        assertEquals("before-a", source.pagingCursor(buffer))
        assertNull(source.savedAt)
    }

    @Test
    fun aDiskCopyKeptInMemoryStaysADiskCopy() {
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        source.seedFromDisk(buffer, disk("a", "b"))
        val kept = source.memoryCopy(buffer, now = 2_000)
        assertEquals(500L, kept.savedAt) // still the time it was saved, not when it was closed
        val reopened = TranscriptSource()
        val again = TranscriptBuffer()
        reopened.seedFromMemory(again, kept)
        assertTrue(reopened.fromDisk)
        reopened.applyLive(again, listOf(item("x")), cursor = null)
        assertEquals(listOf("x"), again.ids())
    }

    @Test
    fun aTrimmedCopyHasOlderItemsOnlyTheComputerCanLoad() {
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        source.seedFromDisk(buffer, disk("x", "y", cursor = "c", truncated = true))
        assertNull(buffer.olderCursor)
        assertTrue(source.hasMore(buffer))
        assertTrue(source.olderNeedsComputer)
        val liveBuffer = TranscriptBuffer()
        val liveSource = TranscriptSource()
        liveSource.applyLive(liveBuffer, listOf(item("y")), cursor = null)
        assertFalse(liveSource.hasMore(liveBuffer)) // the start of the session
    }

    @Test
    fun aForgottenTranscriptIsNoCopyAnymore() {
        val buffer = TranscriptBuffer()
        val source = TranscriptSource()
        source.seedFromDisk(buffer, disk("a"))
        source.forget()
        assertNull(source.savedAt)
        assertFalse(source.olderNeedsComputer)
    }
}
