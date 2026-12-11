package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.TranscriptItem

/**
 * Mutable transcript of one session (oldest → newest) with O(1) id lookup.
 *
 * `item.delta` text is appended to a per-item [StringBuilder] and only materialised into an
 * immutable [TranscriptItem] when a [snapshot] is taken, so a long streaming answer costs
 * O(total text) instead of O(n²) string copies. Snapshots are published at most ~30×/s by the
 * repository. Not thread-safe: confined to the repository's serial dispatcher.
 */
internal class TranscriptBuffer {
    private val items = ArrayList<TranscriptItem>()
    private val index = HashMap<String, Int>()
    private val textBuilders = HashMap<String, StringBuilder>()
    private val outputBuilders = HashMap<String, StringBuilder>()
    private val dirty = HashSet<String>()

    /** Cursor for `session.history` (older items); null = the beginning is loaded. */
    var olderCursor: String? = null
        private set

    val size: Int get() = items.size

    fun isEmpty(): Boolean = items.isEmpty()

    fun contains(itemId: String): Boolean = index.containsKey(itemId)

    fun kindOf(itemId: String): ItemKind? = index[itemId]?.let { items[it].kind }

    /** Replace everything (first load). Duplicate ids keep their first position and last content. */
    fun replaceAll(newItems: List<TranscriptItem>, cursor: String?) {
        clearBuilders()
        items.clear()
        index.clear()
        for (item in newItems) {
            val existing = index[item.id]
            if (existing != null) {
                items[existing] = item
            } else {
                index[item.id] = items.size
                items.add(item)
            }
        }
        olderCursor = cursor
    }

    /**
     * Install a fresh tail (re-subscribe after reconnect / reopening a cached transcript) without
     * dropping older pages the user already loaded: if the fresh tail overlaps the current items,
     * keep everything before the overlap and replace the rest; otherwise replace everything.
     */
    fun mergeReload(fresh: List<TranscriptItem>, freshCursor: String?) {
        if (items.isEmpty() || fresh.isEmpty()) {
            replaceAll(fresh, freshCursor)
            return
        }
        val overlapAt = index[fresh.first().id]
        if (overlapAt == null) {
            replaceAll(fresh, freshCursor)
            return
        }
        materialize()
        val freshIds = HashSet<String>(fresh.size * 2)
        fresh.forEach { freshIds.add(it.id) }
        val kept = ArrayList<TranscriptItem>(overlapAt + fresh.size)
        for (i in 0 until overlapAt) {
            val item = items[i]
            if (item.id !in freshIds) kept.add(item)
        }
        kept.addAll(fresh)
        // Overlap at the very first item: both cursors describe the same boundary; the fresh one wins.
        val cursor = if (overlapAt == 0) freshCursor else olderCursor
        replaceAll(kept, cursor)
    }

    /** Older page from `session.history` (oldest first), placed before the current items. */
    fun prependOlder(older: List<TranscriptItem>, cursor: String?) {
        val fresh = older.filter { !index.containsKey(it.id) }.distinctBy { it.id }
        if (fresh.isNotEmpty()) {
            items.addAll(0, fresh)
            reindexFrom(0)
        }
        olderCursor = cursor
    }

    /**
     * `item.added` ([isNew] = true) or `item.updated` (full replacement). Known ids are replaced in
     * place (out-of-order "added" after "updated", or after a delta placeholder). New items are
     * appended in arrival order, which is the bridge's transcript order. An update for an unknown
     * item is placed by timestamp, or ignored if it belongs to older history that isn't loaded yet.
     */
    fun upsert(item: TranscriptItem, isNew: Boolean): Boolean {
        textBuilders.remove(item.id)
        outputBuilders.remove(item.id)
        dirty.remove(item.id)
        val at = index[item.id]
        if (at != null) {
            items[at] = item
            return true
        }
        if (isNew || items.isEmpty()) {
            index[item.id] = items.size
            items.add(item)
            return true
        }
        val first = items.first()
        if (olderCursor != null && item.ts in 1 until first.ts) return false // not loaded yet
        insertByTimestamp(item)
        return true
    }

    enum class DeltaResult { Applied, Created, Ignored }

    /** `item.delta`: append [text] to the item's text (`field = "text"`) or tool output (`"output"`). */
    fun appendDelta(itemId: String, field: String, text: String, now: Long): DeltaResult {
        if (text.isEmpty()) return DeltaResult.Ignored
        val at = index[itemId]
        if (at == null) {
            if (field == FIELD_OUTPUT) return DeltaResult.Ignored
            // The item started streaming before we subscribed: show what arrives; the final
            // item.updated replaces this placeholder with the complete item.
            index[itemId] = items.size
            items.add(TranscriptItem(id = itemId, kind = ItemKind.Assistant, ts = now, text = text, streaming = true))
            return DeltaResult.Created
        }
        val item = items[at]
        if (field == FIELD_OUTPUT) {
            val tool = item.tool ?: return DeltaResult.Ignored
            val builder = outputBuilders.getOrPut(itemId) { StringBuilder(tool.output.orEmpty()) }
            builder.append(text)
            if (builder.length > MAX_OUTPUT_CHARS) builder.delete(0, builder.length - MAX_OUTPUT_CHARS)
        } else {
            textBuilders.getOrPut(itemId) { StringBuilder(item.text.orEmpty()) }.append(text)
        }
        dirty.add(itemId)
        return DeltaResult.Applied
    }

    /** Immutable copy of the current items, oldest first. */
    fun snapshot(): List<TranscriptItem> {
        materialize()
        return items.toList()
    }

    private fun materialize() {
        if (dirty.isEmpty()) return
        for (id in dirty) {
            val at = index[id] ?: continue
            var item = items[at]
            textBuilders[id]?.let { item = item.copy(text = it.toString()) }
            outputBuilders[id]?.let { builder ->
                item.tool?.let { tool -> item = item.copy(tool = tool.copy(output = builder.toString())) }
            }
            items[at] = item
        }
        dirty.clear()
    }

    private fun insertByTimestamp(item: TranscriptItem) {
        // First position whose timestamp is greater than the item's (stable for equal timestamps).
        var lo = 0
        var hi = items.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (items[mid].ts <= item.ts) lo = mid + 1 else hi = mid
        }
        if (lo == items.size) {
            index[item.id] = items.size
            items.add(item)
        } else {
            items.add(lo, item)
            reindexFrom(lo)
        }
    }

    private fun reindexFrom(start: Int) {
        for (i in start until items.size) index[items[i].id] = i
    }

    private fun clearBuilders() {
        textBuilders.clear()
        outputBuilders.clear()
        dirty.clear()
    }

    companion object {
        const val FIELD_TEXT = "text"
        const val FIELD_OUTPUT = "output"

        /** Tool output kept per item while streaming (the bridge sends a ≤ 16 KB tail on update). */
        const val MAX_OUTPUT_CHARS = 64 * 1024
    }
}
