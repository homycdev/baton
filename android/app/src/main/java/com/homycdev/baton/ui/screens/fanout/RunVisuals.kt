package com.homycdev.baton.ui.screens.fanout

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.theme.LocalBatonColors

/** The colour of a run state (always shown with its own glyph and label, never alone). */
@Composable
internal fun runStateColor(state: RunState): Color {
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    return when (state) {
        RunState.Working -> colors.running
        RunState.NeedsYou -> colors.waiting
        RunState.Done -> colors.idle
        RunState.Failed, RunState.NotStarted -> colors.error
        RunState.Stopped -> colors.ended
        RunState.Offline -> scheme.onSurfaceVariant
    }
}

private fun runStateIcon(state: RunState): ImageVector = when (state) {
    RunState.Working, RunState.Done -> Icons.Rounded.Check
    RunState.NeedsYou -> Icons.Rounded.PriorityHigh
    RunState.Failed -> Icons.Rounded.Close
    RunState.Stopped -> Icons.Rounded.Stop
    RunState.Offline -> Icons.Rounded.CloudOff
    RunState.NotStarted -> Icons.Rounded.Block
}

/** The glyph of a run state: a small morphing indicator while working (a still shape with reduced motion). */
@Composable
internal fun RunStateGlyph(state: RunState, tint: Color, size: Dp = 16.dp) {
    if (state == RunState.Working) {
        if (rememberReducedMotion()) {
            Box(Modifier.size(size * 0.7f).background(tint, MaterialShapes.Cookie4Sided.toShape()))
        } else {
            LoadingIndicator(modifier = Modifier.size(size), color = tint)
        }
    } else {
        Icon(runStateIcon(state), contentDescription = null, modifier = Modifier.size(size * 0.875f), tint = tint)
    }
}

/** "Working 4m 12s", "Done", "Didn't start": glyph and label in the state's colour. */
@Composable
internal fun RunStatePill(state: RunState, modifier: Modifier = Modifier, elapsedMs: Long? = null) {
    val tint by animateColorAsState(
        targetValue = runStateColor(state),
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "runStateTint",
    )
    val label = if (state == RunState.Working && elapsedMs != null) "Working ${formatDuration(elapsedMs)}" else runStateLabel(state)
    Row(
        modifier
            .clearAndSetSemantics { contentDescription = label }
            .heightIn(min = 24.dp)
            .background(tint.copy(alpha = 0.14f), CircleShape)
            .padding(start = 6.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RunStateGlyph(state, tint)
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = tint,
            maxLines = 1,
        )
    }
}

/** One dot per run (its state glyph in a tinted circle); the whole row reads as one sentence for TalkBack. */
@Composable
internal fun RunDots(runs: List<FanOutRun>, modifier: Modifier = Modifier, dotSize: Dp = 22.dp) {
    val spoken = runDotsDescription(runs)
    Row(
        modifier.clearAndSetSemantics { contentDescription = spoken },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        runs.forEach { run ->
            val tint = runStateColor(run.state)
            Box(
                Modifier
                    .size(dotSize)
                    .background(tint.copy(alpha = 0.16f), CircleShape)
                    .then(if (run.state == RunState.Offline) Modifier.border(1.dp, tint.copy(alpha = 0.5f), CircleShape) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                RunStateGlyph(run.state, tint, size = dotSize * 0.68f)
            }
        }
    }
}
