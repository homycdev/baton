package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem

/** Size of a change: files touched, lines added and removed (e.g. to compare fan-out runs). */
data class DiffStat(val files: Int = 0, val added: Int = 0, val removed: Int = 0) {
    val isEmpty: Boolean get() = files == 0 && added == 0 && removed == 0
}

/** Diff statistics from unified diffs and transcripts. Pure. */
object DiffStats {
    private val HUNK = Regex("^@@ -\\d+(?:,(\\d+))? \\+\\d+(?:,(\\d+))? @@")

    /** One unified diff. File headers (`---`/`+++`) are told apart from changed lines by the hunk line counts. */
    fun of(diff: String): DiffStat = parse(diff).stat

    /**
     * What a transcript changed on disk: edit and write tool calls that went through (status ok), each file counted
     * once however often it was edited.
     */
    fun of(items: List<TranscriptItem>): DiffStat {
        val paths = LinkedHashSet<String>()
        var unnamed = 0
        var added = 0
        var removed = 0
        for (item in items) {
            val tool = item.tool ?: continue
            if (tool.kind != ToolKind.Edit && tool.kind != ToolKind.Write) continue
            if (tool.status != ToolStatus.Ok) continue
            val diff = tool.diff ?: continue
            val parsed = parse(diff)
            added += parsed.stat.added
            removed += parsed.stat.removed
            val names = parsed.paths.ifEmpty { listOfNotNull(tool.path?.takeIf { it.isNotBlank() }) }
            if (names.isEmpty()) unnamed += parsed.stat.files else paths += names
        }
        return DiffStat(files = paths.size + unnamed, added = added, removed = removed)
    }

    private class Parsed(val stat: DiffStat, val paths: List<String>)

    private fun parse(diff: String): Parsed {
        val paths = ArrayList<String>()
        var headers = 0
        var added = 0
        var removed = 0
        var oldLeft = 0
        var newLeft = 0
        var sawHunk = false
        var oldPath: String? = null
        for (line in diff.lineSequence()) {
            if (oldLeft > 0 || newLeft > 0) {
                when {
                    line.startsWith("+") -> { added++; newLeft-- }
                    line.startsWith("-") -> { removed++; oldLeft-- }
                    line.startsWith("\\") -> Unit // "\ No newline at end of file"
                    else -> { oldLeft--; newLeft-- }
                }
                oldLeft = oldLeft.coerceAtLeast(0)
                newLeft = newLeft.coerceAtLeast(0)
                continue
            }
            when {
                line.startsWith("--- ") -> oldPath = headerPath(line, "a/")
                line.startsWith("+++ ") -> {
                    headers++
                    val newPath = headerPath(line, "b/")
                    (if (newPath == null || newPath == "/dev/null") oldPath else newPath)?.let(paths::add)
                    oldPath = null
                }
                else -> HUNK.find(line)?.let { match ->
                    sawHunk = true
                    oldLeft = match.groupValues[1].ifEmpty { "1" }.toInt()
                    newLeft = match.groupValues[2].ifEmpty { "1" }.toInt()
                }
            }
        }
        if (!sawHunk) {
            // No hunk headers (a bare list of changed lines): count every +/- line that isn't a file header.
            for (line in diff.lineSequence()) {
                when {
                    line.startsWith("+++ ") || line.startsWith("--- ") -> Unit
                    line.startsWith("+") -> added++
                    line.startsWith("-") -> removed++
                }
            }
        }
        val files = if (headers == 0 && added + removed > 0) 1 else headers
        return Parsed(DiffStat(files, added, removed), paths.distinct())
    }

    private fun headerPath(line: String, prefix: String): String? {
        val raw = line.substring(4).substringBefore('\t').trim()
        if (raw.isEmpty()) return null
        return if (raw.startsWith(prefix)) raw.removePrefix(prefix) else raw
    }
}
