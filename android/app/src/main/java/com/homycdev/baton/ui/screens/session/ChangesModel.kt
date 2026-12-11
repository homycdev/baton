package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.DiffStats

/*
 * The session's file changes (edit and write tool calls that went through), grouped by file for
 * the Changes sheet and the end-of-turn summaries (audit m14). Pure, JVM tested.
 */

/** One edit or write of a file. [diff] is a unified diff; [content] is a write's text when it has no diff. */
internal data class FileEdit(
    val itemId: String,
    val ts: Long,
    val kind: ToolKind,
    val diff: String?,
    val content: String?,
    val added: Int,
    val removed: Int,
)

internal data class FileChange(
    val path: String,
    /** Oldest first. */
    val edits: List<FileEdit>,
    val added: Int,
    val removed: Int,
    /** The first change wrote the file from scratch. */
    val created: Boolean,
) {
    val name: String get() = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
    val folder: String get() = path.trimEnd('/').substringBeforeLast('/', missingDelimiterValue = "")
    val lastTs: Long get() = edits.maxOfOrNull { it.ts } ?: 0L
}

internal object ChangesModel {

    /** An edit or write that changed a file (status ok, with a diff or content). */
    fun isChange(item: TranscriptItem): Boolean {
        val tool = item.tool ?: return false
        if (tool.kind != ToolKind.Edit && tool.kind != ToolKind.Write) return false
        if (tool.status != ToolStatus.Ok) return false
        return !tool.diff.isNullOrBlank() || (tool.kind == ToolKind.Write && !tool.input.isNullOrBlank())
    }

    /** The file a change touched: its path, else the diff's `+++` header, else the title without the verb. */
    fun pathOf(tool: ToolCall): String {
        tool.path?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        tool.diff?.lineSequence()?.firstOrNull { it.startsWith("+++ ") && !it.contains("/dev/null") }?.let { header ->
            val raw = header.removePrefix("+++ ").substringBefore('\t').trim()
            return if (raw.startsWith("b/")) raw.substring(2) else raw
        }
        val title = tool.title.trim()
        return title.substringAfter(' ', title).ifBlank { tool.name.ifBlank { "file" } }
    }

    /** How many different files the items changed (cheap: no diff parsing). */
    fun changedFiles(items: List<TranscriptItem>): Int {
        val paths = HashSet<String>()
        for (item in items) {
            if (isChange(item)) paths += pathOf(item.tool!!)
        }
        return paths.size
    }

    /**
     * Changes grouped by file, the most recently changed file first. With [onlyIds], only those
     * items count (one turn).
     */
    fun collect(items: List<TranscriptItem>, onlyIds: Set<String>? = null): List<FileChange> {
        val byPath = LinkedHashMap<String, MutableList<FileEdit>>()
        for (item in items) {
            if (onlyIds != null && item.id !in onlyIds) continue
            if (!isChange(item)) continue
            val tool = item.tool!!
            val diff = tool.diff?.takeIf { it.isNotBlank() }
            val content = if (diff == null) tool.input?.takeIf { it.isNotBlank() } else null
            val (added, removed) = when {
                diff != null -> DiffStats.of(diff).let { it.added to it.removed }
                content != null -> content.trimEnd('\n').lines().size to 0
                else -> 0 to 0
            }
            byPath.getOrPut(pathOf(tool)) { ArrayList() } += FileEdit(item.id, item.ts, tool.kind, diff, content, added, removed)
        }
        return byPath.map { (path, edits) ->
            val first = edits.first()
            FileChange(
                path = path,
                edits = edits,
                added = edits.sumOf { it.added },
                removed = edits.sumOf { it.removed },
                created = first.kind == ToolKind.Write && (first.diff == null || isNewFileDiff(first.diff)),
            )
        }.sortedByDescending { it.lastTs }
    }

    private fun isNewFileDiff(diff: String): Boolean =
        diff.lineSequence().take(6).any { it.startsWith("--- /dev/null") || it.startsWith("new file mode") }

    /** "3 files · +120 −34". */
    fun summary(files: List<FileChange>): String {
        val n = files.size
        val added = files.sumOf { it.added }
        val removed = files.sumOf { it.removed }
        return "${if (n == 1) "1 file" else "$n files"} · +$added −$removed"
    }
}
