package com.homycdev.baton.ui.screens.lab

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.Tier
import com.homycdev.baton.haptics.TracePoint
import java.util.Locale

/** Round (low sharpness) to crisp (high sharpness): the Lab's one colour rule for haptics. */
internal fun sharpnessColor(round: Color, crisp: Color, sharpness: Float): Color =
    lerp(round, crisp, sharpness.coerceIn(0f, 1f))

/**
 * A traced curve laid out in [area]: a filled area and a line whose colour follows sharpness.
 * Build it once per size (drawWithCache) and draw it every frame with a moving playhead.
 */
internal class TraceGeometry private constructor(
    val area: Rect,
    private val windowMs: Float,
    private val points: List<TracePoint>,
    private val line: Path,
    private val fill: Path,
    private val brush: Brush,
) {
    fun x(tMs: Float): Float = area.left + (tMs / windowMs).coerceIn(0f, 1f) * area.width

    fun y(intensity: Float): Float = area.bottom - intensity.coerceIn(0f, 1f) * area.height

    /** Linear intensity of the curve at [tMs] (0 outside it). */
    fun intensityAt(tMs: Float): Float {
        if (points.isEmpty() || tMs < points.first().tMs || tMs > points.last().tMs) return 0f
        for (i in 1 until points.size) {
            val b = points[i]
            if (tMs <= b.tMs) {
                val a = points[i - 1]
                val span = (b.tMs - a.tMs).toFloat()
                return if (span <= 0f) b.intensity else a.intensity + (b.intensity - a.intensity) * ((tMs - a.tMs) / span)
            }
        }
        return points.last().intensity
    }

    /** [playedMs] < 0 = not playing; otherwise the played part is highlighted. */
    fun draw(scope: DrawScope, strokePx: Float, fillAlpha: Float = 0.28f, playedMs: Float = -1f) = with(scope) {
        drawPath(fill, brush, alpha = fillAlpha)
        if (playedMs >= 0f) {
            clipRect(left = area.left, top = 0f, right = x(playedMs), bottom = size.height) {
                drawPath(fill, brush, alpha = 0.5f)
            }
        }
        drawPath(line, brush, style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

    /** A vertical playhead with a dot riding the curve. */
    fun drawPlayhead(scope: DrawScope, tMs: Float, color: Color, strokePx: Float) = with(scope) {
        val px = x(tMs)
        drawLine(color, Offset(px, area.top), Offset(px, area.bottom), strokeWidth = strokePx, cap = StrokeCap.Round)
        drawCircle(color, radius = strokePx * 2.2f, center = Offset(px, y(intensityAt(tMs))))
    }

    companion object {
        /** Null when [trace] has fewer than two points. [dim] replaces the sharpness colours (unplayable rows). */
        fun of(trace: List<TracePoint>, windowMs: Float, area: Rect, round: Color, crisp: Color, dim: Color? = null): TraceGeometry? {
            if (trace.size < 2 || windowMs <= 0f || area.width <= 0f) return null
            val sorted = trace.sortedBy { it.tMs }
            fun x(t: Long) = area.left + (t / windowMs).coerceIn(0f, 1f) * area.width
            fun y(i: Float) = area.bottom - i.coerceIn(0f, 1f) * area.height
            val line = Path().apply {
                moveTo(x(sorted.first().tMs), y(sorted.first().intensity))
                for (k in 1 until sorted.size) lineTo(x(sorted[k].tMs), y(sorted[k].intensity))
            }
            val fill = Path().apply {
                addPath(line)
                lineTo(x(sorted.last().tMs), area.bottom)
                lineTo(x(sorted.first().tMs), area.bottom)
                close()
            }
            val brush: Brush = if (dim != null) {
                SolidColor(dim)
            } else {
                val stops = sorted.map { (it.tMs / windowMs).coerceIn(0f, 1f) to sharpnessColor(round, crisp, it.sharpness) }
                if (stops.first().first >= stops.last().first) {
                    SolidColor(stops.first().second)
                } else {
                    Brush.horizontalGradient(*stops.toTypedArray(), startX = area.left, endX = area.right)
                }
            }
            return TraceGeometry(area, windowMs, sorted, line, fill, brush)
        }
    }
}

/** Section title used as a sticky header; opaque so content scrolls under it. */
@Composable
internal fun SectionHeader(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Surface(modifier = modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(top = 20.dp, bottom = 8.dp)) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    if (subtitle != null) {
                        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            content?.invoke(this)
        }
    }
}

/** A plain container card. */
@Composable
internal fun LabCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.large,
    color: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier = modifier.fillMaxWidth(), shape = shape, color = color) {
        Column(Modifier.padding(16.dp), content = content)
    }
}

/** "Pixel" on Google hardware, "phone" elsewhere. */
internal fun deviceNoun(): String = if (Build.MANUFACTURER.equals("Google", ignoreCase = true)) "Pixel" else "phone"

/** The hero's plain-language line for [tier]. */
internal fun heroLine(tier: Tier, noun: String): String = when (tier) {
    Tier.Timeline ->
        "Your $noun supports Android 17 timeline haptics: Baton layers crisp system clicks over shaped swells on one timeline."
    Tier.Envelope -> "Your $noun supports Android 16 envelope haptics: Baton shapes every vibration's intensity and sharpness."
    Tier.Primitives -> "Your $noun plays tuned haptic primitives: Baton composes crisp clicks, ticks and thuds into each signature."
    Tier.Waveform -> "Your $noun can vary vibration strength: Baton draws each signature as an amplitude curve."
    Tier.Predefined -> "Your $noun offers system click effects: Baton maps each signature to the closest one."
    Tier.Basic -> "Your $noun's motor is on/off only: Baton keeps every signature short and rhythmic."
    Tier.None -> "This device has no vibrator, so Baton stays silent. Everything else still works."
}

/** Short description of a tier for lists. */
internal fun tierBlurb(tier: Tier): String = when (tier) {
    Tier.Timeline -> "Presets and envelopes on one timeline"
    Tier.Envelope -> "Intensity and sharpness curves"
    Tier.Primitives -> "Tuned clicks, ticks and thuds"
    Tier.Waveform -> "Amplitude curves"
    Tier.Predefined -> "System click effects"
    Tier.Basic -> "On/off pulses"
    Tier.None -> "No vibrator"
}

/** "Android 16" for API 36, "Android 12L" for 32, and so on. */
internal fun androidName(api: Int): String = when {
    api >= 33 -> "Android ${api - 20}"
    api == 32 -> "Android 12L"
    api >= 29 -> "Android ${api - 19}"
    api == 28 -> "Android 9"
    api == 27 -> "Android 8.1"
    api == 26 -> "Android 8"
    else -> "API $api"
}

/** "SDK 36.1" when a minor SDK version exists, else "API 36". */
internal fun sdkLabel(api: Int, sdkFull: Int): String {
    val minor = sdkFull % 100_000
    return if (minor > 0) "SDK $api.$minor" else "API $api"
}

internal fun msLabel(ms: Long): String = "$ms ms"

internal fun oneDecimal(v: Float): String = String.format(Locale.getDefault(), "%.1f", v)

internal fun percent(v: Float): String = "${(v * 100f).toInt()} %"
