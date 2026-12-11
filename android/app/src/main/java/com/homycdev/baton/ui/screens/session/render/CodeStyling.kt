package com.homycdev.baton.ui.screens.session.render

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Turning raw code / terminal output into display-ready, styled text chunks for CodeBlock.
 * Everything heavy here is pure and safe to run on Dispatchers.Default.
 */

/** Theme-derived colours for syntax tokens and ANSI output. */
@Immutable
internal data class CodePalette(
    val text: Color,
    val muted: Color,
    val background: Color,
    val keyword: Color,
    val string: Color,
    val number: Color,
    val comment: Color,
    val type: Color,
    val function: Color,
    val tag: Color,
    val attribute: Color,
    val variable: Color,
    val added: Color,
    val removed: Color,
    val ansi: List<Color>,
) {
    fun style(kind: TokenKind): SpanStyle = when (kind) {
        TokenKind.Keyword -> SpanStyle(color = keyword, fontWeight = FontWeight.Medium)
        TokenKind.Literal -> SpanStyle(color = number)
        TokenKind.String -> SpanStyle(color = string)
        TokenKind.Number -> SpanStyle(color = number)
        TokenKind.Comment -> SpanStyle(color = comment, fontStyle = FontStyle.Italic)
        TokenKind.Type -> SpanStyle(color = type)
        TokenKind.Function -> SpanStyle(color = function)
        TokenKind.Tag -> SpanStyle(color = tag)
        TokenKind.Attribute -> SpanStyle(color = attribute)
        TokenKind.Variable -> SpanStyle(color = variable)
        TokenKind.Added -> SpanStyle(color = added)
        TokenKind.Removed -> SpanStyle(color = removed)
        TokenKind.Meta -> SpanStyle(color = muted, fontWeight = FontWeight.Medium)
    }

    fun ansiStyle(style: AnsiStyle): SpanStyle {
        val fg = style.foreground?.let { readable(resolve(it)) }
        val bg = style.background?.let { resolve(it).copy(alpha = 0.32f) }
        return SpanStyle(
            color = when {
                fg == null && style.dim -> muted
                fg != null && style.dim -> fg.copy(alpha = 0.7f)
                else -> fg ?: Color.Unspecified
            },
            background = bg ?: Color.Unspecified,
            fontWeight = if (style.bold) FontWeight.Bold else null,
            fontStyle = if (style.italic) FontStyle.Italic else null,
            textDecoration = if (style.underline) TextDecoration.Underline else null,
        )
    }

    private fun resolve(color: AnsiColor): Color = when (color) {
        is AnsiColor.Rgb -> Color(color.r, color.g, color.b)
        is AnsiColor.Indexed -> when (val i = color.index) {
            in 0..15 -> ansi[i]
            in 16..231 -> {
                val n = i - 16
                fun level(x: Int) = if (x == 0) 0 else 55 + x * 40
                Color(level(n / 36), level((n / 6) % 6), level(n % 6))
            }
            else -> {
                val v = 8 + (i - 232).coerceIn(0, 23) * 10
                Color(v, v, v)
            }
        }
    }

    /** Keeps arbitrary terminal colours legible on the code background. */
    private fun readable(color: Color): Color {
        val contrast = abs(color.luminance() - background.luminance())
        return if (contrast < 0.28f) lerp(color, text, 0.55f) else color
    }
}

@Composable
internal fun rememberCodePalette(): CodePalette {
    val baton = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    return remember(baton, scheme) {
        val dark = baton.isDark
        val blue = if (dark) Color(0xFF8AB4F8) else Color(0xFF1A5FB4)
        val text = scheme.onSurface
        val muted = scheme.onSurfaceVariant
        CodePalette(
            text = text,
            muted = muted,
            background = baton.codeBg,
            keyword = scheme.primary,
            string = baton.idle,
            number = baton.waiting,
            comment = muted,
            type = baton.codex,
            function = blue,
            tag = baton.claude,
            attribute = baton.codex,
            variable = baton.codex,
            added = baton.diffAddFg,
            removed = baton.diffDelFg,
            ansi = listOf(
                if (dark) Color(0xFF6E6B7D) else Color(0xFF3B3946), // black
                baton.error, // red
                baton.idle, // green
                baton.waiting, // yellow
                blue, // blue
                scheme.primary, // magenta
                baton.codex, // cyan
                if (dark) text else muted, // white
                muted, // bright black
                if (dark) Color(0xFFFFB4AB) else Color(0xFF93000A),
                if (dark) Color(0xFFA6F0C6) else Color(0xFF145A36),
                if (dark) Color(0xFFFFD99A) else Color(0xFF6B4500),
                if (dark) Color(0xFFB3CEFB) else Color(0xFF0D4A8F),
                if (dark) Color(0xFFD3CBFF) else Color(0xFF4433B8),
                if (dark) Color(0xFFA9E6FF) else Color(0xFF07587E),
                text, // bright white
            ),
        )
    }
}

/** What to show: [limit] lines from the head (or the tail, for live output). */
@Immutable
internal data class CodeRequest(
    val code: String,
    val language: String?,
    val limit: Int,
    val tail: Boolean,
    val wrap: Boolean,
)

@Immutable
internal class CodeModel(
    /** Display text split into chunks of at most [CodeLayout.CHUNK_LINES] lines. */
    val chunks: List<AnnotatedString>,
    val totalLines: Int,
    val hiddenBefore: Int,
    val hiddenAfter: Int,
    /** Longest source line (characters) in the window, used to offer "wrap lines". */
    val longestLine: Int,
    /** The window was cut inside a line because it was enormous. */
    val truncated: Boolean,
)

internal object CodeLayout {
    /** Lines longer than this are hard-broken for display when not soft-wrapping. */
    const val MAX_LINE_CHARS = 400
    const val CHUNK_LINES = 120
    const val MAX_WINDOW_CHARS = 120_000
    const val EXPANDED_MAX_LINES = 800

    /** Above this size (and when showing many lines) the model is built off the main thread. */
    const val SYNC_MAX_CHARS = 24_000
    const val SYNC_MAX_LINES = 80
}

/** Builds (or reuses) the display model; large requests are prepared on a background thread. */
@Composable
internal fun rememberCodeModel(request: CodeRequest, palette: CodePalette): CodeModel? {
    val heavy = request.code.length > CodeLayout.SYNC_MAX_CHARS && request.limit > CodeLayout.SYNC_MAX_LINES
    val sync = if (!heavy) remember(request, palette) { buildCodeModel(request, palette) } else null
    val async by produceState<CodeModel?>(initialValue = null, if (heavy) request else null, palette) {
        if (heavy) value = withContext(Dispatchers.Default) { buildCodeModel(request, palette) }
    }
    return sync ?: async
}

/** Plain text for the clipboard: escapes removed, capped to what a binder transaction accepts. */
internal fun plainTextForCopy(code: String, tail: Boolean): String {
    val plain = if (Ansi.containsEscapes(code)) Ansi.parse(code).text else code
    val cap = 200_000 // stays well under the binder transaction limit
    return when {
        plain.length <= cap -> plain
        tail -> plain.takeLast(cap)
        else -> plain.take(cap)
    }
}

internal fun buildCodeModel(request: CodeRequest, palette: CodePalette): CodeModel {
    val src = request.code.trimEnd('\n', '\r')
    if (src.isEmpty()) return CodeModel(emptyList(), 0, 0, 0, 0, false)

    // Line starts.
    var newlines = 0
    var idx = src.indexOf('\n')
    while (idx >= 0) {
        newlines++
        idx = src.indexOf('\n', idx + 1)
    }
    val starts = IntArray(newlines + 1)
    var k = 1
    idx = src.indexOf('\n')
    while (idx >= 0) {
        starts[k++] = idx + 1
        idx = src.indexOf('\n', idx + 1)
    }
    val total = starts.size
    fun lineEnd(i: Int) = if (i + 1 < total) starts[i + 1] - 1 else src.length

    val limit = request.limit.coerceAtLeast(1)
    var from = if (request.tail) max(0, total - limit) else 0
    var to = if (request.tail) total else min(total, limit)
    while (to - from > 1 && lineEnd(to - 1) - starts[from] > CodeLayout.MAX_WINDOW_CHARS) {
        if (request.tail) from++ else to--
    }
    var window = src.substring(starts[from], lineEnd(to - 1))
    var truncated = false
    if (window.length > CodeLayout.MAX_WINDOW_CHARS) {
        window = if (request.tail) window.takeLast(CodeLayout.MAX_WINDOW_CHARS) else window.take(CodeLayout.MAX_WINDOW_CHARS)
        truncated = true
    }
    if (window.indexOf('\t') >= 0) window = window.replace("\t", "    ")

    val styled: AnnotatedString = if (Ansi.containsEscapes(window)) {
        val parsed = Ansi.parse(window)
        buildAnnotatedString {
            append(parsed.text)
            for (run in parsed.runs) addStyle(palette.ansiStyle(run.style), run.start, run.end)
        }
    } else {
        val tokens = SyntaxHighlighter.highlight(window, request.language)
        if (tokens.isEmpty()) {
            AnnotatedString(window)
        } else {
            buildAnnotatedString {
                append(window)
                for (t in tokens) addStyle(palette.style(t.kind), t.start, t.end)
            }
        }
    }

    // Longest line + optional hard wrapping.
    var longest = 0
    var needsBreak = false
    run {
        var lineStart = 0
        val text = styled.text
        while (lineStart <= text.length) {
            val nl = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            val len = nl - lineStart
            if (len > longest) longest = len
            if (len > CodeLayout.MAX_LINE_CHARS) needsBreak = true
            lineStart = nl + 1
        }
    }
    val display = if (needsBreak && !request.wrap) hardBreak(styled, CodeLayout.MAX_LINE_CHARS) else styled

    return CodeModel(
        chunks = chunkLines(display, CodeLayout.CHUNK_LINES),
        totalLines = total,
        hiddenBefore = from,
        hiddenAfter = total - to,
        longestLine = longest,
        truncated = truncated,
    )
}

/** Inserts line breaks into lines longer than [max] (styles preserved). */
internal fun hardBreak(text: AnnotatedString, max: Int): AnnotatedString = buildAnnotatedString {
    val raw = text.text
    var lineStart = 0
    var first = true
    while (lineStart <= raw.length) {
        val nl = raw.indexOf('\n', lineStart).let { if (it < 0) raw.length else it }
        if (!first) append('\n')
        first = false
        var a = lineStart
        if (nl - a <= max) {
            append(text.subSequence(a, nl))
        } else {
            while (a < nl) {
                val b = min(nl, a + max)
                if (a != lineStart) append('\n')
                append(text.subSequence(a, b))
                a = b
            }
        }
        lineStart = nl + 1
    }
}

/** Splits [text] into pieces of at most [lines] lines (no trailing newline in a piece). */
internal fun chunkLines(text: AnnotatedString, lines: Int): List<AnnotatedString> {
    val raw = text.text
    if (raw.isEmpty()) return listOf(text)
    val out = ArrayList<AnnotatedString>()
    var chunkStart = 0
    var count = 0
    var i = raw.indexOf('\n')
    while (i >= 0) {
        count++
        if (count == lines) {
            out += text.subSequence(chunkStart, i)
            chunkStart = i + 1
            count = 0
        }
        i = raw.indexOf('\n', i + 1)
    }
    if (chunkStart <= raw.length) {
        if (chunkStart < raw.length || out.isEmpty()) out += text.subSequence(chunkStart, raw.length)
    }
    return out
}
