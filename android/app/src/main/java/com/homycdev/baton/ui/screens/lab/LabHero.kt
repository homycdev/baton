package com.homycdev.baton.ui.screens.lab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.DoNotTouch
import androidx.compose.material.icons.rounded.Grain
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MobileOff
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import com.homycdev.baton.haptics.StatusNote
import com.homycdev.baton.haptics.Tier

/**
 * The Lab's headline: the rendering tier written on a Material shape that morphs from calm to
 * burst and back with the traced curve of whatever is playing, plus one plain-language line.
 * Static while nothing plays.
 */
@Composable
internal fun LabHero(
    tier: Tier,
    line: String,
    player: LabPlayer,
    canPlay: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val morph = remember(tier) { Morph(calmShape(tier).normalized(), MaterialShapes.SoftBurst.normalized()) }
    val path = remember { Path() }
    val matrix = remember { Matrix() }
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    val label = remember(tier, labelStyle, measurer) { measurer.measure(tier.label, labelStyle) }

    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = scheme.surfaceContainerLow) {
        Column(
            Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(HeroSize)
                    // No clip: the shape spins and swells past its box. The ripple stays round instead.
                    .clickable(
                        interactionSource = null,
                        indication = ripple(bounded = false, radius = HeroSize / 2),
                        enabled = canPlay,
                        onClickLabel = "Feel the Chime signature",
                        role = Role.Button,
                        onClick = onTap,
                    )
                    .semantics { contentDescription = "Rendering tier: ${tier.label}" },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(HeroSize)) {
                    val energy = player.energy
                    val active = sharpnessColor(scheme.tertiary, scheme.primary, player.sharpness)
                    val onActive = sharpnessColor(scheme.onTertiary, scheme.onPrimary, player.sharpness)
                    val fill = lerp(scheme.primaryContainer, active, energy)
                    val ink = lerp(scheme.onPrimaryContainer, onActive, energy)

                    morph.toPath(progress = energy, path = path)
                    val side = size.minDimension * 0.7f
                    matrix.reset()
                    matrix.scale(side, side)
                    path.transform(matrix)
                    path.translate(center - path.getBounds().center)

                    rotate(player.spin) {
                        if (energy > 0f) {
                            scale(1.18f + 0.1f * energy) { drawPath(path, active.copy(alpha = 0.22f * energy)) }
                        }
                        scale(1f + 0.12f * energy) { drawPath(path, fill) }
                    }
                    val fit = (side * 0.78f / label.size.width).coerceAtMost(1f) // stay inside the calm shape
                    scale(fit) {
                        drawText(
                            label,
                            color = ink,
                            topLeft = Offset(center.x - label.size.width / 2f, center.y - label.size.height / 2f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(
                line,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                color = scheme.onSurface,
            )
            if (canPlay) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Tap the shape to feel a chime",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

private val HeroSize = 196.dp

/** Richer tiers get more lobes; the burst at full intensity is shared. */
private fun calmShape(tier: Tier): RoundedPolygon = when (tier) {
    Tier.Timeline -> MaterialShapes.Cookie12Sided
    Tier.Envelope -> MaterialShapes.Cookie9Sided
    Tier.Primitives -> MaterialShapes.Cookie7Sided
    Tier.Waveform -> MaterialShapes.Cookie6Sided
    Tier.Predefined -> MaterialShapes.Cookie4Sided
    Tier.Basic -> MaterialShapes.Square
    Tier.None -> MaterialShapes.Circle
}

/** Friendly explanations of why something may not be felt right now. */
@Composable
internal fun StatusNotesCard(notes: List<StatusNote>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = scheme.tertiaryContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            notes.forEach { note ->
                Row(verticalAlignment = Alignment.Top) {
                    Icon(noteIcon(note), contentDescription = null, tint = scheme.onTertiaryContainer, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(note.title, style = MaterialTheme.typography.titleSmall, color = scheme.onTertiaryContainer)
                        Text(note.text, style = MaterialTheme.typography.bodyMedium, color = scheme.onTertiaryContainer)
                    }
                }
            }
        }
    }
}

private fun noteIcon(note: StatusNote): ImageVector = when (note) {
    StatusNote.NoVibrator -> Icons.Rounded.MobileOff
    StatusNote.HapticsOff -> Icons.Rounded.Vibration
    StatusNote.BatterySaver -> Icons.Rounded.BatterySaver
    StatusNote.TouchFeedbackOff -> Icons.Rounded.DoNotTouch
    StatusNote.SilentMode -> Icons.Rounded.NotificationsOff
    StatusNote.TextureOff -> Icons.Rounded.Grain
    StatusNote.EngineMissing -> Icons.Rounded.Info
}
