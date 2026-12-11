package com.homycdev.baton.data.store

import java.io.File
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = io.cancel()

    @Serializable
    data class Entry(val id: String, val at: Long = 0, val text: String = "")

    private fun listFile(name: String = "history.json") = JsonListFile(File(tmp.root, "history/$name"), Entry.serializer())

    @Test
    fun aListSurvivesAWriteAndARead() {
        val file = listFile()
        val entries = listOf(Entry("a", 3, "ünïcödé ✓"), Entry("b", 2), Entry("c", 1))
        file.write(entries)
        assertEquals(entries, listFile().read())
        // No temp file is left behind, and the folder was created on the way.
        assertEquals(listOf("history.json"), file.file.parentFile!!.list()!!.toList())
    }

    @Test
    fun aMissingFileIsAnEmptyHistory() {
        assertEquals(emptyList<Entry>(), listFile("nothing.json").read())
    }

    @Test
    fun aDamagedFileIsSetAsideAndReadsEmpty() {
        val file = listFile()
        file.write(listOf(Entry("a")))
        file.file.writeText("{\"version\":1,\"items\":[{\"id\":\"a\"") // cut off mid-write
        assertEquals(emptyList<Entry>(), file.read())
        assertFalse(file.file.exists())
        assertTrue(File(file.file.parentFile, "history.json.corrupt").exists())
        // Writing starts over cleanly.
        file.write(listOf(Entry("b")))
        assertEquals(listOf(Entry("b")), file.read())
    }

    @Test
    fun valuesOfTheWrongShapeAreSetAsideToo() {
        val file = listFile()
        file.file.parentFile!!.mkdirs()
        file.file.writeText("\"just a string\"")
        assertEquals(emptyList<Entry>(), file.read())
        assertFalse(file.file.exists())
    }

    @Test
    fun oneUnreadableEntryCostsOnlyItself() {
        val file = listFile()
        file.file.parentFile!!.mkdirs()
        file.file.writeText(
            """{"version":1,"items":[{"id":"a","at":1},{"at":"not a number"},{"id":"c","at":3,"future":true},42]}""",
        )
        assertEquals(listOf(Entry("a", 1), Entry("c", 3)), file.read())
    }

    @Test
    fun aBareArrayIsReadToo() {
        val file = listFile()
        file.file.parentFile!!.mkdirs()
        file.file.writeText("""[{"id":"a"},{"id":"b"}]""")
        assertEquals(listOf("a", "b"), file.read().map { it.id })
    }

    @Test
    fun historyIsCappedByCountAndAgeNewestFirst() {
        val day = HistoryLimits.DAY_MS
        val now = 100 * day
        val entries = listOf(
            Entry("old", now - 31 * day),
            Entry("b", now - 2 * day),
            Entry("a", now - day),
            Entry("future", now + 5_000), // another computer's clock: kept
            Entry("c", now - 3 * day),
        )
        val limits = HistoryLimits(maxCount = 3, maxAgeMs = 30 * day)
        assertEquals(listOf("future", "a", "b"), entries.prunedHistory(now, limits) { it.at }.map { it.id })
        assertEquals(
            listOf("future", "a", "b", "c"),
            entries.prunedHistory(now, HistoryLimits(10, 30 * day)) { it.at }.map { it.id },
        )
        // Same time: the order is kept.
        val tied = listOf(Entry("x", 5), Entry("y", 5), Entry("z", 5))
        assertEquals(listOf("x", "y", "z"), tied.prunedHistory(5, limits) { it.at }.map { it.id })
    }

    @Test
    fun aBurstOfSavesCostsFewWritesAndTheNewestLands() = runBlocking {
        val writes = Collections.synchronizedList(ArrayList<Int>())
        val writer = LatestValueWriter<Int>(io, minIntervalMs = 50) { value ->
            Thread.sleep(5)
            writes += value
        }
        for (i in 1..200) writer.submit(i)
        writer.flush()
        assertEquals(200, writes.last())
        assertTrue("wrote ${writes.size} times", writes.size <= 3)
        // Later values start a new write.
        writer.submit(201)
        writer.flush()
        assertEquals(201, writes.last())
    }

    @Test
    fun aFailingWriteDoesNotStopLaterOnes() = runBlocking {
        val writes = Collections.synchronizedList(ArrayList<Int>())
        val writer = LatestValueWriter<Int>(io, minIntervalMs = 0) { value ->
            if (value == 1) throw java.io.IOException("disk full")
            writes += value
        }
        writer.submit(1)
        writer.flush()
        writer.submit(2)
        writer.flush()
        assertEquals(listOf(2), writes.toList())
    }

    @Test
    fun savesBeforeTheFirstLoadNeverReplaceTheStoredHistory() = runBlocking {
        listFile().write(listOf(Entry("stored")))
        val history = PersistedHistory(listFile(), io, minIntervalMs = 0)
        history.save(listOf(Entry("early"))) // not read yet: ignored
        history.flush()
        assertEquals(listOf(Entry("stored")), listFile().read())
        val loaded = history.load()
        history.save(listOf(Entry("early")) + loaded)
        history.flush()
        assertEquals(listOf("early", "stored"), PersistedHistory(listFile(), io, 0).load().map { it.id })
    }
}
