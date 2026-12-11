package com.homycdev.baton.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.screens.session.LocalRowResize
import com.homycdev.baton.ui.screens.session.render.DiffChunk
import com.homycdev.baton.ui.screens.session.render.DiffColors
import com.homycdev.baton.ui.screens.session.render.DiffDisplay
import com.homycdev.baton.ui.screens.session.render.DiffFile
import com.homycdev.baton.ui.screens.session.render.DiffLayout
import com.homycdev.baton.ui.screens.session.render.DiffLineType
import com.homycdev.baton.ui.screens.session.render.DiffParser
import com.homycdev.baton.ui.screens.session.render.ParsedDiff
import com.homycdev.baton.ui.screens.session.render.buildDiffDisplay
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Contract (owner: ui-session): the first overload's signature is shared with other screens.
/**
 * Unified diff with add/remove/hunk colouring and horizontal scroll. Cuts off after [maxLines]
 * diff lines without an expander of its own (callers add their "Show full diff" toggle); use the
 * overload with `expandable = true` for a built-in "Show all".
 */
@Composable
fun DiffView(
    diff: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    DiffView(diff = diff, lineNumbers = true, modifier = modifier, maxLines = maxLines, expandable = false)
}

/**
 * Unified diff ("git diff", "diff -u" or bare +/- lines): per-file header with +/- counts,
 * hunks, coloured lines with +/- signs (never colour alone), optional line numbers (of the new
 * file), one shared horizontal scroll, and (when [expandable]) "Show all" when longer than
 * [maxLines].
 *
 * Long lines scroll sideways; the wrap toggle wraps them instead (line numbers are hidden while
 * wrapped). [wrap] lets the caller own that choice (null: the view's own toggle, shown when
 * [showWrapToggle] and a line is long).
 */
@Composable
fun DiffView(
    diff: String,
    lineNumbers: Boolean,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    showFileHeaders: Boolean = true,
    textStyle: TextStyle = BatonCode.small,
    expandable: Boolean = true,
    wrap: Boolean? = null,
    showWrapToggle: Boolean = true,
) {
    val baton = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val resize = LocalRowResize.current
    var ownWrap by rememberSaveable { mutableStateOf(false) }
    val wrapped = wrap ?: ownWrap
    val colors = remember(baton, scheme) {
        DiffColors(
            text = scheme.onSurface,
            muted = scheme.onSurfaceVariant,
            addFg = baton.diffAddFg,
            delFg = baton.diffDelFg,
            hunk = baton.diffHunk,
        )
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val collapsible = maxLines != Int.MAX_VALUE
    val limit = if ((expanded && expandable) || !collapsible) DiffLayout.EXPANDED_MAX_LINES else maxLines.coerceAtLeast(1)
    val display = rememberDiffDisplay(diff, limit, colors)

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = baton.codeBg,
        contentColor = scheme.onSurface,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())) {
            when {
                display == null -> Box(Modifier.fillMaxWidth().height(64.dp), contentAlignment = Alignment.Center) {
                    LoadingIndicator(modifier = Modifier.size(36.dp))
                }
                display.files.isEmpty() -> Text(
                    text = "No changes",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                )
                else -> {
                    val headers = showFileHeaders && (display.files.size > 1 || display.files.first().file.path != null)
                    display.files.forEachIndexed { index, f ->
                        if (index > 0) HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.7f))
                        if (headers) DiffFileHeader(f.file)
                        when {
                            f.file.isBinary && f.chunks.isEmpty() -> Text(
                                text = "Binary file not shown",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                            )
                            f.chunks.isEmpty() -> Text(
                                text = if (f.file.isRename) "Renamed without changes" else "No content changes",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                            )
                            else -> DiffBody(f.chunks, lineNumbers && !wrapped, textStyle, wrapped)
                        }
                    }
                    if (wrap == null && showWrapToggle && display.longestLine > WRAP_TOGGLE_CHARS) {
                        WrapRow(
                            wrap = ownWrap,
                            onWrapChange = {
                                resize?.beforeResize(collapsing = !it)
                                ownWrap = it
                                haptics.play(HapticSignature.Tick)
                            },
                        )
                    }
                    if (display.hiddenLines > 0) {
                        when {
                            collapsible && !expanded && expandable -> DiffExpander(
                                text = "Show all ${display.totalLines} lines",
                                up = false,
                                onClick = {
                                    resize?.beforeResize(collapsing = false)
                                    expanded = true
                                    haptics.play(HapticSignature.Tick)
                                },
                            )
                            // Past the hard cap even when fully shown.
                            expanded || !collapsible -> Text(
                                text = "${display.hiddenLines} more lines not shown",
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                            // Cut at maxLines; the caller shows its own toggle.
                            else -> Unit
                        }
                    }
                    if (expandable && expanded && collapsible && display.totalLines > maxLines) {
                        DiffExpander(
                            text = "Show less",
                            up = true,
                            onClick = {
                                resize?.beforeResize(collapsing = true)
                                expanded = false
                                haptics.play(HapticSignature.Tick)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberDiffDisplay(diff: String, limit: Int, colors: DiffColors): DiffDisplay? {
    val heavy = diff.length > 40_000
    val sync = if (!heavy) remember(diff, limit, colors) { buildDiffDisplay(DiffParser.parse(diff), limit, colors) } else null
    val parsed by produceState<ParsedDiff?>(initialValue = null, if (heavy) diff else null) {
        if (heavy) value = withContext(Dispatchers.Default) { DiffParser.parse(diff) }
    }
    val async by produceState<DiffDisplay?>(initialValue = null, parsed, limit, colors) {
        val p = parsed
        if (heavy && p != null) value = withContext(Dispatchers.Default) { buildDiffDisplay(p, limit, colors) }
    }
    return sync ?: async
}

@Composable
private fun DiffFileHeader(file: DiffFile) {
    val baton = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val path = file.path ?: file.oldPath ?: "patch"
    val dir = path.substringBeforeLast('/', missingDelimiterValue = "")
    val name = path.substringAfterLast('/')
    val title = remember(path, scheme) {
        buildAnnotatedString {
            if (dir.isNotEmpty()) withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append("$dir/") }
            withStyle(SpanStyle(color = scheme.onSurface, fontWeight = FontWeight.SemiBold)) { append(name) }
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.InsertDriveFile,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = title,
            style = BatonCode.small,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.weight(1f),
        )
        val badge = when {
            file.isNew -> "New" to baton.idle
            file.isDeleted -> "Deleted" to baton.error
            file.isRename -> "Renamed" to scheme.primary
            file.isBinary -> "Binary" to scheme.onSurfaceVariant
            else -> null
        }
        if (badge != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = badge.first,
                style = MaterialTheme.typography.labelSmall,
                color = badge.second,
                modifier = Modifier
                    .background(badge.second.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (file.additions > 0 || file.deletions > 0) {
            Spacer(Modifier.width(10.dp))
            Row(
                modifier = Modifier.clearAndSetSemantics {
                    contentDescription = "${file.additions} added, ${file.deletions} removed"
                },
            ) {
                Text(
                    text = "+${file.additions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = baton.diffAddFg,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "−${file.deletions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = baton.diffDelFg,
                )
            }
        }
    }
}

@Composable
private fun DiffBody(chunks: List<DiffChunk>, lineNumbers: Boolean, textStyle: TextStyle, wrap: Boolean) {
    val baton = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val addBg = baton.diffAddBg
    val delBg = baton.diffDelBg
    val hunkBg = baton.diffHunk.copy(alpha = 0.09f)
    val layouts = remember(chunks, wrap) { mutableStateListOf<TextLayoutResult?>().apply { repeat(chunks.size) { add(null) } } }
    // Where each diff line starts in its chunk's text (wrapped lines span several layout lines).
    val lineStarts = remember(chunks) {
        chunks.map { chunk ->
            val text = chunk.code.text
            val starts = IntArray(chunk.types.size)
            var line = 0
            for (i in text.indices) {
                if (text[i] == '\n' && line + 1 < starts.size) starts[++line] = i + 1
            }
            starts
        }
    }
    val verticalPad = 6.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                var y = verticalPad.toPx()
                for (ci in chunks.indices) {
                    val layout = layouts.getOrNull(ci) ?: break
                    val types = chunks[ci].types
                    val starts = lineStarts[ci]
                    val textLength = chunks[ci].code.length
                    val n = if (wrap) types.size else minOf(layout.lineCount, types.size)
                    for (li in 0 until n) {
                        val color = when (types[li]) {
                            DiffLineType.Add -> addBg
                            DiffLineType.Del -> delBg
                            DiffLineType.Hunk -> hunkBg
                            else -> Color.Unspecified
                        }
                        if (color == Color.Unspecified) continue
                        val (first, last) = if (wrap) {
                            val start = starts[li].coerceAtMost(textLength)
                            val end = (if (li + 1 < starts.size) starts[li + 1] - 1 else textLength).coerceIn(start, textLength)
                            layout.getLineForOffset(start) to layout.getLineForOffset((end - 1).coerceAtLeast(start))
                        } else {
                            li to li
                        }
                        val top = y + layout.getLineTop(first)
                        val bottom = y + layout.getLineBottom(last)
                        drawRect(color = color, topLeft = Offset(0f, top), size = Size(size.width, bottom - top))
                    }
                    y += layout.size.height
                }
            },
    ) {
        if (lineNumbers) {
            Column(Modifier.padding(start = 10.dp, end = 8.dp, top = verticalPad, bottom = verticalPad)) {
                for (chunk in chunks) {
                    Text(
                        text = chunk.gutter,
                        style = textStyle,
                        color = scheme.onSurfaceVariant,
                        softWrap = false,
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
        SelectionContainer(Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState()))
                    .padding(start = if (lineNumbers) 2.dp else 12.dp, end = 14.dp, top = verticalPad, bottom = verticalPad),
            ) {
                chunks.forEachIndexed { ci, chunk ->
                    Text(
                        text = chunk.code,
                        style = textStyle,
                        softWrap = wrap,
                        onTextLayout = { result -> if (ci < layouts.size) layouts[ci] = result },
                    )
                }
            }
        }
    }
}

/** "Wrap long lines" toggle under a diff. */
@Composable
private fun WrapRow(wrap: Boolean, onWrapChange: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (wrap) "Lines wrapped" else "Long lines scroll sideways",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        IconToggleButton(
            checked = wrap,
            onCheckedChange = onWrapChange,
            colors = IconButtonDefaults.iconToggleButtonColors(
                contentColor = scheme.onSurfaceVariant,
                checkedContentColor = scheme.primary,
            ),
        ) {
            Icon(Icons.AutoMirrored.Rounded.WrapText, contentDescription = "Wrap long lines", modifier = Modifier.size(20.dp))
        }
    }
}

private const val WRAP_TOGGLE_CHARS = 44

@Composable
private fun DiffExpander(text: String, up: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (up) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(text = text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}
