package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.store.TranscriptCopy

/**
 * Where a transcript's items come from — a copy saved on this phone, or the computer's live transcript — and the rules
 * between the two (audit M9):
 *
 * * A copy only fills a transcript that is empty and has received nothing live: a stale copy never overwrites fresher
 *   live data.
 * * Live data replaces a copy from disk (an earlier run of the app) whole: its cursor and older items may be stale.
 *   It merges into a copy kept in memory from this run, so older pages the user loaded stay.
 * * A copy from disk never pages with its old cursor; a trimmed copy has older items without a cursor to them.
 *
 * Pure; confined to the repository's dispatcher, one per open transcript.
 */
internal class TranscriptSource {
    /** The computer's transcript has arrived. */
    var live: Boolean = false
        private set

    /** Non-null while the items are a saved copy, taken at this time (phone clock), that live data hasn't replaced. */
    var savedAt: Long? = null
        private set

    /** The copy comes from disk, saved in an earlier run of the app. */
    var fromDisk: Boolean = false
        private set

    /** The copy was trimmed: older items exist that it has no cursor to. */
    var truncated: Boolean = false
        private set

    /** Fills [buffer] with a copy read from disk. False, and nothing changes, if it has items or live data arrived. */
    fun seedFromDisk(buffer: TranscriptBuffer, copy: TranscriptCopy): Boolean {
        if (live || !buffer.isEmpty() || copy.items.isEmpty()) return false
        buffer.replaceAll(copy.items, if (copy.truncated) null else copy.cursor)
        savedAt = copy.savedAt
        fromDisk = true
        truncated = copy.truncated
        return true
    }

    /** Fills a new transcript's [buffer] with a copy kept in memory since it was closed in this run. */
    fun seedFromMemory(buffer: TranscriptBuffer, copy: MemoryCopy) {
        if (live || !buffer.isEmpty()) return
        buffer.replaceAll(copy.items, copy.cursor)
        savedAt = copy.savedAt
        fromDisk = copy.fromDisk
        truncated = copy.truncated
    }

    /** What to keep in memory when the transcript closes. */
    fun memoryCopy(buffer: TranscriptBuffer, now: Long): MemoryCopy =
        MemoryCopy(buffer.snapshot(), buffer.olderCursor, savedAt ?: now, fromDisk, truncated)

    /** The computer's transcript arrived: its newest [items] and the [cursor] before them. */
    fun applyLive(buffer: TranscriptBuffer, items: List<TranscriptItem>, cursor: String?) {
        if (fromDisk) buffer.replaceAll(items, cursor) else buffer.mergeReload(items, cursor)
        live = true
        savedAt = null
        fromDisk = false
        truncated = false
    }

    /** Items exist before the loaded ones. */
    fun hasMore(buffer: TranscriptBuffer): Boolean = buffer.olderCursor != null || (savedAt != null && truncated)

    /** The cursor to load the previous page with; null when there is none this transcript can trust. */
    fun pagingCursor(buffer: TranscriptBuffer): String? = buffer.olderCursor?.takeUnless { fromDisk }

    /** Earlier items of this copy can only come from the computer (a copy from disk, or a trimmed one). */
    val olderNeedsComputer: Boolean get() = savedAt != null && (fromDisk || truncated)

    /** The transcript is gone (its computer was forgotten): its items are no copy to show anymore. */
    fun forget() {
        savedAt = null
    }

    /** A transcript closed in this run, kept in memory for a quick reopen. */
    class MemoryCopy(
        val items: List<TranscriptItem>,
        val cursor: String?,
        val savedAt: Long,
        val fromDisk: Boolean,
        val truncated: Boolean,
    )
}
