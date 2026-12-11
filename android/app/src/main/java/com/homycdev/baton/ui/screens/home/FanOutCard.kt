package com.homycdev.baton.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.screens.fanout.FanOutBoard
import com.homycdev.baton.ui.screens.fanout.RunDots
import com.homycdev.baton.ui.screens.fanout.runCountsText
import com.homycdev.baton.ui.screens.fanout.runDotsDescription
import com.homycdev.baton.ui.theme.LocalBatonColors

/**
 * A fan-out on Home: its task, a dot per run (state glyphs) and the counts. While runs work it is a calm card; once
 * every run finished it sits in "Needs you" ([awaiting]) asking the user to compare the runs and keep one. Tap opens
 * the fan-out; long-press (or the TalkBack action) takes it off Home.
 */
@Composable
internal fun FanOutCard(
    board: FanOutBoard,
    awaiting: Boolean,
    now: Long,
    shape: Shape,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    val haptics = LocalHaptics.current
    var menu by remember { mutableStateOf(false) }
    val runs = if (board.size == 1) "1 run" else "${board.size} runs"
    val kicker = if (awaiting) "Pick the best of $runs" else "Fan-out · $runs"
    val counts = runCountsText(board)
    val container = if (awaiting) lerp(scheme.surfaceContainer, colors.waiting, 0.10f) else scheme.surfaceContainer
    val spoken = buildString {
        append(kicker).append(". ").append(board.title).append(". ")
        append(counts).append(". ")
        append(runDotsDescription(board.runs))
        if (board.startedAt > 0) append(" Started ").append(relativeTimeLong(board.startedAt, now)).append(".")
    }
    Box(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(container)
                .combinedClickable(
                    onClickLabel = "Open fan-out",
                    onLongClickLabel = "More",
                    onLongClick = {
                        haptics.play(HapticSignature.Press)
                        menu = true
                    },
                    hapticFeedbackEnabled = false,
                    onClick = onOpen,
                )
                .clearAndSetSemantics {
                    contentDescription = spoken
                    onClick(label = "Open fan-out") {
                        onOpen()
                        true
                    }
                    onLongClick(label = "More") {
                        menu = true
                        true
                    }
                    customActions = listOf(
                        CustomAccessibilityAction("Take off Home") {
                            onDismiss()
                            true
                        },
                    )
                }
                .heightIn(min = 72.dp)
                .padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .background(
                        if (awaiting) colors.waiting.copy(alpha = 0.18f) else scheme.primaryContainer,
                        (if (awaiting) MaterialShapes.Sunny else MaterialShapes.Cookie6Sided).toShape(),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (awaiting) Icons.Rounded.EmojiEvents else Icons.AutoMirrored.Rounded.CallSplit,
                    contentDescription = null,
                    tint = if (awaiting) colors.waiting else scheme.onPrimaryContainer,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        kicker,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (awaiting) colors.waiting else scheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(relativeTime(board.startedAt, now), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                }
                Text(board.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                FlowRow(
                    Modifier.padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    RunDots(board.runs)
                    Text(counts, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                if (awaiting) {
                    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Compare answers", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, offset = DpOffset(56.dp, 0.dp)) {
            DropdownMenuItem(
                text = { Text("Take off Home") },
                leadingIcon = { Icon(Icons.Rounded.VisibilityOff, contentDescription = null) },
                onClick = {
                    menu = false
                    onDismiss()
                },
            )
        }
    }
}

/** Rounded corners for a lone fan-out card. */
internal val FanOutCardShape = RoundedCornerShape(24.dp)
