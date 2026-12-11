package com.homycdev.baton.ui.components

import android.content.ClipData
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.screens.session.LocalRowResize
import com.homycdev.baton.ui.screens.session.render.CodeLayout
import com.homycdev.baton.ui.screens.session.render.CodeModel
import com.homycdev.baton.ui.screens.session.render.CodePalette
import com.homycdev.baton.ui.screens.session.render.CodeRequest
import com.homycdev.baton.ui.screens.session.render.plainTextForCopy
import com.homycdev.baton.ui.screens.session.render.rememberCodeModel
import com.homycdev.baton.ui.screens.session.render.rememberCodePalette
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Contract (owner: ui-session): the first overload's signature is shared with other screens.
/** Monospace block with optional language label, copy button and line limit with "Show all". */
@Composable
fun CodeBlock(
    code: String,
    modifier: Modifier = Modifier,
    language: String? = null,
    maxLines: Int = Int.MAX_VALUE,
) {
    CodeBlock(code = code, showTail = false, modifier = modifier, language = language, maxLines = maxLines)
}

/**
 * Code or terminal output.
 *
 * - [showTail]: when collapsed, show the *last* [maxLines] lines (live command output) instead of
 *   the first ones.
 * - [language] drives syntax highlighting and is the header label unless [label] is given.
 * - ANSI colour escapes in terminal output are rendered; other escapes are dropped.
 * - Long lines scroll horizontally (toggle "wrap lines" in the header); text is selectable and
 *   the copy button copies everything, not just what is shown.
 */
@Composable
fun CodeBlock(
    code: String,
    showTail: Boolean,
    modifier: Modifier = Modifier,
    language: String? = null,
    maxLines: Int = Int.MAX_VALUE,
    label: String? = null,
    textStyle: TextStyle = BatonCode.body,
    containerColor: Color = Color.Unspecified,
) {
    val palette = rememberCodePalette()
    val haptics = LocalHaptics.current
    // Inside the transcript: keep the row's header in place while the block grows or shrinks.
    val resize = LocalRowResize.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    var wrap by rememberSaveable { mutableStateOf(false) }
    val collapsible = maxLines != Int.MAX_VALUE
    val limit = if (expanded || !collapsible) CodeLayout.EXPANDED_MAX_LINES else maxLines.coerceAtLeast(1)
    val model = rememberCodeModel(CodeRequest(code, language, limit, showTail, wrap), palette)
    val container = if (containerColor.isSpecified) containerColor else LocalBatonColors.current.codeBg
    val headerLabel = label ?: language?.trim()?.lowercase().orEmpty()

    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = container,
        contentColor = palette.text,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())) {
            CodeHeader(
                label = headerLabel,
                showWrapToggle = (model?.longestLine ?: 0) > 44,
                wrap = wrap,
                onWrapChange = {
                    resize?.beforeResize(collapsing = !it)
                    wrap = it
                    haptics.play(HapticSignature.Tick)
                },
                code = code,
                tail = showTail,
            )
            when {
                model == null -> Box(Modifier.fillMaxWidth().height(64.dp), contentAlignment = Alignment.Center) {
                    LoadingIndicator(modifier = Modifier.size(36.dp))
                }
                model.totalLines == 0 -> Text(
                    text = "(empty)",
                    style = textStyle,
                    color = palette.muted,
                    fontStyle = FontStyle.Italic,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                )
                else -> {
                    // "Expanded" also covers blocks without a line limit: past the hard cap there is
                    // nothing more to reveal, only a note.
                    val showingAll = expanded || !collapsible
                    if (model.hiddenBefore > 0) {
                        if (!showingAll) {
                            ExpanderRow(
                                text = "Show ${model.hiddenBefore} earlier ${if (model.hiddenBefore == 1) "line" else "lines"}",
                                expandUp = true,
                                onClick = {
                                    resize?.beforeResize(collapsing = false)
                                    expanded = true
                                    haptics.play(HapticSignature.Tick)
                                },
                            )
                        } else {
                            OmittedNote("${model.hiddenBefore} earlier lines not shown · copy to get everything")
                        }
                    }
                    CodeBody(
                        model = model,
                        palette = palette,
                        textStyle = textStyle,
                        wrap = wrap,
                        fadeTop = model.hiddenBefore > 0 && !showingAll,
                        fadeBottom = model.hiddenAfter > 0 && !showingAll,
                        fadeColor = container,
                    )
                    if (model.hiddenAfter > 0) {
                        if (!showingAll) {
                            ExpanderRow(
                                text = "Show all ${model.totalLines} lines",
                                expandUp = false,
                                onClick = {
                                    resize?.beforeResize(collapsing = false)
                                    expanded = true
                                    haptics.play(HapticSignature.Tick)
                                },
                            )
                        } else {
                            OmittedNote("${model.hiddenAfter} more lines not shown · copy to get everything")
                        }
                    } else if (model.truncated) {
                        OmittedNote("Very long output shortened · copy to get everything")
                    }
                    if (expanded && collapsible && model.totalLines > maxLines) {
                        ExpanderRow(
                            text = "Show less",
                            expandUp = true,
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
private fun CodeHeader(
    label: String,
    showWrapToggle: Boolean,
    wrap: Boolean,
    onWrapChange: (Boolean) -> Unit,
    code: String,
    tail: Boolean,
) {
    val haptics = LocalHaptics.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (showWrapToggle) {
            IconToggleButton(
                checked = wrap,
                onCheckedChange = onWrapChange,
                colors = IconButtonDefaults.iconToggleButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    checkedContentColor = MaterialTheme.colorScheme.primary,
                ),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.WrapText,
                    contentDescription = "Wrap long lines",
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        IconButton(
            onClick = {
                scope.launch {
                    val text = withContext(Dispatchers.Default) { plainTextForCopy(code, tail) }
                    try {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label.ifBlank { "code" }, text)))
                        copied = true
                        haptics.play(HapticSignature.Tick)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RuntimeException) {
                        // Clipboard unavailable (background restrictions or an oversized clip).
                        copied = false
                    }
                }
            },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            colors = IconButtonDefaults.iconButtonColors(
                contentColor = if (copied) LocalBatonColors.current.idle else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) {
            Icon(
                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                contentDescription = if (copied) "Copied" else "Copy",
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun CodeBody(
    model: CodeModel,
    palette: CodePalette,
    textStyle: TextStyle,
    wrap: Boolean,
    fadeTop: Boolean,
    fadeBottom: Boolean,
    fadeColor: Color,
) {
    val scroll = rememberScrollState()
    Box(
        Modifier
            .fillMaxWidth()
            .drawWithContent {
                drawContent()
                val fade = 28.dp.toPx().coerceAtMost(size.height / 2f)
                if (fadeBottom) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(fadeColor.copy(alpha = 0f), fadeColor),
                            startY = size.height - fade,
                            endY = size.height,
                        ),
                        topLeft = Offset(0f, size.height - fade),
                        size = Size(size.width, fade),
                    )
                }
                if (fadeTop) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(fadeColor, fadeColor.copy(alpha = 0f)),
                            startY = 0f,
                            endY = fade,
                        ),
                        size = Size(size.width, fade),
                    )
                }
            },
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (wrap) Modifier else Modifier.horizontalScroll(scroll))
                    .padding(start = 14.dp, end = 14.dp, top = 0.dp, bottom = if (fadeBottom) 4.dp else 12.dp),
            ) {
                for (chunk in model.chunks) {
                    Text(text = chunk, style = textStyle, color = palette.text, softWrap = wrap)
                }
            }
        }
    }
}

@Composable
private fun ExpanderRow(text: String, expandUp: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Icon(
            imageVector = if (expandUp) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(text = text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun OmittedNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 10.dp),
    )
}
