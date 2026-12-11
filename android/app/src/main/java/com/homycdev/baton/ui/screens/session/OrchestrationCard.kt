package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.toPath
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.AgentRunStatus
import com.homycdev.baton.data.protocol.Orchestration
import com.homycdev.baton.data.protocol.OrchestrationAgent
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.PhaseStatus
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.MarkdownText
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

/*
 * A multi-agent run in the transcript: Claude's Ultracode workflows (tool kind 'workflow') and
 * single sub-agents ('task') that carry ToolCall.orchestration. The card is live: phases fill,
 * every agent has a glyph in a small grid, the busiest agents show what they are doing. Tapping it
 * opens a sheet with every agent grouped by phase.
 */

private const val LIVE_AGENT_ROWS = 3
private const val GRID_MIN_AGENTS = 4

@Composable
internal fun OrchestrationCard(
    item: TranscriptItem,
    tool: ToolCall,
    orchestration: Orchestration,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val o = orchestration
    val running = o.status == OrchestrationStatus.Running
    val now = rememberNow(running)
    val counts = remember(o) { OrchestrationModel.counts(o) }
    val total = OrchestrationModel.total(o)
    val live = remember(o) { OrchestrationModel.liveAgents(o, LIVE_AGENT_ROWS) }
    val title = o.name?.takeIf { it.isNotBlank() } ?: tool.title.ifBlank { if (tool.kind == ToolKind.Workflow) "Agents at work" else "Sub-agent" }
    val accent = statusAccent(o.status)
    val border by animateColorAsState(
        targetValue = if (running) scheme.primary.copy(alpha = 0.45f) else scheme.outlineVariant.copy(alpha = 0.6f),
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "orchestrationBorder",
    )
    val spoken = remember(o, title) { OrchestrationModel.spokenSummary(o.copy(name = title)) }

    Surface(
        onClick = {
            haptics.play(HapticSignature.Tick)
            onOpen()
        },
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, border),
    ) {
        // One concise description for TalkBack; the card's click opens all agents.
        Column(
            Modifier
                .clearAndSetSemantics { contentDescription = "$spoken. Opens all agents" }
                .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RunBadge(status = o.status, workflow = tool.kind == ToolKind.Workflow)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = OrchestrationModel.statusLine(o),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OrchestrationModel.elapsedMs(o, now)?.takeIf { it >= 1_000 }?.let {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatDuration(it),
                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            if (o.phases.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                PhaseBars(o)
            }
            if (total >= GRID_MIN_AGENTS) {
                Spacer(Modifier.height(14.dp))
                AgentGrid(o)
            }
            if (live.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    live.forEach { agent ->
                        key(agent.id) { LiveAgentRow(agent, now) }
                    }
                }
            } else if (counts.total == 0 && running) {
                Spacer(Modifier.height(8.dp))
                Text("Planning the work…", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (total > 1) "See all $total agents" else "Details",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.weight(1f))
                OrchestrationModel.tokensText(OrchestrationModel.totalTokens(o))?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun statusAccent(status: OrchestrationStatus): Color {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    return when (status) {
        OrchestrationStatus.Running -> scheme.primary
        OrchestrationStatus.Completed -> baton.idle
        OrchestrationStatus.Failed -> baton.error
        OrchestrationStatus.Cancelled -> scheme.onSurfaceVariant
    }
}

/**
 * A soft-burst badge: it turns slowly while agents work (still when animations are off), and
 * settles into a circle with a check, a cross or a stop mark when the run ends.
 */
@Composable
private fun RunBadge(status: OrchestrationStatus, workflow: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val reduced = LocalReducedMotion.current
    val running = status == OrchestrationStatus.Running
    val container = when (status) {
        OrchestrationStatus.Running -> scheme.primaryContainer
        OrchestrationStatus.Completed -> baton.idle.copy(alpha = 0.18f)
        OrchestrationStatus.Failed -> scheme.errorContainer
        OrchestrationStatus.Cancelled -> scheme.surfaceContainerHighest
    }
    val ink = when (status) {
        OrchestrationStatus.Running -> scheme.onPrimaryContainer
        OrchestrationStatus.Completed -> baton.idle
        OrchestrationStatus.Failed -> scheme.onErrorContainer
        OrchestrationStatus.Cancelled -> scheme.onSurfaceVariant
    }
    val rotation = if (running && !reduced) {
        val t = rememberInfiniteTransition(label = "runBadge")
        t.animateFloat(0f, 360f, infiniteRepeatable(tween(12_000, easing = LinearEasing)), label = "runBadgeTurn").value
    } else {
        0f
    }
    val shape = if (running) MaterialShapes.SoftBurst.toShape() else CircleShape
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(40.dp)
                .graphicsLayer { rotationZ = rotation }
                .clip(shape)
                .background(container),
        )
        Icon(
            imageVector = when (status) {
                OrchestrationStatus.Running -> if (workflow) Icons.Rounded.Hub else Icons.Rounded.AccountTree
                OrchestrationStatus.Completed -> Icons.Rounded.Check
                OrchestrationStatus.Failed -> Icons.Rounded.Close
                OrchestrationStatus.Cancelled -> Icons.Rounded.StopCircle
            },
            contentDescription = null,
            tint = ink,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** One bar per phase, as wide as its share of agents: done phases full, the running one wavy, the rest empty. */
@Composable
private fun PhaseBars(o: Orchestration, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val reduced = LocalReducedMotion.current
    val current = OrchestrationModel.currentPhase(o)
    val caption = OrchestrationModel.phaseCaption(o)
    Column(modifier.fillMaxWidth().clearAndSetSemantics { if (caption != null) contentDescription = caption }) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            o.phases.forEachIndexed { i, phase ->
                val fraction by animateFloatAsState(
                    targetValue = OrchestrationModel.phaseFraction(phase),
                    animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                    label = "phase$i",
                )
                val weight = phase.total.coerceAtLeast(1).toFloat()
                val runningPhase = phase.status == PhaseStatus.Running && o.status == OrchestrationStatus.Running
                Box(Modifier.weight(weight).height(12.dp), contentAlignment = Alignment.Center) {
                    if (runningPhase && !reduced && phase.done <= 0) {
                        // Agents are at work but none has finished: an indeterminate wave says "busy".
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    } else if (runningPhase && !reduced) {
                        LinearWavyProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                            amplitude = { p -> if (p <= 0.04f || p >= 0.98f) 0f else 1f },
                        )
                    } else {
                        val fill = when (phase.status) {
                            PhaseStatus.Done -> scheme.primary
                            PhaseStatus.Running -> scheme.primary
                            PhaseStatus.Pending -> scheme.primary
                        }
                        val track = scheme.surfaceContainerHighest
                        Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                            val r = CornerRadius(size.height / 2f)
                            drawRoundRect(track, cornerRadius = r)
                            if (fraction > 0f) drawRoundRect(fill, size = Size(size.width * fraction, size.height), cornerRadius = r)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            o.phases.forEachIndexed { i, phase ->
                val weight = phase.total.coerceAtLeast(1).toFloat()
                Text(
                    text = phase.title.ifBlank { "Phase ${i + 1}" },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (i == current) FontWeight.SemiBold else null,
                    color = if (i == current) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(weight),
                )
            }
        }
    }
}

/**
 * Every agent as a glyph, in a stable order (a glyph keeps its place while its status changes):
 * filled dot = done, four-point star = working, ring = queued, cross = failed, dash = skipped.
 * One canvas, one shared pulse: cheap with 100 agents.
 */
@Composable
private fun AgentGrid(o: Orchestration) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val reduced = LocalReducedMotion.current
    val glyphs = remember(o) { OrchestrationModel.glyphs(o) }
    val legend = remember(o) { OrchestrationModel.legend(OrchestrationModel.counts(o)) }
    val anyRunning = AgentRunStatus.Running in glyphs
    val pulse = if (anyRunning && !reduced) {
        val t = rememberInfiniteTransition(label = "agentPulse")
        t.animateFloat(0.55f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "agentPulseAlpha")
    } else {
        null
    }
    val star = MaterialShapes.Cookie4Sided.toPath()
    val doneColor = baton.idle
    val runColor = scheme.primary
    val failColor = baton.error
    val mutedColor = scheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = "Agents: $legend" }) {
            val cell = 12.dp
            val gap = 6.dp
            val columns = ((maxWidth + gap) / (cell + gap)).toInt().coerceAtLeast(1)
            val rows = (glyphs.size + columns - 1) / columns
            val height = cell * rows + gap * (rows - 1).coerceAtLeast(0)
            Canvas(Modifier.fillMaxWidth().height(height)) {
                val c = cell.toPx()
                val g = gap.toPx()
                val alpha = pulse?.value ?: 1f
                glyphs.forEachIndexed { i, status ->
                    val x = (i % columns) * (c + g)
                    val y = (i / columns) * (c + g)
                    val center = Offset(x + c / 2f, y + c / 2f)
                    when (status) {
                        AgentRunStatus.Done -> drawCircle(doneColor, radius = c * 0.36f, center = center)
                        AgentRunStatus.Running -> drawUnitPath(star, x, y, c, runColor.copy(alpha = alpha))
                        AgentRunStatus.Queued -> drawCircle(mutedColor.copy(alpha = 0.7f), radius = c * 0.32f, center = center, style = Stroke(width = 1.5.dp.toPx()))
                        AgentRunStatus.Failed -> {
                            val d = c * 0.3f
                            val stroke = 2.dp.toPx()
                            drawLine(failColor, Offset(center.x - d, center.y - d), Offset(center.x + d, center.y + d), stroke, StrokeCap.Round)
                            drawLine(failColor, Offset(center.x - d, center.y + d), Offset(center.x + d, center.y - d), stroke, StrokeCap.Round)
                        }
                        AgentRunStatus.Skipped -> drawLine(
                            mutedColor.copy(alpha = 0.6f),
                            Offset(center.x - c * 0.28f, center.y),
                            Offset(center.x + c * 0.28f, center.y),
                            1.5.dp.toPx(),
                            StrokeCap.Round,
                        )
                    }
                }
            }
        }
        if (legend.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(legend, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 2)
        }
    }
}

/** Draws a unit-square [path] into the [side]×[side] cell at ([x], [y]). */
private fun DrawScope.drawUnitPath(path: Path, x: Float, y: Float, side: Float, color: Color) {
    translate(x, y) {
        scale(side, side, pivot = Offset.Zero) {
            drawPath(path, color)
        }
    }
}

/** A busy agent on the card: glyph, name, what it does now, and for how long. */
@Composable
private fun LiveAgentRow(agent: OrchestrationAgent, now: Long) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentStatusGlyph(agent.status, Modifier.size(16.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = agent.label.ifBlank { agent.id },
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val activity = agent.activity?.takeIf { it.isNotBlank() }
            val motion = MaterialTheme.motionScheme
            AnimatedContent(
                targetState = activity,
                transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
                label = "agentActivity",
            ) { text ->
                if (text != null) {
                    Text(
                        text = text,
                        style = BatonCode.tiny,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        OrchestrationModel.agentDurationMs(agent, now)?.takeIf { it >= 1_000 }?.let {
            Spacer(Modifier.width(8.dp))
            Text(
                text = formatDuration(it),
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = scheme.onSurfaceVariant,
            )
        }
    }
}

/** Shape and colour per agent status (never colour alone). */
@Composable
internal fun AgentStatusGlyph(status: AgentRunStatus, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    when (status) {
        AgentRunStatus.Running -> BusyGlyph(modifier, color = scheme.primary)
        AgentRunStatus.Done -> Icon(Icons.Rounded.Check, contentDescription = null, tint = baton.idle, modifier = modifier)
        AgentRunStatus.Failed -> Icon(Icons.Rounded.Close, contentDescription = null, tint = baton.error, modifier = modifier)
        AgentRunStatus.Queued -> Canvas(modifier) {
            drawCircle(scheme.onSurfaceVariant, radius = size.minDimension * 0.34f, style = Stroke(width = 1.5.dp.toPx()))
        }
        AgentRunStatus.Skipped -> Canvas(modifier) {
            drawLine(scheme.onSurfaceVariant, Offset(size.width * 0.22f, size.height / 2f), Offset(size.width * 0.78f, size.height / 2f), 1.5.dp.toPx(), StrokeCap.Round)
        }
    }
}

// ----------------------------------------------------------------------------------- sheet

/**
 * Every agent of a run, grouped by phase: status, time, tokens and latest activity. Live: [item]
 * is the newest version of the tool call (the sheet follows the transcript).
 */
@Composable
internal fun OrchestrationSheet(item: TranscriptItem?, onDismiss: () -> Unit) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scheme = MaterialTheme.colorScheme
    val tool = item?.tool
    val o = tool?.orchestration
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        if (tool == null || o == null) {
            Text(
                text = "This run is no longer in the transcript.",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(24.dp).navigationBarsPadding(),
            )
            return@ModalBottomSheet
        }
        val now = rememberNow(o.status == OrchestrationStatus.Running)
        val groups = remember(o) { OrchestrationModel.groupByPhase(o) }
        val counts = remember(o) { OrchestrationModel.counts(o) }
        val title = o.name?.takeIf { it.isNotBlank() } ?: tool.title.ifBlank { "Agents" }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
        ) {
            item(key = "header") {
                Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RunBadge(o.status, workflow = tool.kind == ToolKind.Workflow)
                        Spacer(Modifier.width(14.dp))
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.weight(1f).semantics { heading() },
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(OrchestrationModel.statusLine(o), style = MaterialTheme.typography.bodyMedium, color = statusAccent(o.status))
                    val meta = listOfNotNull(
                        OrchestrationModel.elapsedMs(o, now)?.takeIf { it >= 1_000 }?.let { formatDuration(it) },
                        OrchestrationModel.tokensText(OrchestrationModel.totalTokens(o)),
                        OrchestrationModel.legend(counts).takeIf { it.isNotEmpty() },
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(meta, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), color = scheme.onSurfaceVariant)
                    }
                    if (o.phases.isNotEmpty()) {
                        Spacer(Modifier.height(14.dp))
                        PhaseBars(o)
                    }
                }
            }
            groups.forEach { group ->
                item(key = group.key, contentType = "phaseHeader") {
                    PhaseHeader(group)
                }
                if (group.agents.isEmpty()) {
                    item(key = group.key + ":empty", contentType = "phaseEmpty") {
                        Text(
                            text = if (group.phase?.status == PhaseStatus.Done) "No agents listed" else "Not started yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                        )
                    }
                }
                items(group.agents, key = { group.key + "/" + it.id }, contentType = { "agent" }) { agent ->
                    AgentDetailRow(agent, now, Modifier.animateItem())
                }
            }
            val output = tool.output?.takeIf { it.isNotBlank() && o.status != OrchestrationStatus.Running }
            if (output != null) {
                item(key = "result") {
                    Column(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
                        Text("Result", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                        Spacer(Modifier.height(6.dp))
                        Surface(shape = RoundedCornerShape(16.dp), color = scheme.surfaceContainer) {
                            ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                                MarkdownText(text = output, modifier = Modifier.padding(12.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhaseHeader(group: PhaseGroup) {
    val scheme = MaterialTheme.colorScheme
    val phase = group.phase
    val progress = when {
        phase == null -> if (group.agents.size == 1) "1 agent" else "${group.agents.size} agents"
        phase.status == PhaseStatus.Done -> "Done"
        phase.total > 0 -> "${phase.done.coerceIn(0, phase.total)} of ${phase.total} done"
        phase.status == PhaseStatus.Running -> "Working"
        else -> "Pending"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLow)
            .padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = group.title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(progress, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
    }
}

@Composable
private fun AgentDetailRow(agent: OrchestrationAgent, now: Long, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val status = OrchestrationModel.agentStatusText(agent, now)
    val tokens = OrchestrationModel.tokensText(agent.tokens)
    val activity = agent.activity?.takeIf { it.isNotBlank() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 24.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) { },
        verticalAlignment = Alignment.Top,
    ) {
        AgentStatusGlyph(agent.status, Modifier.padding(top = 2.dp).size(18.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(agent.label.ifBlank { agent.id }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (activity != null) {
                Text(activity, style = BatonCode.small, color = scheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            Text(
                text = listOfNotNull(status, tokens).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = when (agent.status) {
                    AgentRunStatus.Running -> scheme.primary
                    AgentRunStatus.Failed -> LocalBatonColors.current.error
                    else -> scheme.onSurfaceVariant
                },
            )
        }
    }
}
