package com.homycdev.baton.ui.screens.lab

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.Effect
import com.homycdev.baton.haptics.LabRow
import com.homycdev.baton.haptics.Tier

internal class GalleryGroup(val title: String, val blurb: String, val effects: List<Effect>)

/** The 14 signatures, grouped by when Baton plays them. */
internal val GalleryGroups = listOf(
    GalleryGroup("Touch", "Under your finger", listOf(Effect.Tick, Effect.Press, Effect.Detent, Effect.Armed)),
    GalleryGroup("Decisions", "Your answer to an agent", listOf(Effect.Approve, Effect.Deny)),
    GalleryGroup(
        "Agents", "Events from your sessions",
        listOf(Effect.Knock, Effect.Chime, Effect.Alarm, Effect.Spark, Effect.Message),
    ),
    GalleryGroup("Connection", "Computers coming and going", listOf(Effect.Disconnect, Effect.Reconnect)),
    GalleryGroup("Ambient", "While an agent types", listOf(Effect.Texture)),
)

/** Tiers offered by "Render with", richest first. */
internal val ForcibleTiers = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined, Tier.Basic)

/** "Render with": Auto plus every tier. Forcing applies to all of Baton until the Lab closes. */
@Composable
internal fun TierChips(
    selected: Tier?,
    enabled: Boolean,
    onSelect: (Tier?) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = selected == null,
            onClick = { onSelect(null) },
            label = { Text("Auto") },
            leadingIcon = if (selected == null) {
                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
            } else {
                null
            },
        )
        ForcibleTiers.forEach { tier ->
            FilterChip(
                selected = selected == tier,
                onClick = { onSelect(tier) },
                enabled = enabled,
                label = { Text(tier.label) },
                leadingIcon = if (selected == tier) {
                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else {
                    null
                },
            )
        }
    }
}

/** What the "Render with" selection means right now. */
@Composable
internal fun TierCaption(selected: Tier?, best: Tier, enabled: Boolean, modifier: Modifier = Modifier) {
    Text(
        when {
            !enabled -> "Tier previews need Baton's haptics engine."
            selected == null -> "Auto plays each signature on the richest tier it suits. This phone tops out at ${best.label}."
            selected.ordinal < best.ordinal ->
                "${selected.label} is beyond this phone's best tier (${best.label}). Cards it cannot render say what is missing."
            else -> "Baton renders every vibration with ${selected.label} where it can, until you leave the Lab."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 20.dp),
    )
}

@Composable
internal fun GroupLabel(group: GalleryGroup, modifier: Modifier = Modifier) {
    Row(modifier.padding(start = 20.dp, end = 16.dp, top = 18.dp, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
        Text(group.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(8.dp))
        Text(group.blurb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * One signature: its traced curve as a gradient area coloured by sharpness, the tier and duration,
 * and a play button that sweeps a playhead across the curve. Unplayable rows show the design dimmed
 * with the reason.
 */
@Composable
internal fun SignatureCard(
    row: LabRow,
    shape: Shape,
    player: LabPlayer,
    onPlay: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val effect = row.effect
    val playing = player.isPlaying(effect)
    val container by animateColorAsState(
        if (playing) scheme.secondaryContainer else scheme.surfaceContainer,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "card",
    )
    val round = scheme.tertiary
    val crisp = scheme.primary
    val dim = if (row.playable) null else scheme.onSurface.copy(alpha = 0.24f)
    val baseline = scheme.outlineVariant
    val playhead = scheme.onSurface
    val windowMs = maxOf(row.durationMs, 80L).toFloat()

    Surface(modifier = modifier.fillMaxWidth(), shape = shape, color = container) {
        Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(effect.title, style = MaterialTheme.typography.titleMedium)
                    Text(effect.blurb, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalIconButton(onClick = onPlay, shapes = IconButtonDefaults.shapes(), enabled = row.playable) {
                    Icon(
                        if (playing) Icons.Rounded.GraphicEq else Icons.Rounded.PlayArrow,
                        contentDescription = "Play ${effect.title}",
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(64.dp)
                    .clearAndSetSemantics {}
                    .drawWithCache {
                        val stroke = 2.dp.toPx()
                        val area = Rect(stroke, stroke * 2f, size.width - stroke, size.height - 6.dp.toPx())
                        val geometry = TraceGeometry.of(row.trace, windowMs, area, round, crisp, dim)
                        val tickRadius = 1.5.dp.toPx()
                        val ticks = (0..(windowMs / 50f).toInt()).map { area.left + it * 50f / windowMs * area.width }
                        onDrawBehind {
                            ticks.forEach { x -> drawCircle(baseline, tickRadius, Offset(x, size.height - tickRadius)) }
                            val position = if (player.isPlaying(effect)) player.positionMs else -1f
                            geometry?.draw(this, stroke, playedMs = position)
                            if (position >= 0f && position <= windowMs) geometry?.drawPlayhead(this, position, playhead, stroke)
                        }
                    },
            )
            Spacer(Modifier.height(8.dp))
            val reason = row.reason
            if (row.playable || reason == null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val tier = row.tier
                    if (tier != null) {
                        Surface(shape = CircleShape, color = scheme.primaryContainer) {
                            Text(
                                tier.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(msLabel(row.durationMs), style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Info, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(reason, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}
