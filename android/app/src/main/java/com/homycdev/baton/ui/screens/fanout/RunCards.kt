package com.homycdev.baton.ui.screens.fanout

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Savings
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.compactCount
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.screens.home.OfflineDesaturate
import com.homycdev.baton.ui.screens.home.looksLikeCommand
import com.homycdev.baton.ui.screens.home.plainPreview
import com.homycdev.baton.ui.screens.home.prettyModel
import com.homycdev.baton.ui.screens.machines.agentProductName
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.screens.newsession.effortLabel
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

private val CardShape = RoundedCornerShape(28.dp)

/** "Opus 5.5 · High · Ultracode": what a run was started with. */
internal fun runSettingsText(run: StartedRun): String {
    val s = run.entry.session
    return listOfNotNull(
        prettyModel(s.model),
        s.effort?.takeIf { it.isNotBlank() }?.let(::effortLabel),
        if (s.ultracode == true) "Ultracode" else null,
    ).joinToString(" · ")
}

/** What a run card can do right now. */
internal data class RunActions(
    val onOpen: () -> Unit,
    /** Stop (or interrupt) the run, when Baton can. */
    val onStop: (() -> Unit)?,
    /** Remove its worktree, when it has one Baton can remove. */
    val onDiscard: (() -> Unit)?,
    val onCopyBranch: (() -> Unit)?,
    /** Keep this run (null for the kept one). */
    val onKeep: (() -> Unit)?,
    val stopLabel: String = "Stop",
    /** Stop sits in the row while the run works or waits; otherwise in the menu. */
    val stopProminent: Boolean = true,
)

/**
 * A run number in a small shape ("1", "2"), the same in every view of the fan-out. Decorative (the card reads the
 * number out), so it keeps its size at large font scales instead of overflowing its shape.
 */
@Composable
internal fun RunNumber(number: Int, tint: Color, modifier: Modifier = Modifier) {
    val fixed = with(LocalDensity.current) { 11.dp.toSp() }
    Box(
        modifier
            .size(26.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialShapes.Cookie4Sided.toShape())
            .background(tint.copy(alpha = 0.16f), MaterialShapes.Cookie4Sided.toShape()),
        contentAlignment = Alignment.Center,
    ) {
        Text(number.toString(), style = MaterialTheme.typography.labelMedium.copy(fontSize = fixed, lineHeight = fixed), color = tint)
    }
}

/**
 * One started run with the same facts in the same places as every other card (time, tokens, cost, steps), so runs
 * compare at a glance; then its branch and latest activity, and its actions. The kept run gets a trophy that springs
 * in ([celebrate]); runs set aside after a choice fade back.
 */
@Composable
internal fun RunCard(
    run: StartedRun,
    facts: RunFacts,
    badges: Set<RunBadge>,
    winner: Boolean,
    setAside: Boolean,
    celebrate: Boolean,
    actions: RunActions,
    modifier: Modifier = Modifier,
    showSteps: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    val s = run.entry.session
    val offline = run.state == RunState.Offline
    val settings = runSettingsText(run)
    val border by animateDpAsState(if (winner) 2.dp else 0.dp, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "winnerBorder")
    val container by animateColorAsState(
        targetValue = if (winner) lerp(scheme.surfaceContainer, scheme.primary, if (colors.isDark) 0.10f else 0.07f) else scheme.surfaceContainer,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "winnerContainer",
    )
    val dim by animateFloatAsState(if (setAside) 0.62f else 1f, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "setAside")
    val spokenHeader = buildString {
        append("Run ").append(runNumber(run)).append(", ").append(agentProductName(run.agent))
        append(" on ").append(run.machineName).append(". ").append(runStateLabel(run.state))
        if (winner) append(". Kept")
        if (settings.isNotEmpty()) append(". ").append(settings.replace(" · ", ", "))
        badges.forEach { append(". ").append(it.label) }
    }

    Surface(
        shape = CardShape,
        color = container,
        border = if (border > 0.dp) BorderStroke(border, scheme.primary) else null,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = dim * (if (offline) 0.8f else 1f)
                if (offline) colorFilter = OfflineDesaturate
            },
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 8.dp)) {
            // ------------------------------------------------------------ header
            Row(verticalAlignment = Alignment.Top) {
                Row(
                    Modifier
                        .weight(1f)
                        .clearAndSetSemantics {
                            contentDescription = spokenHeader
                            heading()
                        },
                    verticalAlignment = Alignment.Top,
                ) {
                    Box {
                        AgentAvatar(run.agent, status = if (offline) null else s.status, size = 40.dp)
                        RunNumber(runNumber(run), scheme.primary, Modifier.align(Alignment.BottomEnd).padding(start = 22.dp, top = 22.dp).size(20.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            agentProductName(run.agent),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            listOf("on ${run.machineName}", settings).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    RunStatePill(run.state, Modifier.padding(end = 8.dp), elapsedMs = facts.elapsedMs.takeIf { run.state == RunState.Working })
                    WinnerTrophy(visible = winner, celebrate = celebrate, modifier = Modifier.padding(end = 8.dp))
                }
            }

            if (badges.isNotEmpty() && !setAside) {
                FlowRow(
                    Modifier.padding(top = 10.dp, end = 8.dp).clearAndSetSemantics { },
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    badges.sortedBy { it.ordinal }.forEach { BadgeChip(it) }
                }
            }

            // ------------------------------------------------------------ facts
            FactGrid(facts, Modifier.padding(top = 12.dp, end = 8.dp), showSteps = showSteps)
            if (facts.stepsTotal != null && facts.stepsDone != null) {
                val fraction = (facts.stepsDone.toFloat() / facts.stepsTotal).coerceIn(0f, 1f)
                val moving = run.state == RunState.Working
                LinearWavyProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp, end = 8.dp).clearAndSetSemantics { },
                    amplitude = { if (moving) 1f else 0f },
                )
                facts.currentStep?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp, end = 8.dp),
                    )
                }
            }

            // ------------------------------------------------------------ branch + activity
            facts.branch?.let { branch ->
                Row(Modifier.padding(top = 10.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.AccountTree, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        branch,
                        style = BatonCode.small,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                        modifier = Modifier.weight(1f, fill = false).semantics { contentDescription = "Branch $branch" },
                    )
                    facts.baseBranch?.let { base ->
                        Text(
                            "  from $base",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
            if (offline) {
                Row(Modifier.padding(top = 10.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${run.machineName} is offline · last known state",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            facts.activity?.let { raw ->
                val command = looksLikeCommand(raw)
                val text = if (command) raw else plainPreview(raw)
                if (text.isNotBlank()) {
                    Row(Modifier.padding(top = 8.dp, end = 8.dp), verticalAlignment = Alignment.Top) {
                        if (command) {
                            Icon(Icons.Rounded.Terminal, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            text,
                            style = if (command) BatonCode.small else MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface.copy(alpha = 0.86f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // ------------------------------------------------------------ actions
            RunActionsRow(actions, winner = winner, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun RunActionsRow(actions: RunActions, winner: Boolean, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    val stop = actions.onStop
    val menuStop = stop.takeIf { !actions.stopProminent }
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = actions.onOpen, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Open")
        }
        if (stop != null && actions.stopProminent) {
            // An icon keeps "Keep this one" on the same line; TalkBack reads its name.
            IconButton(onClick = stop) {
                Icon(Icons.Rounded.StopCircle, contentDescription = actions.stopLabel, tint = MaterialTheme.colorScheme.primary)
            }
        }
        if (actions.onDiscard != null || actions.onCopyBranch != null || menuStop != null) {
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "More for this run")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    menuStop?.let { end ->
                        DropdownMenuItem(
                            text = { Text(if (actions.stopLabel == "Stop") "End this run" else actions.stopLabel) },
                            leadingIcon = { Icon(Icons.Rounded.StopCircle, contentDescription = null) },
                            onClick = { menu = false; end() },
                        )
                    }
                    actions.onCopyBranch?.let { copy ->
                        DropdownMenuItem(
                            text = { Text("Copy branch name") },
                            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                            onClick = { menu = false; copy() },
                        )
                    }
                    actions.onDiscard?.let { discard ->
                        DropdownMenuItem(
                            text = { Text("Discard worktree…", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteSweep, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                            onClick = { menu = false; discard() },
                        )
                    }
                }
            }
        }
        val keep = actions.onKeep
        if (!winner && keep != null) {
            // Pushed to the end of its line (or onto its own line at large font sizes).
            Spacer(Modifier.weight(1f))
            FilledTonalButton(onClick = keep, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.EmojiEvents, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Keep this one", maxLines = 1)
            }
        }
    }
}

/** The kept run's trophy: springs in and turns once (still with reduced motion). */
@Composable
internal fun WinnerTrophy(visible: Boolean, celebrate: Boolean, modifier: Modifier = Modifier) {
    val reduced = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        enter = if (reduced) fadeIn(motion.fastEffectsSpec()) else scaleIn(motion.fastSpatialSpec(), initialScale = 0.2f) + fadeIn(motion.fastEffectsSpec()),
        exit = if (reduced) fadeOut(motion.fastEffectsSpec()) else fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.6f),
        modifier = modifier,
        label = "trophy",
    ) {
        val spin = remember { Animatable(0f) }
        LaunchedEffect(celebrate, reduced) {
            if (celebrate && !reduced) {
                spin.snapTo(-90f)
                spin.animateTo(0f, motion.slowSpatialSpec())
            }
        }
        Row(
            Modifier
                .clearAndSetSemantics { contentDescription = "Kept" }
                .background(scheme.primaryContainer, CircleShape)
                .padding(start = 4.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(22.dp)
                    .graphicsLayer { rotationZ = spin.value }
                    .background(scheme.primary, MaterialShapes.Sunny.toShape()),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.EmojiEvents, contentDescription = null, tint = scheme.onPrimary, modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(5.dp))
            Text("Kept", style = MaterialTheme.typography.labelMedium, color = scheme.onPrimaryContainer)
        }
    }
}

@Composable
private fun BadgeChip(badge: RunBadge) {
    val colors = LocalBatonColors.current
    val icon = when (badge) {
        RunBadge.Fastest -> Icons.Rounded.Timer
        RunBadge.Cheapest -> Icons.Rounded.Savings
    }
    Row(
        Modifier
            .background(colors.idle.copy(alpha = 0.14f), CircleShape)
            .padding(start = 6.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = colors.idle, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(badge.label, style = MaterialTheme.typography.labelMedium, color = colors.idle)
    }
}

/**
 * Time · tokens · cost · steps in fixed columns (two rows of two at large font sizes); the steps column is left out
 * of every card when no run reports steps ([showSteps]).
 */
@Composable
internal fun FactGrid(facts: RunFacts, modifier: Modifier = Modifier, showSteps: Boolean = true) {
    val all = listOf(
        Triple("Time", facts.elapsedMs?.let(::formatDuration), facts.elapsedMs?.let { "Time ${formatDuration(it)}" }),
        Triple("Tokens", facts.tokens?.let(::compactCount), facts.tokens?.let { "$it tokens" }),
        Triple("Cost", facts.costUsd?.let(::formatCost), facts.costUsd?.let { "Cost ${formatCost(it)}" }),
        Triple(
            "Steps",
            if (facts.stepsDone != null && facts.stepsTotal != null) "${facts.stepsDone}/${facts.stepsTotal}" else null,
            if (facts.stepsDone != null && facts.stepsTotal != null) "${facts.stepsDone} of ${facts.stepsTotal} steps" else null,
        ),
    )
    val cells = if (showSteps) all else all.dropLast(1)
    val perRow = if (LocalDensity.current.fontScale > 1.35f) 2 else cells.size
    Column(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        cells.chunked(perRow).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { (label, value, spoken) ->
                    Column(
                        Modifier
                            .weight(1f)
                            .clearAndSetSemantics { contentDescription = spoken ?: "$label unknown" },
                    ) {
                        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        Text(
                            value ?: "—",
                            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                            color = if (value == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                // Keep the columns of a short last row under the ones above.
                repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** A run that didn't start: why, and a retry when the phone still knows how it was set up. */
@Composable
internal fun UnstartedCard(
    run: UnstartedRun,
    retrying: Boolean,
    onRetry: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onRetryWithoutWorktree: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val tint = runStateColor(RunState.NotStarted)
    Surface(shape = CardShape, color = lerp(scheme.surfaceContainer, tint, 0.06f), modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Row(
                    Modifier
                        .weight(1f)
                        .clearAndSetSemantics {
                            contentDescription = "Run ${runNumber(run)}, ${agentProductName(run.agent)} on ${run.machineName}. Didn't start"
                            heading()
                        },
                    verticalAlignment = Alignment.Top,
                ) {
                    Box {
                        AgentAvatar(run.agent, size = 40.dp, modifier = Modifier.graphicsLayer { alpha = 0.6f })
                        RunNumber(runNumber(run), tint, Modifier.align(Alignment.BottomEnd).padding(start = 22.dp, top = 22.dp).size(20.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(agentProductName(run.agent), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("on ${run.machineName}", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                Spacer(Modifier.width(8.dp))
                RunStatePill(RunState.NotStarted, Modifier.padding(end = 8.dp))
            }
            Text(
                run.error,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                modifier = Modifier.padding(top = 10.dp, end = 8.dp),
            )
            if (onRetry != null) {
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (retrying) {
                        LoadingIndicator(Modifier.padding(start = 8.dp).size(28.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Starting…", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            OutlinedButton(onClick = onRetry, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Try again")
                            }
                            onRetryWithoutWorktree?.let { plain ->
                                TextButton(onClick = plain, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Run without a worktree")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** "Stop" for runs Baton owns, "Interrupt" for running ones it only observes. */
internal fun stopLabelFor(run: StartedRun): String? {
    val s = run.entry.session
    if (!run.entry.online || s.status == SessionStatus.Ended || s.control == Control.History) return null
    return when {
        s.capabilities.stop && s.control == Control.Managed -> "Stop"
        s.capabilities.interrupt && (s.status == SessionStatus.Running || s.status == SessionStatus.Waiting) -> "Interrupt"
        else -> null
    }
}

/** Primary button style used by the keep sheet. */
@Composable
internal fun KeepButton(text: String, enabled: Boolean, busy: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val height = ButtonDefaults.MediumContainerHeight
    Button(
        onClick = onClick,
        enabled = enabled && !busy,
        shapes = ButtonDefaults.shapesFor(height),
        contentPadding = ButtonDefaults.contentPaddingFor(height),
        modifier = modifier.heightIn(min = height),
    ) {
        if (busy) {
            LoadingIndicator(Modifier.size(24.dp), color = MaterialTheme.colorScheme.onPrimary)
        } else {
            Icon(Icons.Rounded.EmojiEvents, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
        }
        Spacer(Modifier.width(10.dp))
        Text(text, style = ButtonDefaults.textStyleFor(height))
    }
}
