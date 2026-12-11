package com.homycdev.baton.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.homycdev.baton.ui.screens.session.render.MarkdownDocument

// Contract (owner: ui-session): the first overload's signature is shared with other screens.
/** Lightweight markdown: headings, emphasis, inline code, fenced code (copy), lists, quotes, links. */
@Composable
fun MarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
) {
    MarkdownText(text = text, streaming = false, modifier = modifier, color = color)
}

/**
 * Markdown as agents write it: headings, paragraphs, bold / italic / strikethrough, inline code,
 * fenced code blocks (language label, copy, "Show all"), bullet / numbered / task lists with
 * nesting, block quotes, links (open in the browser), rules and tables (horizontally
 * scrollable). Text is selectable unless [selectable] is false. Uses `LocalTextStyle` as the
 * body style and [color] (or the local content colour).
 *
 * [streaming] shows a soft blinking caret at the end, for messages still being written.
 */
@Composable
fun MarkdownText(
    text: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    selectable: Boolean = true,
) {
    MarkdownDocument(text = text, modifier = modifier, color = color, streaming = streaming, selectable = selectable)
}
