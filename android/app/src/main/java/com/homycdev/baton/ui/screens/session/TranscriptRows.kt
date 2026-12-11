package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.DiffStat
import com.homycdev.baton.data.repo.DiffStats

/*
 * Transcript items → display rows (pure Kotlin, unit tested). Rows are chronological; the list
 * renders them bottom-up (reverseLayout) so the newest row sits on the composer.
 */

internal sealed interface TranscriptRow {
    /** Stable LazyColumn key. */
    val key: String

    /** LazyColumn content type (lets Compose reuse compositions of the same row shape). */
    val type: Int

    data class Time(override val key: String, val ts: Long) : TranscriptRow {
        override val type get() = 0
    }

    data class User(override val key: String, val item: TranscriptItem) : TranscriptRow {
        override val type get() = 1
    }

    data class Assistant(override val key: String, val item: TranscriptItem) : TranscriptRow {
        override val type get() = 2
    }

    /** [durationMs] is how long the agent thought (time until the next item), when known. */
    data class Reasoning(override val key: String, val item: TranscriptItem, val durationMs: Long?) : TranscriptRow {
        override val type get() = 3
    }

    data class Tool(override val key: String, val item: TranscriptItem, val tool: ToolCall) : TranscriptRow {
        override val type get() = 4
    }

    /** Two or more consecutive read/search tool calls, shown as one "Explored N files" row. */
    data class Explore(override val key: String, val items: List<TranscriptItem>) : TranscriptRow {
        override val type get() = 5
        val files: Int get() = items.count { it.tool?.kind == ToolKind.Read }
        val searches: Int get() = items.count { it.tool?.kind == ToolKind.Search }
        val running: Boolean get() = items.any { it.tool?.status == ToolStatus.Running || it.tool?.status == ToolStatus.Pending }
        val failed: Int get() = items.count { it.tool?.status == ToolStatus.Error }
    }

    data class System(override val key: String, val item: TranscriptItem) : TranscriptRow {
        override val type get() = 6
    }

    data class Error(override val key: String, val item: TranscriptItem) : TranscriptRow {
        override val type get() = 7
    }

    /**
     * End of a finished turn that changed files: "Done in 4m 12s · 3 files changed · View changes"
     * ([editIds] are the turn's change items, for the Changes sheet).
     */
    data class TurnEnd(
        override val key: String,
        val editIds: List<String>,
        val files: Int,
        val added: Int,
        val removed: Int,
        val durationMs: Long?,
    ) : TranscriptRow {
        override val type get() = 8
    }
}

internal object TranscriptRows {

    /** A time header is inserted when this much time passed between two items. */
    const val TIME_GAP_MS = 20 * 60 * 1000L

    private fun isExploration(item: TranscriptItem): Boolean {
        if (item.kind != ItemKind.Tool) return false
        val kind = item.tool?.kind ?: return false
        return kind == ToolKind.Read || kind == ToolKind.Search
    }

    /**
     * A message that starts a turn: a typed prompt, or a nudge that reached an agent that had finished its turn
     * ([previous]: the item before it, the last that isn't a system line). A nudge delivered between tool calls joins
     * the running turn, and so does a message queued while the agent worked.
     */
    private fun startsTurn(item: TranscriptItem, previous: TranscriptItem?): Boolean = when {
        item.kind != ItemKind.User -> false
        item.via == null -> true
        item.via == MessageVia.Nudge -> previous == null || turnEndedBefore(previous, item)
        else -> false
    }

    /**
     * Whether the turn [previous] belongs to was over when [next] arrived: different turn ids when both have one (Codex),
     * else the agent's last word was a finished message or an error (Claude ends a turn with text and no tool call; a
     * nudge sent mid-turn is delivered between tool calls).
     */
    private fun turnEndedBefore(previous: TranscriptItem, next: TranscriptItem): Boolean {
        val before = previous.turnId
        val after = next.turnId
        if (before != null && after != null) return before != after
        return (previous.kind == ItemKind.Assistant && previous.streaming != true) || previous.kind == ItemKind.Error
    }

    /**
     * Rows for [items] (oldest first).
     *
     * - [sessionStart]: when the transcript starts at the beginning of the session, its start time
     *   (shown by the list's "Start of session" footer), so the first time header doesn't repeat it.
     * - [lastTurnOpen]: the agent may still add to the last turn, so it gets no end-of-turn summary yet.
     * - [diffStat] counts a diff's lines (callers cache it; diffs can be large).
     */
    fun build(
        items: List<TranscriptItem>,
        sessionStart: Long? = null,
        lastTurnOpen: Boolean = true,
        diffStat: (String) -> DiffStat = DiffStats::of,
    ): List<TranscriptRow> {
        val rows = ArrayList<TranscriptRow>(items.size + 4)
        var previousTs = 0L
        var i = 0

        var turnStartTs = 0L
        var turnLastTs = 0L
        var turnLastId: String? = null
        val turnEdits = ArrayList<TranscriptItem>()
        fun flushTurn() {
            val lastId = turnLastId
            if (turnEdits.isNotEmpty() && lastId != null) {
                var added = 0
                var removed = 0
                val paths = HashSet<String>()
                for (edit in turnEdits) {
                    val tool = edit.tool ?: continue
                    paths += ChangesModel.pathOf(tool)
                    val diff = tool.diff
                    if (!diff.isNullOrBlank()) {
                        val stat = diffStat(diff)
                        added += stat.added
                        removed += stat.removed
                    } else {
                        added += tool.input.orEmpty().trimEnd('\n').lines().size
                    }
                }
                val duration = if (turnStartTs > 0 && turnLastTs > turnStartTs) turnLastTs - turnStartTs else null
                rows += TranscriptRow.TurnEnd("turn:$lastId", turnEdits.map { it.id }, paths.size, added, removed, duration)
            }
            turnEdits.clear()
            turnLastId = null
            turnStartTs = 0L
            turnLastTs = 0L
        }
        fun track(item: TranscriptItem) {
            if (item.ts > 0) {
                if (turnStartTs == 0L) turnStartTs = item.ts
                turnLastTs = item.ts
            }
            turnLastId = item.id
            if (ChangesModel.isChange(item)) turnEdits += item
        }

        // The last item that isn't a system line: what a nudge follows.
        var lastSpoken: TranscriptItem? = null
        while (i < items.size) {
            val item = items[i]
            if (startsTurn(item, lastSpoken)) flushTurn()
            if (item.kind != ItemKind.System) lastSpoken = item
            if (item.ts > 0 && (previousTs == 0L || item.ts - previousTs > TIME_GAP_MS)) {
                val repeatsStart = rows.isEmpty() && sessionStart != null && sessionStart > 0 &&
                    kotlin.math.abs(item.ts - sessionStart) <= TIME_GAP_MS
                if (!repeatsStart) rows += TranscriptRow.Time("time:${item.id}", item.ts)
            }
            if (item.ts > 0) previousTs = item.ts

            if (isExploration(item)) {
                var j = i + 1
                while (j < items.size && isExploration(items[j])) j++
                if (j - i >= 2) {
                    val group = items.subList(i, j).toList()
                    // Same key as the first call's own row, so the row doesn't flicker when a second call joins it.
                    rows += TranscriptRow.Explore(item.id, group)
                    group.lastOrNull { it.ts > 0 }?.let { previousTs = it.ts }
                    group.forEach(::track)
                    lastSpoken = group.last()
                    i = j
                    continue
                }
            }

            rows += when (item.kind) {
                ItemKind.User -> TranscriptRow.User(item.id, item)
                ItemKind.Assistant -> TranscriptRow.Assistant(item.id, item)
                ItemKind.Reasoning -> {
                    val next = items.getOrNull(i + 1)
                    val duration = if (item.streaming != true && next != null && next.ts > 0 && item.ts > 0) {
                        (next.ts - item.ts).takeIf { it in 1_000L..(30 * 60_000L) }
                    } else {
                        null
                    }
                    TranscriptRow.Reasoning(item.id, item, duration)
                }
                ItemKind.Tool -> {
                    val tool = item.tool
                    if (tool != null) TranscriptRow.Tool(item.id, item, tool) else TranscriptRow.System(item.id, item)
                }
                ItemKind.System -> TranscriptRow.System(item.id, item)
                ItemKind.Error -> TranscriptRow.Error(item.id, item)
            }
            track(item)
            i++
        }
        if (!lastTurnOpen) flushTurn()
        return withUniqueKeys(rows)
    }

    /**
     * [items] with local notes inserted: each note goes right after the item it follows ([Pair.first],
     * the id of the newest item when it was made), or at the end when that item isn't loaded.
     */
    fun withNotes(items: List<TranscriptItem>, notes: List<Pair<String?, TranscriptItem>>): List<TranscriptItem> {
        if (notes.isEmpty()) return items
        val after = notes.groupBy({ it.first }, { it.second })
        val out = ArrayList<TranscriptItem>(items.size + notes.size)
        val placed = HashSet<String?>()
        for (item in items) {
            out += item
            after[item.id]?.let {
                out += it
                placed += item.id
            }
        }
        for ((anchor, group) in after) if (anchor !in placed) out += group
        return out
    }

    /** LazyColumn crashes on duplicate keys; a repeated item id (bridge hiccup) gets a suffix. */
    private fun withUniqueKeys(rows: List<TranscriptRow>): List<TranscriptRow> {
        val seen = HashSet<String>(rows.size * 2)
        var duplicates: HashMap<String, Int>? = null
        return rows.map { row ->
            if (seen.add(row.key)) return@map row
            val counts = duplicates ?: HashMap<String, Int>().also { duplicates = it }
            var n = counts[row.key] ?: 1
            var key: String
            do {
                n++
                key = "${row.key}#$n"
            } while (!seen.add(key))
            counts[row.key] = n
            row.withKey(key)
        }
    }

    private fun TranscriptRow.withKey(key: String): TranscriptRow = when (this) {
        is TranscriptRow.Time -> copy(key = key)
        is TranscriptRow.User -> copy(key = key)
        is TranscriptRow.Assistant -> copy(key = key)
        is TranscriptRow.Reasoning -> copy(key = key)
        is TranscriptRow.Tool -> copy(key = key)
        is TranscriptRow.Explore -> copy(key = key)
        is TranscriptRow.System -> copy(key = key)
        is TranscriptRow.Error -> copy(key = key)
        is TranscriptRow.TurnEnd -> copy(key = key)
    }

    /**
     * Returns [next] with every row that equals its previous version replaced by that previous
     * instance, so unchanged rows keep their identity (and skip recomposition) while one streams.
     */
    fun reuse(previous: List<TranscriptRow>, next: List<TranscriptRow>): List<TranscriptRow> {
        if (previous.isEmpty()) return next
        val byKey = HashMap<String, TranscriptRow>(previous.size * 2)
        for (row in previous) byKey[row.key] = row
        var changed = previous.size != next.size
        val out = ArrayList<TranscriptRow>(next.size)
        for ((i, row) in next.withIndex()) {
            val old = byKey[row.key]
            val kept = if (old != null && old == row) old else row
            if (!changed && previous[i] !== kept) changed = true
            out += kept
        }
        return if (changed) out else previous
    }

    /** "Explored 3 files · 2 searches" / "Ran 4 searches". */
    fun exploreLabel(files: Int, searches: Int): String {
        val searchText = if (searches == 1) "1 search" else "$searches searches"
        return when {
            files > 0 && searches > 0 -> "Explored ${fileText(files)} · $searchText"
            files > 0 -> "Explored ${fileText(files)}"
            else -> "Ran $searchText"
        }
    }

    private fun fileText(n: Int) = if (n == 1) "1 file" else "$n files"

    /** Tool calls since the current turn started (for "Working · 2m 14s · 18 tools"). */
    fun toolsInTurn(items: List<TranscriptItem>, turnStartedAt: Long?): Int {
        if (turnStartedAt == null || turnStartedAt <= 0) return 0
        var count = 0
        for (k in items.indices.reversed()) {
            val item = items[k]
            if (item.ts in 1 until turnStartedAt) break
            if (item.kind == ItemKind.Tool) count++
        }
        return count
    }
}
