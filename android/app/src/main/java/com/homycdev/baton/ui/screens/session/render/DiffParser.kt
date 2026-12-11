package com.homycdev.baton.ui.screens.session.render

/*
 * Unified diff parser (git diff / diff -u / agent patches). Pure Kotlin for JVM tests.
 *
 * Hunk bodies are read using the line counts from the "@@ -a,b +c,d @@" header, so content lines
 * that happen to start with "---" or "+++" are not mistaken for file headers. Diffs without
 * headers (agents often emit bare "+"/"-" lines) still parse, by prefix.
 */

internal enum class DiffLineType { Hunk, Add, Del, Context, NoNewline, Meta }

internal data class DiffLine(
    val type: DiffLineType,
    /** Line content without the +/-/space prefix (hunk header text for [DiffLineType.Hunk]). */
    val text: String,
    val oldNumber: Int? = null,
    val newNumber: Int? = null,
)

internal data class DiffFile(
    val path: String?,
    val oldPath: String?,
    val lines: List<DiffLine>,
    val additions: Int,
    val deletions: Int,
    val isNew: Boolean,
    val isDeleted: Boolean,
    val isBinary: Boolean,
    val isRename: Boolean,
)

internal data class ParsedDiff(val files: List<DiffFile>) {
    val additions: Int get() = files.sumOf { it.additions }
    val deletions: Int get() = files.sumOf { it.deletions }
    val lineCount: Int get() = files.sumOf { it.lines.size }
}

internal object DiffParser {

    private val HUNK = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@(.*)$")

    private class Builder {
        var path: String? = null
        var oldPath: String? = null
        val lines = mutableListOf<DiffLine>()
        var additions = 0
        var deletions = 0
        var isNew = false
        var isDeleted = false
        var isBinary = false
        var isRename = false
        var sawHunk = false

        val isEmpty: Boolean get() = path == null && oldPath == null && lines.isEmpty() && !isBinary

        fun build() = DiffFile(
            path = path ?: oldPath,
            oldPath = oldPath?.takeIf { it != path },
            lines = lines.toList(),
            additions = additions,
            deletions = deletions,
            isNew = isNew,
            isDeleted = isDeleted,
            isBinary = isBinary,
            isRename = isRename,
        )
    }

    fun parse(diff: String): ParsedDiff {
        val files = mutableListOf<DiffFile>()
        var current = Builder()
        var oldLine = 0
        var newLine = 0
        var oldRemaining = 0
        var newRemaining = 0

        fun finish() {
            if (!current.isEmpty) files += current.build()
            current = Builder()
            oldRemaining = 0
            newRemaining = 0
        }

        val lines = diff.replace("\r\n", "\n").split('\n').let {
            if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it
        }
        for (raw in lines) {
            val inHunkBody = oldRemaining > 0 || newRemaining > 0
            if (inHunkBody) {
                val first = raw.firstOrNull()
                when (first) {
                    '+' -> {
                        current.lines += DiffLine(DiffLineType.Add, raw.substring(1), null, newLine++)
                        current.additions++
                        newRemaining--
                        continue
                    }
                    '-' -> {
                        current.lines += DiffLine(DiffLineType.Del, raw.substring(1), oldLine++, null)
                        current.deletions++
                        oldRemaining--
                        continue
                    }
                    ' ', null -> {
                        current.lines += DiffLine(DiffLineType.Context, if (raw.isEmpty()) "" else raw.substring(1), oldLine++, newLine++)
                        oldRemaining--
                        newRemaining--
                        continue
                    }
                    '\\' -> {
                        current.lines += DiffLine(DiffLineType.NoNewline, raw.removePrefix("\\").trim())
                        continue
                    }
                    else -> {
                        // Malformed counts: fall through to header handling.
                        oldRemaining = 0
                        newRemaining = 0
                    }
                }
            }

            when {
                raw.startsWith("diff --git ") -> {
                    finish()
                    val paths = parseGitHeaderPaths(raw.removePrefix("diff --git "))
                    current.oldPath = paths.first
                    current.path = paths.second
                }
                raw.startsWith("--- ") && !current.sawHunk -> {
                    if (current.lines.isNotEmpty()) finish()
                    current.oldPath = cleanPath(raw.removePrefix("--- "))?.also { if (current.path == null) current.path = it }
                    if (raw.removePrefix("--- ").trim().startsWith("/dev/null")) current.isNew = true
                }
                raw.startsWith("--- ") -> {
                    // A new file section without a "diff --git" line.
                    finish()
                    current.oldPath = cleanPath(raw.removePrefix("--- "))
                    current.path = current.oldPath
                    if (raw.removePrefix("--- ").trim().startsWith("/dev/null")) current.isNew = true
                }
                raw.startsWith("+++ ") && !current.sawHunk -> {
                    val p = cleanPath(raw.removePrefix("+++ "))
                    if (raw.removePrefix("+++ ").trim().startsWith("/dev/null")) {
                        current.isDeleted = true
                    } else if (p != null) {
                        current.path = p
                    }
                }
                raw.startsWith("@@") -> {
                    val m = HUNK.find(raw)
                    current.sawHunk = true
                    if (m != null) {
                        oldLine = m.groupValues[1].toInt()
                        val oldCount = m.groupValues[2].ifEmpty { "1" }.toInt()
                        newLine = m.groupValues[3].toInt()
                        val newCount = m.groupValues[4].ifEmpty { "1" }.toInt()
                        oldRemaining = oldCount
                        newRemaining = newCount
                        current.lines += DiffLine(DiffLineType.Hunk, raw)
                    } else {
                        current.lines += DiffLine(DiffLineType.Hunk, raw)
                    }
                }
                raw.startsWith("new file mode") -> current.isNew = true
                raw.startsWith("deleted file mode") -> current.isDeleted = true
                raw.startsWith("rename from ") -> {
                    current.isRename = true
                    current.oldPath = raw.removePrefix("rename from ").trim()
                }
                raw.startsWith("rename to ") -> {
                    current.isRename = true
                    current.path = raw.removePrefix("rename to ").trim()
                }
                raw.startsWith("Binary files ") || raw.startsWith("GIT binary patch") -> current.isBinary = true
                raw.startsWith("index ") || raw.startsWith("similarity index") ||
                    raw.startsWith("dissimilarity index") || raw.startsWith("old mode") ||
                    raw.startsWith("new mode") || raw.startsWith("copy from") || raw.startsWith("copy to") -> Unit
                // Bare patch lines with no hunk header (common in agent output).
                raw.startsWith("+") -> {
                    current.lines += DiffLine(DiffLineType.Add, raw.substring(1))
                    current.additions++
                }
                raw.startsWith("-") -> {
                    current.lines += DiffLine(DiffLineType.Del, raw.substring(1))
                    current.deletions++
                }
                raw.startsWith(" ") -> current.lines += DiffLine(DiffLineType.Context, raw.substring(1))
                raw.startsWith("\\") -> current.lines += DiffLine(DiffLineType.NoNewline, raw.removePrefix("\\").trim())
                raw.isBlank() -> if (current.lines.isNotEmpty()) current.lines += DiffLine(DiffLineType.Context, "")
                else -> current.lines += DiffLine(DiffLineType.Meta, raw)
            }
        }
        finish()
        return ParsedDiff(files)
    }

    /** "a/src/x.kt b/src/x.kt" → ("src/x.kt", "src/x.kt"); tolerant of quoted paths. */
    private fun parseGitHeaderPaths(rest: String): Pair<String?, String?> {
        val s = rest.trim()
        if (s.startsWith("\"")) {
            val parts = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(s).map { it.groupValues[1] }.toList()
            return parts.getOrNull(0)?.let(::stripPrefix) to parts.getOrNull(1)?.let(::stripPrefix)
        }
        val bIndex = s.indexOf(" b/")
        return if (s.startsWith("a/") && bIndex > 0) {
            s.substring(2, bIndex) to s.substring(bIndex + 3)
        } else {
            val mid = s.length / 2
            s.substring(0, mid).trim().let(::stripPrefix) to s.substring(mid).trim().let(::stripPrefix)
        }
    }

    private fun cleanPath(raw: String): String? {
        var p = raw.trim()
        val tab = p.indexOf('\t')
        if (tab >= 0) p = p.substring(0, tab)
        if (p.startsWith("\"") && p.endsWith("\"") && p.length >= 2) p = p.substring(1, p.length - 1)
        if (p == "/dev/null" || p.isEmpty()) return null
        return stripPrefix(p)
    }

    private fun stripPrefix(p: String): String =
        if ((p.startsWith("a/") || p.startsWith("b/")) && p.length > 2) p.substring(2) else p
}
