package com.homycdev.baton.ui.screens.session.render

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.homycdev.baton.ui.components.CodeBlock
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.BatonFonts
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

/*
 * Compose rendering of MarkdownParser output, used by MarkdownText. Parsing is memoized by text
 * (LRU) and moved off the main thread for very long messages; each block's styled text is
 * remembered by the block itself, so a streaming message only rebuilds its last block.
 */

private object MarkdownCache {
    private const val MAX_ENTRIES = 96
    private const val MAX_CACHED_LENGTH = 200_000

    private val map = object : LinkedHashMap<String, MdDocument>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MdDocument>?): Boolean = size > MAX_ENTRIES
    }

    fun get(text: String): MdDocument? = synchronized(map) { map[text] }

    fun parse(text: String): MdDocument {
        get(text)?.let { return it }
        val doc = MarkdownParser.parse(text)
        if (text.length <= MAX_CACHED_LENGTH) synchronized(map) { map[text] = doc }
        return doc
    }
}

/** Texts up to this length are parsed synchronously (well under a millisecond for chat-sized text). */
private const val SYNC_PARSE_MAX = 16_000

private const val CARET_ID = "baton.caret"

/** Lines a fenced code block shows before "Show all". */
private const val CODE_BLOCK_LINES = 24

@Composable
private fun rememberMarkdown(text: String): MdDocument {
    val sync = remember(text) {
        if (text.length <= SYNC_PARSE_MAX) MarkdownCache.parse(text) else MarkdownCache.get(text)
    }
    var async by remember { mutableStateOf<Pair<String, MdDocument>?>(null, referentialEqualityPolicy()) }
    val last = remember { arrayOfNulls<MdDocument>(1) }
    LaunchedEffect(text, sync == null) {
        if (sync == null) {
            val doc = withContext(Dispatchers.Default) { MarkdownCache.parse(text) }
            async = text to doc
        }
    }
    val result = sync
        ?: async?.takeIf { it.first == text }?.second
        ?: last[0]
        ?: async?.second
        ?: plainDocument(text)
    SideEffect { last[0] = result }
    return result
}

/** Shown only for the first frames of a very long message while it is parsed in the background. */
private fun plainDocument(text: String) = MdDocument(listOf(MdBlock.Paragraph(MdText(text.take(4_000), emptyList()))))

@Immutable
internal class MdTheme(
    val body: TextStyle,
    val headings: List<TextStyle>,
    val codeSpan: SpanStyle,
    val links: TextLinkStyles,
    val accent: Color,
    val muted: Color,
    val rule: Color,
    val quoteBar: Color,
    val tableHeader: Color,
    val tableBorder: Color,
) {
    fun withColor(color: Color): MdTheme = MdTheme(
        body = body.copy(color = color),
        headings = headings.map { it.copy(color = color) },
        codeSpan = codeSpan,
        links = links,
        accent = accent,
        muted = muted,
        rule = rule,
        quoteBar = quoteBar,
        tableHeader = tableHeader,
        tableBorder = tableBorder,
    )
}

private fun TextUnit.orDefault(default: TextUnit): TextUnit = if (isSpecified) this else default

@Composable
private fun rememberMdTheme(base: TextStyle): MdTheme {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    return remember(base, scheme, baton) {
        val size = base.fontSize.orDefault(16.sp)
        val lineHeight = base.lineHeight.orDefault(size * 1.5f)
        fun heading(scale: Float, color: Color = base.color) = base.copy(
            fontSize = size * scale,
            lineHeight = if (scale <= 1f) lineHeight * scale else size * scale * 1.36f,
            fontWeight = FontWeight.SemiBold,
            color = color,
        )
        MdTheme(
            body = base,
            headings = listOf(
                heading(1.3f),
                heading(1.18f),
                heading(1.07f),
                heading(1.0f),
                heading(0.94f, scheme.onSurfaceVariant),
                heading(0.9f, scheme.onSurfaceVariant),
            ),
            codeSpan = SpanStyle(
                fontFamily = BatonFonts.mono,
                fontSize = 0.88.em,
                background = if (baton.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f),
            ),
            links = TextLinkStyles(
                style = SpanStyle(color = scheme.primary, textDecoration = TextDecoration.Underline),
                pressedStyle = SpanStyle(color = scheme.primary, background = scheme.primary.copy(alpha = 0.12f), textDecoration = TextDecoration.Underline),
            ),
            accent = scheme.primary,
            muted = scheme.onSurfaceVariant,
            rule = scheme.outlineVariant,
            quoteBar = scheme.primary.copy(alpha = 0.45f),
            tableHeader = scheme.surfaceContainerHigh,
            tableBorder = scheme.outlineVariant,
        )
    }
}

private fun isOpenableUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")
}

private fun openUrl(context: Context, url: String) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        // No browser or mail app: nothing sensible to do on a phone.
    } catch (e: SecurityException) {
        // Blocked by the system or a work profile policy.
    }
}

internal fun MdText.toAnnotated(theme: MdTheme, listener: LinkInteractionListener?): AnnotatedString {
    if (spans.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        append(text)
        for (span in spans) {
            if (span.start >= span.end || span.end > text.length) continue
            when (val s = span.style) {
                MdStyle.Bold -> addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), span.start, span.end)
                MdStyle.Italic -> addStyle(SpanStyle(fontStyle = FontStyle.Italic), span.start, span.end)
                MdStyle.Strike -> addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), span.start, span.end)
                MdStyle.Code -> addStyle(theme.codeSpan, span.start, span.end)
                is MdStyle.Link ->
                    if (listener != null && isOpenableUrl(s.url)) {
                        addLink(LinkAnnotation.Url(s.url, theme.links, listener), span.start, span.end)
                    } else {
                        addStyle(SpanStyle(color = theme.accent), span.start, span.end)
                    }
            }
        }
    }
}

/** The last block that renders as inline text (where a streaming caret can sit), if any. */
private fun lastTextLeaf(blocks: List<MdBlock>): MdBlock? = when (val last = blocks.lastOrNull()) {
    null -> null
    is MdBlock.Paragraph, is MdBlock.Heading -> last
    is MdBlock.Quote -> lastTextLeaf(last.blocks)
    is MdBlock.ListBlock -> last.items.lastOrNull()?.blocks?.let(::lastTextLeaf)
    else -> null
}

/**
 * Markdown document. [streaming] adds a soft blinking caret after the last word (or below the
 * content when the message ends in a code block or table).
 */
@Composable
internal fun MarkdownDocument(
    text: String,
    modifier: Modifier,
    color: Color,
    streaming: Boolean,
    selectable: Boolean,
) {
    val doc = rememberMarkdown(text)
    val base = LocalTextStyle.current
    val resolvedColor = color.takeOrElse { base.color.takeOrElse { LocalContentColor.current } }
    val theme = rememberMdTheme(remember(base, resolvedColor) { base.copy(color = resolvedColor) })
    val context = LocalContext.current
    val listener = remember(context) {
        object : LinkInteractionListener {
            override fun onClick(link: LinkAnnotation) {
                if (link is LinkAnnotation.Url) openUrl(context, link.url)
            }
        }
    }
    val caretTarget = if (streaming) lastTextLeaf(doc.blocks) else null
    val content: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MdBlocks(doc.blocks, theme, listener, caretTarget, streaming, depth = 0)
            if (streaming && caretTarget == null) StandaloneCaret(theme.accent)
        }
    }
    if (selectable) {
        SelectionContainer(modifier) { content() }
    } else {
        Box(modifier) { content() }
    }
}

@Composable
private fun MdBlocks(
    blocks: List<MdBlock>,
    theme: MdTheme,
    listener: LinkInteractionListener,
    caret: MdBlock?,
    streaming: Boolean,
    depth: Int,
) {
    blocks.forEachIndexed { index, block ->
        val last = index == blocks.lastIndex
        when (block) {
            is MdBlock.Paragraph -> MdTextBlock(block.text, theme.body, theme, listener, caret = block === caret)
            is MdBlock.Heading -> MdTextBlock(
                text = block.text,
                style = theme.headings[(block.level - 1).coerceIn(0, 5)],
                theme = theme,
                listener = listener,
                caret = block === caret,
                modifier = Modifier
                    .semantics { heading() }
                    .padding(top = if (index > 0) 6.dp else 0.dp),
            )
            is MdBlock.Code -> CodeBlock(
                code = block.code,
                showTail = streaming && last && !block.closed,
                modifier = Modifier.fillMaxWidth(),
                language = block.language,
                maxLines = CODE_BLOCK_LINES,
                textStyle = if (depth > 0) BatonCode.small else BatonCode.body,
            )
            is MdBlock.Quote -> Column(
                modifier = Modifier
                    .drawBehind {
                        drawRoundRect(
                            color = theme.quoteBar,
                            topLeft = Offset.Zero,
                            size = Size(3.dp.toPx(), size.height),
                            cornerRadius = CornerRadius(1.5.dp.toPx()),
                        )
                    }
                    .padding(start = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val quoted = remember(theme) { theme.withColor(theme.muted) }
                MdBlocks(block.blocks, quoted, listener, caret, streaming, depth + 1)
            }
            is MdBlock.ListBlock -> MdList(block, theme, listener, caret, streaming, depth)
            is MdBlock.Table -> MdTable(block, theme, listener)
            MdBlock.Rule -> HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = theme.rule)
        }
    }
}

@Composable
private fun MdTextBlock(
    text: MdText,
    style: TextStyle,
    theme: MdTheme,
    listener: LinkInteractionListener,
    caret: Boolean,
    modifier: Modifier = Modifier,
) {
    val annotated = remember(text, theme, caret) {
        val built = text.toAnnotated(theme, listener)
        if (!caret) {
            built
        } else {
            buildAnnotatedString {
                append(built)
                if (built.isNotEmpty()) append(' ')
                appendInlineContent(CARET_ID, "▍")
            }
        }
    }
    if (caret) {
        val inline = remember(theme.accent) {
            mapOf(
                CARET_ID to InlineTextContent(
                    Placeholder(width = 0.5.em, height = 1.05.em, placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter),
                ) { CaretBar(theme.accent) },
            )
        }
        Text(text = annotated, style = style, inlineContent = inline, modifier = modifier)
    } else {
        Text(text = annotated, style = style, modifier = modifier)
    }
}

@Composable
private fun CaretBar(color: Color) {
    // A still caret when "Remove animations" is on (audit m16).
    val alpha = if (com.homycdev.baton.ui.screens.session.LocalReducedMotion.current) {
        null
    } else {
        val transition = rememberInfiniteTransition(label = "caret")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.15f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 520), RepeatMode.Reverse),
            label = "caretAlpha",
        )
    }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer { this.alpha = alpha?.value ?: 0.8f }
            .background(color, RoundedCornerShape(2.dp)),
    )
}

@Composable
private fun StandaloneCaret(color: Color) {
    Box(Modifier.size(width = 9.dp, height = 18.dp)) { CaretBar(color) }
}

@Composable
private fun MdList(
    list: MdBlock.ListBlock,
    theme: MdTheme,
    listener: LinkInteractionListener,
    caret: MdBlock?,
    streaming: Boolean,
    depth: Int,
) {
    val density = LocalDensity.current
    val fontSize = theme.body.fontSize.orDefault(16.sp)
    val lineHeight = theme.body.lineHeight.orDefault(fontSize * 1.5f)
    val em: Dp = with(density) { fontSize.toDp() }
    val lineHeightDp: Dp = with(density) { lineHeight.toDp() }
    val lastNumber = list.start + list.items.size - 1
    val markerWidth: Dp = when {
        list.items.any { it.checked != null } -> em * 1.6f
        list.ordered -> em * (0.62f * (lastNumber.toString().length + 1)) + 6.dp
        else -> em * 1.25f
    }
    val itemSpacing = if (list.tight) 4.dp else 10.dp
    val markerStyle = remember(theme) { theme.body.copy(color = theme.muted, fontFeatureSettings = "tnum") }
    Column(verticalArrangement = Arrangement.spacedBy(itemSpacing)) {
        list.items.forEachIndexed { index, item ->
            Row {
                Box(
                    modifier = Modifier.width(markerWidth).height(lineHeightDp),
                    contentAlignment = if (list.ordered) Alignment.CenterEnd else Alignment.Center,
                ) {
                    when {
                        item.checked != null -> Icon(
                            imageVector = if (item.checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                            contentDescription = if (item.checked) "Done" else "Not done",
                            tint = if (item.checked) theme.accent else theme.muted,
                            modifier = Modifier.size(em * 1.15f),
                        )
                        list.ordered -> Text(
                            text = "${list.start + index}.",
                            style = markerStyle,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            modifier = Modifier.padding(end = 6.dp),
                        )
                        else -> Text(
                            text = when (depth % 3) {
                                0 -> "•"
                                1 -> "◦"
                                else -> "▪"
                            },
                            style = markerStyle,
                            maxLines = 1,
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(if (list.tight) 4.dp else 8.dp),
                ) {
                    val itemTheme = if (item.checked == true) remember(theme) { theme.withColor(theme.muted) } else theme
                    MdBlocks(item.blocks, itemTheme, listener, caret, streaming, depth + 1)
                }
            }
        }
    }
}

@Composable
private fun MdTable(table: MdBlock.Table, theme: MdTheme, listener: LinkInteractionListener) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val headerStyle = remember(theme) { theme.body.copy(fontWeight = FontWeight.SemiBold) }
    val cellStyle = theme.body
    val header = remember(table, theme) { table.header.map { it.toAnnotated(theme, listener) } }
    val rows = remember(table, theme) { table.rows.map { row -> row.map { it.toAnnotated(theme, listener) } } }
    val widths: List<Dp> = remember(table, theme, density) {
        val maxPx = with(density) { 260.dp.roundToPx() }
        val minPx = with(density) { 40.dp.roundToPx() }
        header.indices.map { c ->
            var w = measurer.measure(header[c], style = headerStyle, softWrap = false, maxLines = 1).size.width
            for (row in rows.take(60)) {
                if (w >= maxPx) break
                val cell = row.getOrNull(c) ?: continue
                if (cell.isEmpty()) continue
                w = max(w, measurer.measure(cell, style = cellStyle, softWrap = false, maxLines = 1).size.width)
            }
            with(density) { w.coerceIn(minPx, maxPx).toDp() + 1.dp }
        }
    }
    val shape = RoundedCornerShape(12.dp)
    Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Column(
            Modifier
                .width(IntrinsicSize.Max)
                .clip(shape)
                .border(1.dp, theme.tableBorder, shape),
        ) {
            Row(Modifier.fillMaxWidth().background(theme.tableHeader)) {
                header.forEachIndexed { c, cell ->
                    MdTableCell(cell, headerStyle, widths[c], table.alignments.getOrNull(c) ?: MdAlign.Start)
                }
            }
            rows.forEach { row ->
                HorizontalDivider(color = theme.tableBorder)
                Row(Modifier.fillMaxWidth()) {
                    header.indices.forEach { c ->
                        MdTableCell(row.getOrNull(c) ?: AnnotatedString(""), cellStyle, widths[c], table.alignments.getOrNull(c) ?: MdAlign.Start)
                    }
                }
            }
        }
    }
}

@Composable
private fun MdTableCell(text: AnnotatedString, style: TextStyle, width: Dp, align: MdAlign) {
    Text(
        text = text,
        style = style,
        textAlign = when (align) {
            MdAlign.Start -> TextAlign.Start
            MdAlign.Center -> TextAlign.Center
            MdAlign.End -> TextAlign.End
        },
        modifier = Modifier
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .width(width),
    )
}
