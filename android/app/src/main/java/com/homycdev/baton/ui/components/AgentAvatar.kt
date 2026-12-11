package com.homycdev.baton.ui.components

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlin.math.ceil

/**
 * Agent shape avatar (Claude = Sunny, Codex = Cookie6Sided); breathes while running, amber ring
 * while waiting.
 *
 * - Running: the shape turns slowly (8 s per turn) and springs toward a circle and back.
 * - Waiting: a 2 dp amber ring that follows the shape pulses every 1.2 s.
 * - Anything else: a still shape. No animation runs unless the status needs one, and none runs
 *   at all when the system "Remove animations" setting is on.
 *
 * Designed for 28 dp (chips), 40 dp (lists) and 56 dp (headers); any size works.
 */
@Composable
fun AgentAvatar(
    agent: Agent,
    modifier: Modifier = Modifier,
    status: SessionStatus? = null,
    size: Dp = 40.dp,
) {
    val colors = LocalBatonColors.current
    val fill = colors.agentContainer(agent)
    val ink = colors.agent(agent)
    val ringColor = colors.waiting
    val reduceMotion = avatarReduceMotion(LocalContext.current)
    val running = status == SessionStatus.Running
    val waiting = status == SessionStatus.Waiting

    val morph = remember(agent) { Morph(avatarPolygon(agent), MaterialShapes.Circle) }
    val rotation = remember { Animatable(0f) }
    val breath = remember { Animatable(0f) }
    val pulse = remember { Animatable(0f) }

    // Slow turn while running; on stop, settle on the nearest symmetric angle (looks identical to 0).
    LaunchedEffect(running, reduceMotion, agent) {
        if (running && !reduceMotion) {
            while (true) {
                rotation.animateTo(rotation.value + 360f, tween(AvatarTurnMillis, easing = LinearEasing))
                rotation.snapTo(rotation.value % 360f)
            }
        } else if (rotation.value != 0f) {
            val step = 360f / avatarSymmetry(agent)
            rotation.animateTo(
                ceil(rotation.value / step) * step,
                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessLow),
            )
            rotation.snapTo(0f)
        }
    }

    // "Breathing": spring toward the circle and back.
    LaunchedEffect(running, reduceMotion) {
        if (running && !reduceMotion) {
            val breathe = spring<Float>(dampingRatio = 0.9f, stiffness = 14f)
            while (true) {
                breath.animateTo(AvatarBreathDepth, breathe)
                breath.animateTo(0f, breathe)
            }
        } else if (breath.value != 0f) {
            breath.animateTo(0f, spring(stiffness = Spring.StiffnessLow))
        }
    }

    // Waiting ring pulse (static ring when animations are off).
    LaunchedEffect(waiting, reduceMotion) {
        if (waiting && !reduceMotion) {
            while (true) {
                pulse.animateTo(1f, tween(AvatarPulseMillis / 2, easing = FastOutSlowInEasing))
                pulse.animateTo(0f, tween(AvatarPulseMillis / 2, easing = FastOutSlowInEasing))
            }
        } else {
            pulse.snapTo(if (waiting) 1f else 0f)
        }
    }

    val description = agent.displayName + avatarStatusPhrase(status)
    Spacer(
        modifier
            .size(size)
            .semantics {
                contentDescription = description
                role = Role.Image
            }
            .drawWithCache {
                val shapePath = Path()
                val glyph = avatarGlyph(agent)
                val glyphStyle: DrawStyle =
                    if (agent == Agent.Codex) {
                        Stroke(width = 0.14f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    } else {
                        Fill
                    }
                val ringWidthPx = 2.dp.toPx()
                onDrawBehind {
                    val side = this.size.minDimension
                    val c = Offset(this.size.width / 2f, this.size.height / 2f)
                    morph.toPath(breath.value, shapePath)
                    rotate(rotation.value, pivot = c) {
                        drawUnitPath(shapePath, c, side, fill, Fill)
                        if (waiting) {
                            val ringSide = side * (1.1f + 0.06f * pulse.value)
                            drawUnitPath(
                                path = shapePath,
                                center = c,
                                side = ringSide,
                                color = ringColor.copy(alpha = 0.45f + 0.55f * pulse.value),
                                style = Stroke(width = ringWidthPx / ringSide),
                            )
                        }
                    }
                    // The glyph stays upright while the shape turns.
                    drawUnitPath(glyph, c, side * AvatarGlyphScale, ink, glyphStyle)
                }
            },
    )
}

/** Draws a path in unit-square coordinates into a [side]×[side] box centred on [center]. */
private fun DrawScope.drawUnitPath(path: Path, center: Offset, side: Float, color: Color, style: DrawStyle) {
    translate(center.x - side / 2f, center.y - side / 2f) {
        scale(side, side, pivot = Offset.Zero) {
            drawPath(path, color, style = style)
        }
    }
}

private fun avatarPolygon(agent: Agent): RoundedPolygon =
    if (agent == Agent.Claude) MaterialShapes.Sunny else MaterialShapes.Cookie6Sided

/** Rotational symmetry of the agent shape (Sunny has 8 rays, the cookie 6 lobes). */
private fun avatarSymmetry(agent: Agent): Int = if (agent == Agent.Claude) 8 else 6

/** Claude: a four-point sparkle (filled). Codex: a `>_` prompt (stroked). Unit-square coordinates. */
private fun avatarGlyph(agent: Agent): Path = Path().apply {
    if (agent == Agent.Claude) {
        val c = 0.5f
        val k = 0.09f
        moveTo(c, 0f)
        quadraticTo(c + k, c - k, 1f, c)
        quadraticTo(c + k, c + k, c, 1f)
        quadraticTo(c - k, c + k, 0f, c)
        quadraticTo(c - k, c - k, c, 0f)
        close()
    } else {
        moveTo(0.14f, 0.24f)
        lineTo(0.46f, 0.5f)
        lineTo(0.14f, 0.76f)
        moveTo(0.56f, 0.78f)
        lineTo(0.88f, 0.78f)
    }
}

private fun avatarStatusPhrase(status: SessionStatus?): String = when (status) {
    SessionStatus.Running -> ", working"
    SessionStatus.Waiting -> ", needs you"
    SessionStatus.Idle -> ", ready"
    SessionStatus.Error -> ", failed"
    SessionStatus.Ended -> ", ended"
    null -> ""
}

/** True when the system "Remove animations" setting is on (animator duration scale 0). */
@Composable
private fun avatarReduceMotion(context: Context): Boolean = remember(context) {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}

private const val AvatarTurnMillis = 8_000
private const val AvatarPulseMillis = 1_200
private const val AvatarBreathDepth = 0.65f
private const val AvatarGlyphScale = 0.46f
