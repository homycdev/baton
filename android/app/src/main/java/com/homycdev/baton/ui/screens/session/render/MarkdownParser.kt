package com.homycdev.baton.ui.screens.session.render

/*
 * A small, dependency-free markdown parser tuned for agent output (CommonMark + the GFM bits
 * agents actually use: fenced code, tables, task lists, strikethrough, bare URL autolinks).
 *
 * The parser is pure Kotlin (no Android / Compose types) so it can be unit tested on the JVM and
 * run on a background dispatcher. Rendering lives in ui/components/Markdown.kt.
 *
 * Design notes:
 *  - Single newlines inside a paragraph are kept as line breaks (agents rarely hard-wrap prose,
 *    and when they break a line they mean it).
 *  - An unterminated fence runs to the end of the text, so a code block that is still streaming
 *    renders as code instead of flashing as prose.
 */

internal data class MdDocument(val blocks: List<MdBlock>)

internal sealed interface MdBlock {
    data class Heading(val level: Int, val text: MdText) : MdBlock
    data class Paragraph(val text: MdText) : MdBlock
    data class Code(val language: String?, val code: String, val closed: Boolean) : MdBlock
    data class Quote(val blocks: List<MdBlock>) : MdBlock
    data class ListBlock(
        val ordered: Boolean,
        val start: Int,
        val items: List<MdListItem>,
        val tight: Boolean,
    ) : MdBlock
    data class Table(
        val header: List<MdText>,
        val alignments: List<MdAlign>,
        val rows: List<List<MdText>>,
    ) : MdBlock
    data object Rule : MdBlock
}

/** [checked] is null for a normal item, true/false for a GFM task item. */
internal data class MdListItem(val checked: Boolean?, val blocks: List<MdBlock>)

internal enum class MdAlign { Start, Center, End }

/** Plain text plus style ranges ([MdSpan.start] inclusive, [MdSpan.end] exclusive). */
internal data class MdText(val text: String, val spans: List<MdSpan>) {
    companion object {
        val Empty = MdText("", emptyList())
    }
}

internal data class MdSpan(val start: Int, val end: Int, val style: MdStyle)

internal sealed interface MdStyle {
    data object Bold : MdStyle
    data object Italic : MdStyle
    data object Strike : MdStyle
    data object Code : MdStyle
    data class Link(val url: String) : MdStyle
}

internal object MarkdownParser {

    /** Above this size inline emphasis matching is skipped (guards against pathological input). */
    private const val MAX_DELIMITERS = 4_000

    fun parse(source: String): MdDocument {
        val normalized = source
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\t", "    ")
        return MdDocument(parseBlocks(normalized.split('\n')))
    }

    // ------------------------------------------------------------------------------ blocks

    private fun parseBlocks(lines: List<String>): List<MdBlock> {
        val out = mutableListOf<MdBlock>()
        val paragraph = mutableListOf<String>()

        fun flushParagraph() {
            if (paragraph.isEmpty()) return
            out += MdBlock.Paragraph(parseInline(joinParagraph(paragraph)))
            paragraph.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                flushParagraph()
                i++
                continue
            }
            val indent = leadingSpaces(line)
            val trimmed = line.substring(indent)

            // Indented code block (cannot interrupt a paragraph).
            if (indent >= 4 && paragraph.isEmpty()) {
                val body = mutableListOf<String>()
                while (i < lines.size && (lines[i].isBlank() || leadingSpaces(lines[i]) >= 4)) {
                    body += if (lines[i].isBlank()) "" else lines[i].substring(4)
                    i++
                }
                while (body.isNotEmpty() && body.last().isEmpty()) body.removeAt(body.lastIndex)
                out += MdBlock.Code(null, body.joinToString("\n"), closed = true)
                continue
            }

            if (indent < 4) {
                val fence = openingFence(trimmed)
                if (fence != null) {
                    flushParagraph()
                    i++
                    val body = mutableListOf<String>()
                    var closed = false
                    while (i < lines.size) {
                        val l = lines[i]
                        val li = leadingSpaces(l)
                        if (li < 4 && isClosingFence(l.substring(li), fence)) {
                            closed = true
                            i++
                            break
                        }
                        body += removeIndent(l, indent)
                        i++
                    }
                    out += MdBlock.Code(fence.language, body.joinToString("\n"), closed)
                    continue
                }

                val heading = atxHeading(trimmed)
                if (heading != null) {
                    flushParagraph()
                    out += MdBlock.Heading(heading.first, parseInline(heading.second))
                    i++
                    continue
                }

                if (paragraph.isNotEmpty() && isSetextUnderline(trimmed)) {
                    val level = if (trimmed.trim().first() == '=') 1 else 2
                    out += MdBlock.Heading(level, parseInline(joinParagraph(paragraph)))
                    paragraph.clear()
                    i++
                    continue
                }

                if (isThematicBreak(trimmed)) {
                    flushParagraph()
                    out += MdBlock.Rule
                    i++
                    continue
                }

                if (trimmed.startsWith(">")) {
                    flushParagraph()
                    val inner = mutableListOf<String>()
                    while (i < lines.size) {
                        val l = lines[i]
                        val li = leadingSpaces(l)
                        val t = l.substring(li)
                        if (li < 4 && t.startsWith(">")) {
                            val rest = t.substring(1)
                            inner += if (rest.startsWith(" ")) rest.substring(1) else rest
                            i++
                        } else if (t.isNotEmpty() && inner.isNotEmpty() && inner.last().isNotBlank() &&
                            !startsBlock(t)
                        ) {
                            inner += t // lazy continuation of a quoted paragraph
                            i++
                        } else {
                            break
                        }
                    }
                    out += MdBlock.Quote(parseBlocks(inner))
                    continue
                }

                if (trimmed.contains('|') && i + 1 < lines.size) {
                    val alignments = tableDelimiter(lines[i + 1])
                    val header = splitTableRow(trimmed)
                    if (alignments != null && header.size == alignments.size) {
                        flushParagraph()
                        i += 2
                        val rows = mutableListOf<List<MdText>>()
                        while (i < lines.size) {
                            val l = lines[i]
                            if (l.isBlank() || !l.contains('|')) break
                            val t = l.trimStart()
                            if (startsBlock(t) && !t.startsWith("|")) break
                            val cells = splitTableRow(t)
                            rows += List(header.size) { c -> parseInline(cells.getOrElse(c) { "" }) }
                            i++
                        }
                        out += MdBlock.Table(header.map { parseInline(it) }, alignments, rows)
                        continue
                    }
                }

                val marker = listMarker(line)
                if (marker != null &&
                    (paragraph.isEmpty() || (marker.hasContent && (!marker.ordered || marker.number == 1)))
                ) {
                    flushParagraph()
                    i = parseList(lines, i, marker, out)
                    continue
                }
            }

            paragraph += line
            i++
        }
        flushParagraph()
        return out
    }

    private fun joinParagraph(lines: List<String>): String = buildString {
        lines.forEachIndexed { index, raw ->
            var l = raw.trim()
            // A trailing backslash is a CommonMark hard break; we keep every break anyway.
            if (index < lines.lastIndex && l.endsWith("\\") && !l.endsWith("\\\\")) l = l.dropLast(1)
            if (index > 0) append('\n')
            append(l)
        }
    }

    private class ListMarker(
        val indent: Int,
        val ordered: Boolean,
        /** '-', '*', '+' for bullets; '.' or ')' for ordered lists. */
        val char: Char,
        val number: Int,
        val contentOffset: Int,
        val hasContent: Boolean,
    )

    private fun listMarker(line: String): ListMarker? {
        val indent = leadingSpaces(line)
        if (indent > 3) return null
        var p = indent
        if (p >= line.length) return null
        val c = line[p]
        val ordered: Boolean
        val markerChar: Char
        var number = 1
        if (c == '-' || c == '*' || c == '+') {
            ordered = false
            markerChar = c
            p++
        } else if (c.isDigit()) {
            val start = p
            while (p < line.length && line[p].isDigit() && p - start < 9) p++
            if (p >= line.length || (line[p] != '.' && line[p] != ')')) return null
            number = line.substring(start, p).toIntOrNull() ?: return null
            ordered = true
            markerChar = line[p]
            p++
        } else {
            return null
        }
        if (p < line.length && line[p] != ' ') return null
        var spaces = 0
        while (p + spaces < line.length && line[p + spaces] == ' ') spaces++
        val hasContent = p + spaces < line.length
        val offset = if (!hasContent || spaces > 4) p + 1 else p + spaces
        return ListMarker(indent, ordered, markerChar, number, offset, hasContent)
    }

    private fun sameList(a: ListMarker, b: ListMarker) = a.ordered == b.ordered && a.char == b.char

    /** Parses a list starting at [start]; appends it to [out] and returns the next line index. */
    private fun parseList(lines: List<String>, start: Int, first: ListMarker, out: MutableList<MdBlock>): Int {
        val items = mutableListOf<MdListItem>()
        var tight = true
        var i = start
        var marker: ListMarker? = first
        while (marker != null && i < lines.size) {
            val line = lines[i]
            val itemLines = mutableListOf(if (marker.contentOffset < line.length) line.substring(marker.contentOffset) else "")
            val contentIndent = marker.contentOffset
            i++
            var sawBlank = false
            while (i < lines.size) {
                val l = lines[i]
                if (l.isBlank()) {
                    itemLines += ""
                    sawBlank = true
                    i++
                    continue
                }
                val li = leadingSpaces(l)
                if (li >= contentIndent) {
                    itemLines += l.substring(contentIndent)
                    i++
                    continue
                }
                if (sawBlank) break
                val t = l.substring(li)
                if (listMarker(l) == null && !startsBlock(t) && itemLines.last().isNotBlank()) {
                    itemLines += t // lazy paragraph continuation
                    i++
                    continue
                }
                break
            }
            var trailingBlank = 0
            while (itemLines.size > 1 && itemLines.last().isEmpty()) {
                itemLines.removeAt(itemLines.lastIndex)
                trailingBlank++
            }
            // Blank lines between blocks inside the item make the list loose.
            if (itemLines.indexOf("") in 1 until itemLines.lastIndex) tight = false

            var checked: Boolean? = null
            val head = itemLines[0]
            if (head.length >= 3 && head[0] == '[' && head[2] == ']' &&
                (head.length == 3 || head[3] == ' ') && head[1] in " xX"
            ) {
                checked = head[1] != ' '
                itemLines[0] = if (head.length > 4) head.substring(4) else ""
            }
            items += MdListItem(checked, parseBlocks(itemLines))

            val next = if (i < lines.size) listMarker(lines[i]) else null
            marker = if (next != null && sameList(next, first) && next.indent < contentIndent) {
                if (trailingBlank > 0) tight = false
                next
            } else {
                // Give the blank lines back so the caller sees the gap.
                i -= trailingBlank
                null
            }
        }
        out += MdBlock.ListBlock(first.ordered, first.number, items, tight)
        return i
    }

    private class Fence(val char: Char, val length: Int, val language: String?)

    private fun openingFence(t: String): Fence? {
        if (t.length < 3) return null
        val c = t[0]
        if (c != '`' && c != '~') return null
        var n = 0
        while (n < t.length && t[n] == c) n++
        if (n < 3) return null
        val info = t.substring(n).trim()
        if (c == '`' && info.contains('`')) return null
        val language = info.split(' ', '{', ',').firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        return Fence(c, n, language)
    }

    private fun isClosingFence(t: String, fence: Fence): Boolean {
        var n = 0
        while (n < t.length && t[n] == fence.char) n++
        return n >= fence.length && t.substring(n).isBlank()
    }

    private fun atxHeading(t: String): Pair<Int, String>? {
        var level = 0
        while (level < t.length && t[level] == '#') level++
        if (level !in 1..6) return null
        if (level < t.length && t[level] != ' ') return null
        var text = t.substring(level).trim()
        // Optional closing sequence: "## Title ##"
        val closing = Regex("(^|\\s)#+$").find(text)
        if (closing != null) text = text.substring(0, closing.range.first).trim()
        return level to text
    }

    private fun isThematicBreak(t: String): Boolean {
        val s = t.trim()
        if (s.length < 3) return false
        val c = s[0]
        if (c != '-' && c != '*' && c != '_') return false
        var count = 0
        for (ch in s) {
            when (ch) {
                c -> count++
                ' ' -> Unit
                else -> return false
            }
        }
        return count >= 3
    }

    private fun isSetextUnderline(t: String): Boolean {
        val s = t.trim()
        if (s.isEmpty()) return false
        val c = s[0]
        if (c != '=' && c != '-') return false
        return s.all { it == c }
    }

    /** True when [t] (already left-trimmed) begins a block that ends a lazy paragraph. */
    private fun startsBlock(t: String): Boolean =
        t.startsWith(">") || t.startsWith("```") || t.startsWith("~~~") ||
            atxHeading(t) != null || isThematicBreak(t) || listMarker(t)?.hasContent == true

    /** GFM delimiter row ("| --- | :---: |"); returns column alignments or null. */
    private fun tableDelimiter(line: String): List<MdAlign>? {
        val t = line.trim()
        if (!t.contains('|') && !t.contains('-')) return null
        if (!t.contains('|')) return null
        val cells = splitTableRow(t)
        if (cells.isEmpty()) return null
        return cells.map { cell ->
            val c = cell.trim()
            if (c.isEmpty() || !c.all { it == '-' || it == ':' } || !c.contains('-')) return null
            val left = c.startsWith(':')
            val right = c.endsWith(':')
            when {
                left && right -> MdAlign.Center
                right -> MdAlign.End
                else -> MdAlign.Start
            }
        }
    }

    /** Splits a table row on unescaped pipes outside code spans; trims the outer pipes. */
    private fun splitTableRow(row: String): List<String> {
        var s = row.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
        val cells = mutableListOf<String>()
        val cur = StringBuilder()
        var inCode = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length && s[i + 1] == '|' -> {
                    cur.append('|')
                    i += 2
                    continue
                }
                c == '`' -> {
                    inCode = !inCode
                    cur.append(c)
                }
                c == '|' && !inCode -> {
                    cells += cur.toString().trim()
                    cur.clear()
                }
                else -> cur.append(c)
            }
            i++
        }
        cells += cur.toString().trim()
        return cells
    }

    private fun leadingSpaces(s: String): Int {
        var n = 0
        while (n < s.length && s[n] == ' ') n++
        return n
    }

    private fun removeIndent(s: String, max: Int): String {
        var n = 0
        while (n < max && n < s.length && s[n] == ' ') n++
        return s.substring(n)
    }

    // ------------------------------------------------------------------------------ inlines

    private sealed interface Node
    private class TextNode(val text: String) : Node
    private class StyledNode(val style: MdStyle, val children: List<Node>) : Node
    private class Delim(val char: Char, var count: Int, val canOpen: Boolean, val canClose: Boolean) : Node

    fun parseInline(src: String): MdText {
        if (src.isEmpty()) return MdText.Empty
        val nodes = scan(src)
        val sb = StringBuilder()
        val spans = mutableListOf<MdSpan>()
        flatten(nodes, sb, spans)
        spans.sortWith(compareBy<MdSpan> { it.start }.thenByDescending { it.end })
        return MdText(sb.toString(), spans)
    }

    private fun scan(src: String): List<Node> {
        val nodes = mutableListOf<Node>()
        val text = StringBuilder()
        var delimiterCount = 0

        fun flushText() {
            if (text.isNotEmpty()) {
                nodes += TextNode(text.toString())
                text.clear()
            }
        }

        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '\\' && i + 1 < n && isAsciiPunctuation(src[i + 1]) -> {
                    text.append(src[i + 1])
                    i += 2
                }
                c == '`' -> {
                    var run = 0
                    while (i + run < n && src[i + run] == '`') run++
                    val close = findBacktickRun(src, i + run, run)
                    if (close < 0) {
                        text.append(src, i, i + run)
                        i += run
                    } else {
                        var content = src.substring(i + run, close).replace('\n', ' ')
                        if (content.length >= 2 && content.startsWith(" ") && content.endsWith(" ") && content.isNotBlank()) {
                            content = content.substring(1, content.length - 1)
                        }
                        flushText()
                        nodes += StyledNode(MdStyle.Code, listOf(TextNode(content)))
                        i = close + run
                    }
                }
                c == '!' && i + 1 < n && src[i + 1] == '[' -> {
                    val link = parseLink(src, i + 1)
                    if (link != null) {
                        flushText()
                        val alt = link.label.ifBlank { "image" }
                        nodes += StyledNode(MdStyle.Link(link.url), scan(alt))
                        i = link.end
                    } else {
                        text.append(c)
                        i++
                    }
                }
                c == '[' -> {
                    val link = parseLink(src, i)
                    if (link != null) {
                        flushText()
                        nodes += StyledNode(MdStyle.Link(link.url), scan(link.label))
                        i = link.end
                    } else {
                        text.append(c)
                        i++
                    }
                }
                c == '<' -> {
                    val auto = AUTOLINK.matchAt(src, i)
                    val br = BR.matchAt(src, i)
                    when {
                        auto != null -> {
                            flushText()
                            val target = auto.groupValues[1]
                            val url = if (target.contains('@') && !target.contains(':')) "mailto:$target" else target
                            nodes += StyledNode(MdStyle.Link(url), listOf(TextNode(target)))
                            i = auto.range.last + 1
                        }
                        br != null -> {
                            text.append('\n')
                            i = br.range.last + 1
                        }
                        else -> {
                            text.append(c)
                            i++
                        }
                    }
                }
                c == '&' -> {
                    val entity = ENTITY.matchAt(src, i)
                    val decoded = entity?.let { decodeEntity(it.value) }
                    if (entity != null && decoded != null) {
                        text.append(decoded)
                        i = entity.range.last + 1
                    } else {
                        text.append(c)
                        i++
                    }
                }
                (c == 'h' || c == 'w') && (i == 0 || isUrlBoundary(src[i - 1])) -> {
                    val end = bareUrlAt(src, i)
                    if (end == null) {
                        text.append(c)
                        i++
                    } else {
                        val raw = src.substring(i, end)
                        flushText()
                        val url = if (raw.startsWith("www.")) "https://$raw" else raw
                        nodes += StyledNode(MdStyle.Link(url), listOf(TextNode(raw)))
                        i = end
                    }
                }
                c == '*' || c == '_' || (c == '~' && i + 1 < n && src[i + 1] == '~') -> {
                    var run = 0
                    while (i + run < n && src[i + run] == c) run++
                    if (c == '~' && run != 2) {
                        text.append(src, i, i + run)
                        i += run
                    } else {
                        val before = if (i == 0) ' ' else src[i - 1]
                        val after = if (i + run >= n) ' ' else src[i + run]
                        val leftFlanking = !after.isWhitespace() &&
                            (!isPunctuation(after) || before.isWhitespace() || isPunctuation(before))
                        val rightFlanking = !before.isWhitespace() &&
                            (!isPunctuation(before) || after.isWhitespace() || isPunctuation(after))
                        val canOpen: Boolean
                        val canClose: Boolean
                        if (c == '_') {
                            canOpen = leftFlanking && (!rightFlanking || isPunctuation(before))
                            canClose = rightFlanking && (!leftFlanking || isPunctuation(after))
                        } else {
                            canOpen = leftFlanking
                            canClose = rightFlanking
                        }
                        flushText()
                        delimiterCount++
                        nodes += Delim(c, run, canOpen, canClose)
                        i += run
                    }
                }
                else -> {
                    text.append(c)
                    i++
                }
            }
        }
        flushText()
        if (delimiterCount in 1..MAX_DELIMITERS) processEmphasis(nodes)
        return nodes.map { if (it is Delim) TextNode(it.char.toString().repeat(it.count)) else it }
    }

    private fun processEmphasis(nodes: MutableList<Node>) {
        var closerIndex = 0
        while (closerIndex < nodes.size) {
            val closer = nodes[closerIndex] as? Delim
            if (closer == null || !closer.canClose || closer.count == 0) {
                closerIndex++
                continue
            }
            var openerIndex = -1
            var k = closerIndex - 1
            while (k >= 0) {
                val o = nodes[k] as? Delim
                if (o != null && o.char == closer.char && o.canOpen && o.count > 0) {
                    if (closer.char == '~') {
                        if (o.count >= 2 && closer.count >= 2) {
                            openerIndex = k
                            break
                        }
                    } else {
                        val ruleOf3 = (o.canClose || closer.canOpen) &&
                            (o.count + closer.count) % 3 == 0 &&
                            !(o.count % 3 == 0 && closer.count % 3 == 0)
                        if (!ruleOf3) {
                            openerIndex = k
                            break
                        }
                    }
                }
                k--
            }
            if (openerIndex < 0) {
                closerIndex++
                continue
            }
            val opener = nodes[openerIndex] as Delim
            val use = if (closer.char == '~' || (opener.count >= 2 && closer.count >= 2)) 2 else 1
            val style = when {
                closer.char == '~' -> MdStyle.Strike
                use == 2 -> MdStyle.Bold
                else -> MdStyle.Italic
            }
            val inner = nodes.subList(openerIndex + 1, closerIndex).map {
                if (it is Delim) TextNode(it.char.toString().repeat(it.count)) else it
            }
            opener.count -= use
            closer.count -= use
            for (r in closerIndex - 1 downTo openerIndex + 1) nodes.removeAt(r)
            nodes.add(openerIndex + 1, StyledNode(style, inner))
            closerIndex = openerIndex + 2
            if (opener.count == 0) {
                nodes.removeAt(openerIndex)
                closerIndex--
            }
            if (closer.count == 0) {
                nodes.removeAt(closerIndex)
            }
        }
    }

    private fun flatten(nodes: List<Node>, sb: StringBuilder, spans: MutableList<MdSpan>) {
        for (node in nodes) {
            when (node) {
                is TextNode -> sb.append(node.text)
                is StyledNode -> {
                    val start = sb.length
                    flatten(node.children, sb, spans)
                    if (sb.length > start) spans += MdSpan(start, sb.length, node.style)
                }
                is Delim -> sb.append(node.char.toString().repeat(node.count))
            }
        }
    }

    private fun findBacktickRun(src: String, from: Int, run: Int): Int {
        var i = from
        while (i < src.length) {
            if (src[i] == '`') {
                var r = 0
                while (i + r < src.length && src[i + r] == '`') r++
                if (r == run) return i
                i += r
            } else {
                i++
            }
        }
        return -1
    }

    private class LinkParse(val label: String, val url: String, val end: Int)

    /** `[label](url "title")` starting at [open] (the '['). */
    private fun parseLink(src: String, open: Int): LinkParse? {
        var depth = 0
        var i = open
        var closeBracket = -1
        while (i < src.length) {
            val c = src[i]
            when {
                c == '\\' -> i++
                c == '`' -> {
                    var run = 0
                    while (i + run < src.length && src[i + run] == '`') run++
                    val close = findBacktickRun(src, i + run, run)
                    if (close >= 0) i = close + run - 1 else i += run - 1
                }
                c == '[' -> depth++
                c == ']' -> {
                    depth--
                    if (depth == 0) {
                        closeBracket = i
                        break
                    }
                }
                c == '\n' && i + 1 < src.length && src[i + 1] == '\n' -> return null
            }
            i++
        }
        if (closeBracket < 0 || closeBracket + 1 >= src.length || src[closeBracket + 1] != '(') return null
        var p = closeBracket + 2
        while (p < src.length && src[p] == ' ') p++
        val url: String
        if (p < src.length && src[p] == '<') {
            val end = src.indexOf('>', p + 1)
            if (end < 0) return null
            url = src.substring(p + 1, end)
            p = end + 1
        } else {
            val start = p
            var parens = 0
            while (p < src.length) {
                val c = src[p]
                if (c == '\\' && p + 1 < src.length) {
                    p += 2
                    continue
                }
                if (c == ' ' || c == '\n') break
                if (c == '(') parens++
                if (c == ')') {
                    if (parens == 0) break
                    parens--
                }
                p++
            }
            url = src.substring(start, p)
        }
        while (p < src.length && src[p] == ' ') p++
        if (p < src.length && (src[p] == '"' || src[p] == '\'')) {
            val q = src[p]
            val end = src.indexOf(q, p + 1)
            if (end < 0) return null
            p = end + 1
            while (p < src.length && src[p] == ' ') p++
        }
        if (p >= src.length || src[p] != ')') return null
        return LinkParse(src.substring(open + 1, closeBracket), url.trim(), p + 1)
    }

    /** End index (exclusive) of a bare http(s):// or www. URL at [start], or null. */
    private fun bareUrlAt(src: String, start: Int): Int? {
        val prefixLength = when {
            src.startsWith("https://", start) -> 8
            src.startsWith("http://", start) -> 7
            src.startsWith("www.", start) -> 4
            else -> return null
        }
        var end = start + prefixLength
        while (end < src.length && !src[end].isWhitespace() && src[end] != '<' && src[end] != '`') end++
        // Trim trailing punctuation and unbalanced closing parentheses.
        while (end > start + prefixLength) {
            val last = src[end - 1]
            if (last in "?!.,:;*_~'\"") {
                end--
                continue
            }
            if (last == ')') {
                val segment = src.substring(start, end)
                if (segment.count { it == ')' } > segment.count { it == '(' }) {
                    end--
                    continue
                }
            }
            break
        }
        return if (end > start + prefixLength) end else null
    }

    private fun isUrlBoundary(c: Char): Boolean = c.isWhitespace() || c in "(*_~\"'[<"

    private fun isAsciiPunctuation(c: Char): Boolean = c in "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

    private fun isPunctuation(c: Char): Boolean =
        isAsciiPunctuation(c) || Character.getType(c).let {
            it == Character.CONNECTOR_PUNCTUATION.toInt() || it == Character.DASH_PUNCTUATION.toInt() ||
                it == Character.START_PUNCTUATION.toInt() || it == Character.END_PUNCTUATION.toInt() ||
                it == Character.INITIAL_QUOTE_PUNCTUATION.toInt() || it == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                it == Character.OTHER_PUNCTUATION.toInt()
        }

    private val AUTOLINK = Regex("<([a-zA-Z][a-zA-Z0-9+.-]{1,31}:[^\\s<>]*|[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+)>")
    private val BR = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
    private val ENTITY = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z]{2,8});")

    private fun decodeEntity(entity: String): String? {
        val body = entity.substring(1, entity.length - 1)
        return when {
            body.startsWith("#x") || body.startsWith("#X") ->
                body.substring(2).toIntOrNull(16)?.let { codePointString(it) }
            body.startsWith("#") -> body.substring(1).toIntOrNull()?.let { codePointString(it) }
            else -> NAMED_ENTITIES[body]
        }
    }

    private fun codePointString(cp: Int): String? =
        if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "mdash" to "—", "ndash" to "–", "hellip" to "…", "copy" to "©", "reg" to "®", "trade" to "™",
        "rarr" to "→", "larr" to "←", "times" to "×", "middot" to "·", "bull" to "•", "check" to "✓",
    )
}
