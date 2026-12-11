package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.store.HistoryLimits
import com.homycdev.baton.data.store.JsonListFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InboxHistoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val day = HistoryLimits.DAY_MS
    private val now = 1_800_000_000_000L

    private fun entry(id: String, ts: Long, machine: String = "m1", read: Boolean = false, body: String? = null) =
        InboxEntry(machine, if (machine == "m1") "Studio" else "Air", Notice(id = id, kind = NoticeKind.TurnComplete, title = "Claude finished", body = body, ts = ts), read)

    @Test
    fun noticesAreKeptNewestFirstOncePerNotice() {
        var list = emptyList<InboxEntry>()
        list = withNotice(list, entry("a", now - 3_000), now)!!
        list = withNotice(list, entry("c", now - 1_000), now)!!
        list = withNotice(list, entry("b", now - 2_000), now)!! // arrived late: placed by its time
        assertEquals(listOf("c", "b", "a"), list.map { it.notice.id })
        assertNull(withNotice(list, entry("b", now - 2_000), now)) // the same event twice
        // The same id from another computer is another notice.
        assertEquals(4, withNotice(list, entry("b", now - 2_000, machine = "m2"), now)!!.size)
    }

    @Test
    fun theInboxIsCappedByCountAndAge() {
        val limits = HistoryLimits(maxCount = 3, maxAgeMs = 30 * day)
        var list = emptyList<InboxEntry>()
        for (i in 1..5) list = withNotice(list, entry("n$i", now - (10 - i) * 1_000L), now, limits)!!
        assertEquals(listOf("n5", "n4", "n3"), list.map { it.notice.id })
        val aged = withNotice(list, entry("old", now - 31 * day), now, limits)!!
        assertEquals(listOf("n5", "n4", "n3"), aged.map { it.notice.id })
        assertEquals(500, InboxLimits.maxCount)
        assertEquals(30 * day, InboxLimits.maxAgeMs)
    }

    @Test
    fun noticesAreMarkedReadOneByOneOrAllAtOnce() {
        val list = listOf(entry("a", 3), entry("b", 2), entry("c", 1, read = true))
        val some = markedRead(list, setOf("m1/a", "m1/zzz"))
        assertEquals(listOf(true, false, true), some.map { it.read })
        assertEquals(listOf(true, true, true), markedRead(some, null).map { it.read })
        // Nothing to change: the very same list (no needless save).
        assertSame(list, markedRead(list, setOf("m1/c")))
        assertEquals("m1/a", list.first().key)
    }

    @Test
    fun theStoredInboxComesBackWithItsReadStateAcrossARestart() {
        val file = JsonListFile(File(tmp.root, "inbox.json"), StoredNotice.serializer())
        val before = listOf(entry("a", now - 1_000), entry("b", now - 2_000, read = true), entry("c", now - 3_000, machine = "m2"))
        file.write(before.map { it.toStored() })
        val stored = JsonListFile(File(tmp.root, "inbox.json"), StoredNotice.serializer()).read()
        val restored = restoredInbox(stored, now, names = mapOf("m1" to "Studio", "m2" to "Air"), paired = setOf("m1", "m2"))
        assertEquals(before, restored)
    }

    @Test
    fun restoringFollowsRenamesAndDropsForgottenComputers() {
        val stored = listOf(
            entry("a", now - 1_000).toStored(),
            entry("b", now - 2_000, machine = "m2").toStored(),
            entry("old", now - 40 * day).toStored(),
            entry("a", now - 1_000).toStored(), // duplicated in the file
        )
        val restored = restoredInbox(stored, now, names = mapOf("m1" to "Mac Studio"), paired = setOf("m1"))
        assertEquals(listOf("a"), restored.map { it.notice.id })
        assertEquals("Mac Studio", restored.single().machineName)
        // When the paired computers couldn't be read, nothing is dropped for that reason.
        assertEquals(listOf("a", "b"), restoredInbox(stored, now, names = emptyMap(), paired = null).map { it.notice.id })
    }

    @Test
    fun longBodiesAreShortenedOnDisk() {
        val stored = entry("a", now, body = "x".repeat(10_000)).toStored()
        assertEquals(StoredBodyMax, stored.notice.body!!.length)
        assertTrue(entry("b", now, body = "short").toStored().notice.body == "short")
    }
}
