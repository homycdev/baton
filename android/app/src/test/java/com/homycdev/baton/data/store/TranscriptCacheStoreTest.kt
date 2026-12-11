package com.homycdev.baton.data.store

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranscriptCacheStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dir: File get() = File(tmp.root, "transcripts")

    private fun item(i: Int, text: String = "message $i") = TranscriptItem(id = "i$i", kind = ItemKind.Assistant, ts = i.toLong(), text = text)

    private fun items(n: Int) = (1..n).map { item(it) }

    private fun copy(machine: String = "m_studio", session: String = "claude:s1", items: List<TranscriptItem> = items(5), cursor: String? = "c-older", savedAt: Long = 1_000) =
        TranscriptCopy(machineId = machine, sessionId = session, savedAt = savedAt, items = items, cursor = cursor)

    @Test
    fun aCopySurvivesSavingAndLoading() {
        val tool = TranscriptItem(
            id = "t1", kind = ItemKind.Tool, ts = 9,
            tool = ToolCall(name = "Bash", kind = ToolKind.Shell, title = "npm test", status = ToolStatus.Ok, output = "ok ✓", exitCode = 0),
        )
        val store = TranscriptCacheStore(dir)
        store.save(copy(items = items(3) + tool))
        val loaded = TranscriptCacheStore(dir).load("m_studio", "claude:s1")!!
        assertEquals(items(3) + tool, loaded.items)
        assertEquals("c-older", loaded.cursor)
        assertFalse(loaded.truncated)
        assertEquals(1_000L, loaded.savedAt)
        assertNull(store.load("m_studio", "claude:other"))
        assertNull(store.load("m_air", "claude:s1"))
    }

    @Test
    fun aLongTranscriptKeepsItsNewestItemsAndSaysOlderOnesExist() {
        val store = TranscriptCacheStore(dir, TranscriptCacheStore.Limits(maxItems = 300))
        store.save(copy(items = items(450)))
        val loaded = store.load("m_studio", "claude:s1")!!
        assertEquals(300, loaded.items.size)
        assertEquals("i151", loaded.items.first().id)
        assertEquals("i450", loaded.items.last().id)
        // The cursor pointed before item 1, not before item 151: a trimmed copy has none.
        assertNull(loaded.cursor)
        assertTrue(loaded.truncated)
    }

    @Test
    fun copiesAreCappedInSizeToo() {
        val big = "x".repeat(2_000)
        val store = TranscriptCacheStore(dir, TranscriptCacheStore.Limits(maxBytesPerTranscript = 10_000))
        store.save(copy(items = (1..20).map { item(it, big) }))
        val loaded = store.load("m_studio", "claude:s1")!!
        assertTrue(loaded.items.size in 1..4)
        assertEquals("i20", loaded.items.last().id)
        assertTrue(loaded.truncated)
        assertTrue(store.files().single().length() < 12_000)
    }

    @Test
    fun theNewestItemsThatFitAreAContiguousTail() {
        val list = listOf(item(1), item(2, "y".repeat(500)), item(3), item(4))
        val sizes: (TranscriptItem) -> Int = { (it.text?.length ?: 0) + 10 }
        // Item 2 doesn't fit after 3 and 4: stop there rather than skip it (no gaps).
        assertEquals(listOf("i3", "i4"), newestThatFit(list, maxItems = 10, maxBytes = 100, sizeOf = sizes).map { it.id })
        assertEquals(listOf("i4"), newestThatFit(list, maxItems = 1, maxBytes = 1_000, sizeOf = sizes).map { it.id })
        assertEquals(list, newestThatFit(list, maxItems = 10, maxBytes = 10_000, sizeOf = sizes))
        assertEquals(emptyList<TranscriptItem>(), newestThatFit(list, maxItems = 10, maxBytes = 5, sizeOf = sizes))
    }

    @Test
    fun onlyTheMostRecentlyUsedCopiesAreKept() {
        val store = TranscriptCacheStore(dir, TranscriptCacheStore.Limits(maxTranscripts = 3))
        for (i in 1..3) {
            store.save(copy(session = "claude:s$i"))
            File(dir, store.files().first().name).setLastModified(10_000L * i)
        }
        // Reading s1 counts as a use: it outlives s2.
        assertNotNull(store.load("m_studio", "claude:s1", now = 40_000))
        store.save(copy(session = "claude:s4"))
        assertNull(store.load("m_studio", "claude:s2"))
        for (s in listOf("claude:s1", "claude:s3", "claude:s4")) assertNotNull(s, store.load("m_studio", s))
        assertEquals(3, store.files().size)
    }

    @Test
    fun theFolderStaysWithinItsTotalSize() {
        val store = TranscriptCacheStore(dir, TranscriptCacheStore.Limits(maxTotalBytes = 2_500))
        val body = items(10).map { it.copy(text = "z".repeat(90)) }
        for (i in 1..5) {
            store.save(copy(session = "claude:s$i", items = body))
            File(dir, store.files().first().name).setLastModified(10_000L * i)
        }
        assertTrue(store.files().sumOf { it.length() } <= 2_500)
        assertNotNull(store.load("m_studio", "claude:s5"))
        assertNull(store.load("m_studio", "claude:s1"))
    }

    @Test
    fun forgettingAComputerDropsItsCopiesOnly() {
        val store = TranscriptCacheStore(dir)
        store.save(copy(machine = "m_studio", session = "claude:a"))
        store.save(copy(machine = "m_studio", session = "codex:b"))
        store.save(copy(machine = "m_air", session = "claude:a"))
        store.deleteMachine("m_studio")
        assertNull(store.load("m_studio", "claude:a"))
        assertNull(store.load("m_studio", "codex:b"))
        assertNotNull(store.load("m_air", "claude:a"))
        store.delete("m_air", "claude:a")
        assertTrue(store.files().isEmpty())
    }

    @Test
    fun aDamagedCopyIsDroppedAndReadsAsNone() {
        val store = TranscriptCacheStore(dir)
        store.save(copy())
        val file = store.files().single()
        file.writeText(file.readText().take(40))
        assertNull(store.load("m_studio", "claude:s1"))
        assertFalse(file.exists())
        // Saving again works.
        store.save(copy())
        assertNotNull(store.load("m_studio", "claude:s1"))
    }

    @Test
    fun aCopyWithNothingThatFitsRemovesTheOldOne() {
        val store = TranscriptCacheStore(dir, TranscriptCacheStore.Limits(maxBytesPerTranscript = 300))
        store.save(copy(items = items(2)))
        assertNotNull(store.load("m_studio", "claude:s1"))
        store.save(copy(items = listOf(item(1, "w".repeat(5_000)))))
        assertNull(store.load("m_studio", "claude:s1"))
    }

    @Test
    fun aTrimmedCopyStaysTrimmedWhenSavedAgain() {
        val store = TranscriptCacheStore(dir)
        store.save(copy(items = items(5), cursor = "c1").copy(truncated = true))
        val loaded = store.load("m_studio", "claude:s1")!!
        assertTrue(loaded.truncated)
        assertNull(loaded.cursor)
    }
}
