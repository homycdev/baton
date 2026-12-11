package com.homycdev.baton.ui.screens.session.render

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import kotlin.math.max
import kotlin.math.min

/*
 * ParsedDiff → display chunks for DiffView: one styled code string and one gutter string per
 * chunk, plus the line type of every display line (for full-width line backgrounds).
 */

@Immutable
internal data class DiffColors(
    val text: Color,
    val muted: Color,
    val addFg: Color,
    val delFg: Color,
    val hunk: Color,
)

@Immutable
internal class DiffChunk(
    val code: AnnotatedString,
    val gutter: AnnotatedString,
    val types: List<DiffLineType>,
)

@Immutable
internal class DiffDisplayFile(
    val file: DiffFile,
    val chunks: List<DiffChunk>,
)

@Immutable
internal class DiffDisplay(
    val files: List<DiffDisplayFile>,
    val totalLines: Int,
    val shownLines: Int,
    val additions: Int,
    val deletions: Int,
    /** Characters in the longest shown line (decides whether a wrap toggle is worth showing). */
    val longestLine: Int = 0,
) {
    val hiddenLines: Int get() = totalLines - shownLines
}

internal object DiffLayout {
    const val CHUNK_LINES = 150
    const val EXPANDED_MAX_LINES = 1_500
    const val MAX_LINE_CHARS = 400
}

internal fun buildDiffDisplay(parsed: ParsedDiff, limit: Int, colors: DiffColors): DiffDisplay {
    val total = parsed.lineCount
    var budget = limit.coerceAtLeast(1)
    var shown = 0
    var longest = 0
    val files = ArrayList<DiffDisplayFile>(parsed.files.size)
    for (file in parsed.files) {
        if (budget <= 0) break
        val take = min(budget, file.lines.size)
        val lines = file.lines.subList(0, take)
        for (line in lines) longest = max(longest, line.text.length + 2)
        budget -= take
        shown += take
        files += DiffDisplayFile(file, buildChunks(lines, colors))
    }
    return DiffDisplay(files, total, shown, parsed.additions, parsed.deletions, longest)
}

/**
 * The gutter shows line numbers of the new file only (blank for removed lines), so it reads
 * 4 5 _ _ 6 7 instead of mixing old and new numbering (audit m6).
 */
internal fun diffGutterNumber(line: DiffLine): Int? = when (line.type) {
    DiffLineType.Add -> line.newNumber
    DiffLineType.Context -> line.newNumber ?: line.oldNumber
    else -> null
}

private fun numberFor(line: DiffLine): Int? = diffGutterNumber(line)

private fun buildChunks(lines: List<DiffLine>, colors: DiffColors): List<DiffChunk> {
    if (lines.isEmpty()) return emptyList()
    val digits = max(2, lines.maxOf { numberFor(it) ?: 0 }.toString().length)
    val chunks = ArrayList<DiffChunk>()
    var code = AnnotatedString.Builder()
    var gutter = AnnotatedString.Builder()
    var types = ArrayList<DiffLineType>()

    fun flush() {
        if (types.isEmpty()) return
        chunks += DiffChunk(code.toAnnotatedString(), gutter.toAnnotatedString(), types)
        code = AnnotatedString.Builder()
        gutter = AnnotatedString.Builder()
        types = ArrayList()
    }

    fun appendDisplayLine(type: DiffLineType, sign: Char, content: String, number: String) {
        if (types.size >= DiffLayout.CHUNK_LINES) flush()
        if (types.isNotEmpty()) {
            code.append('\n')
            gutter.append('\n')
        }
        val style = when (type) {
            DiffLineType.Add -> SpanStyle(color = colors.addFg)
            DiffLineType.Del -> SpanStyle(color = colors.delFg)
            DiffLineType.Hunk -> SpanStyle(color = colors.hunk, fontWeight = FontWeight.Medium)
            DiffLineType.NoNewline -> SpanStyle(color = colors.muted, fontStyle = FontStyle.Italic)
            DiffLineType.Meta -> SpanStyle(color = colors.muted)
            DiffLineType.Context -> SpanStyle(color = colors.text)
        }
        code.withStyle(style) {
            if (type == DiffLineType.Add || type == DiffLineType.Del || type == DiffLineType.Context) {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(sign) }
                append(' ')
            }
            append(content)
        }
        val gutterColor = when (type) {
            DiffLineType.Add -> colors.addFg.copy(alpha = 0.75f)
            DiffLineType.Del -> colors.delFg.copy(alpha = 0.75f)
            else -> colors.muted.copy(alpha = 0.7f)
        }
        gutter.withStyle(SpanStyle(color = gutterColor)) { append(number.padStart(digits)) }
        types += type
    }

    for (line in lines) {
        val sign = when (line.type) {
            DiffLineType.Add -> '+'
            DiffLineType.Del -> '-'
            else -> ' '
        }
        val text = line.text.replace("\t", "    ")
        val number = when (line.type) {
            DiffLineType.Hunk -> "…"
            else -> numberFor(line)?.toString() ?: ""
        }
        if (text.length <= DiffLayout.MAX_LINE_CHARS) {
            appendDisplayLine(line.type, sign, text, number)
        } else {
            var a = 0
            var first = true
            while (a < text.length) {
                val b = min(text.length, a + DiffLayout.MAX_LINE_CHARS)
                appendDisplayLine(line.type, if (first) sign else ' ', text.substring(a, b), if (first) number else "")
                first = false
                a = b
            }
        }
    }
    flush()
    return chunks
}
