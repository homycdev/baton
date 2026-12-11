package com.homycdev.baton.ui.screens.lab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.homycdev.baton.haptics.DeviceHaptics
import com.homycdev.baton.haptics.HapticsLab
import com.homycdev.baton.haptics.PrimitiveId
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlin.math.roundToInt

private class PhoneFact(
    val icon: ImageVector,
    val label: String,
    val value: String,
    val detail: String? = null,
    val monoDetail: Boolean = false,
)

/** "This phone": a grouped list of what the vibrator reports, primitive chips and the FOAM plot. */
@Composable
internal fun PhoneSection(lab: HapticsLab, player: LabPlayer, modifier: Modifier = Modifier) {
    val d = lab.device
    val facts = remember(d) { phoneFacts(d, lab.bestTier.label, tierBlurb(lab.bestTier)) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val count = facts.size + 1
        facts.forEachIndexed { i, fact -> FactRow(fact, groupedItemShape(i, count)) }
        PrimitivesRow(lab, player, groupedItemShape(facts.size, count))
        if (d.foam.size >= 2) {
            Spacer(Modifier.height(12.dp))
            FoamCard(d)
        }
    }
}

private fun phoneFacts(d: DeviceHaptics, tierLabel: String, tierDetail: String): List<PhoneFact> = buildList {
    add(PhoneFact(Icons.Rounded.AutoAwesome, "Rendering tier", tierLabel, tierDetail))
    add(
        PhoneFact(
            Icons.Rounded.Android, "Android", androidName(d.apiLevel),
            "${sdkLabel(d.apiLevel, d.sdkFull)} · SDK_INT_FULL ${d.sdkFull}", monoDetail = true,
        ),
    )
    add(
        PhoneFact(
            Icons.Rounded.Equalizer, "Amplitude control", yesNo(d.amplitudeControl),
            if (d.amplitudeControl) "Strength can vary smoothly" else "The motor is either on or off",
        ),
    )
    val envelopeDetail = when {
        d.envelopes -> buildString {
            append(if (d.envelopeMaxControlPoints > 0) "Up to ${d.envelopeMaxControlPoints} points" else "Control points")
            if (d.envelopeMinControlPointMs > 0 && d.envelopeMaxControlPointMs > 0) {
                append(" · ${d.envelopeMinControlPointMs}–${d.envelopeMaxControlPointMs} ms each")
            }
        }
        d.apiLevel < 36 -> "Arrives with Android 16"
        else -> "This actuator does not support them"
    }
    add(PhoneFact(Icons.AutoMirrored.Rounded.ShowChart, "Envelope effects", yesNo(d.envelopes), envelopeDetail))
    add(
        PhoneFact(
            Icons.Rounded.Timeline, "Timeline builder", yesNo(d.timeline),
            if (d.timeline) "Android 17 QPR2 presets and envelopes" else "Arrives with Android 17 QPR2",
        ),
    )
    add(
        PhoneFact(
            Icons.Rounded.Sensors, "Multisensory tokens", yesNo(d.multisensory),
            if (d.multisensory) "System sound-and-touch feedback, opt-in below" else "Arrives with Android 17 QPR2",
        ),
    )
    val resonance = d.resonantFrequencyHz
    add(
        PhoneFact(
            Icons.Rounded.Waves, "Resonance",
            if (resonance != null) "${resonance.roundToInt()} Hz" + (d.qFactor?.let { " · Q ${oneDecimal(it)}" } ?: "") else "Not reported",
            if (resonance != null) "Where the actuator rings strongest" else null,
        ),
    )
    val min = d.minFrequencyHz
    val max = d.maxFrequencyHz
    val usable = d.usableRangeHz
    add(
        PhoneFact(
            Icons.Rounded.GraphicEq, "Frequency range",
            if (min != null && max != null) "${min.roundToInt()}–${max.roundToInt()} Hz" else "No frequency control",
            usable?.let { "Strong (at least 0.1 g) from ${it.first.roundToInt()} to ${it.second.roundToInt()} Hz" },
        ),
    )
}

private fun yesNo(v: Boolean) = if (v) "Yes" else "No"

@Composable
private fun FactRow(fact: PhoneFact, shape: Shape) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = shape, color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(fact.icon, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(fact.label, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
                val detail = fact.detail
                if (detail != null) {
                    Text(
                        detail,
                        style = if (fact.monoDetail) BatonCode.small else MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(fact.value, style = MaterialTheme.typography.titleSmall, color = scheme.primary)
        }
    }
}

/** Every composition primitive with its reported duration; tap one to feel it alone. */
@Composable
private fun PrimitivesRow(lab: HapticsLab, player: LabPlayer, shape: Shape) {
    val d = lab.device
    val scheme = MaterialTheme.colorScheme
    val supported = PrimitiveId.ALL.count { d.supportsPrimitive(it) }
    Surface(shape = shape, color = scheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Insights, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text("Primitives", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        when {
                            d.apiLevel < 31 -> "Arrive with Android 12"
                            supported == 0 -> "None reported"
                            lab.connected -> "$supported of 8 supported · tap one to feel it"
                            else -> "$supported of 8 supported"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            if (d.apiLevel >= 31) {
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimitiveId.ALL.forEach { id ->
                        val ok = d.supportsPrimitive(id)
                        val name = PrimitiveId.name(id)
                        val text = if (ok) "$name ${d.primitiveMs(id)} ms" else "$name —"
                        Surface(
                            onClick = {
                                if (lab.playPrimitive(id)) player.kick(1f, PrimitiveId.nominalSharpness(id))
                            },
                            enabled = ok && lab.connected,
                            shape = CircleShape,
                            color = if (ok) scheme.secondaryContainer else scheme.surfaceContainerHighest,
                            contentColor = if (ok) scheme.onSecondaryContainer else scheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.semantics {
                                contentDescription = if (ok) "$name, ${d.primitiveMs(id)} milliseconds. Play" else "$name, not supported"
                            },
                        ) {
                            Text(text, style = BatonCode.small, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                    }
                }
            }
        }
    }
}

/** Output acceleration against frequency (FOAM), the usable band shaded and resonance marked. */
@Composable
private fun FoamCard(d: DeviceHaptics) {
    val scheme = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = scheme.onSurfaceVariant)
    val foam = d.foam
    val minHz = foam.first().first
    val maxHz = foam.last().first
    val maxG = (d.maxOutputAccelerationGs ?: 0f).coerceAtLeast(foam.maxOf { it.second }).coerceAtLeast(0.01f)
    val peak = foam.maxBy { it.second }
    val usable = d.usableRangeHz
    val resonance = d.resonantFrequencyHz
    val description = buildString {
        append("Output versus frequency chart. Strongest at ${peak.first.roundToInt()} hertz")
        if (usable != null) append(", strong from ${usable.first.roundToInt()} to ${usable.second.roundToInt()} hertz")
        append(".")
    }
    LabCard {
        Text("Output vs frequency", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(168.dp)
                .semantics { contentDescription = description },
        ) {
            val area = Rect(8.dp.toPx(), 18.dp.toPx(), size.width - 8.dp.toPx(), size.height - 20.dp.toPx())
            fun x(hz: Float) = area.left + ((hz - minHz) / (maxHz - minHz).coerceAtLeast(1f)).coerceIn(0f, 1f) * area.width
            fun y(g: Float) = area.bottom - (g / (maxG * 1.1f)).coerceIn(0f, 1f) * area.height
            if (usable != null) {
                drawRect(
                    scheme.tertiary.copy(alpha = 0.14f),
                    topLeft = Offset(x(usable.first), area.top),
                    size = Size(x(usable.second) - x(usable.first), area.height),
                )
            }
            drawLine(scheme.outlineVariant, Offset(area.left, area.bottom), Offset(area.right, area.bottom), strokeWidth = 1.dp.toPx())
            val line = Path().apply {
                moveTo(x(foam.first().first), y(foam.first().second))
                foam.drop(1).forEach { (hz, g) -> lineTo(x(hz), y(g)) }
            }
            val fill = Path().apply {
                addPath(line)
                lineTo(x(foam.last().first), area.bottom)
                lineTo(x(foam.first().first), area.bottom)
                close()
            }
            drawPath(fill, scheme.primary.copy(alpha = 0.18f))
            drawPath(line, scheme.primary, style = Stroke(width = 2.dp.toPx()))
            if (resonance != null && resonance in minHz..maxHz) {
                val rx = x(resonance)
                drawLine(
                    scheme.secondary, Offset(rx, area.top), Offset(rx, area.bottom), strokeWidth = 1.5.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())),
                )
                val r = measurer.measure("f₀ ${resonance.roundToInt()} Hz", labelStyle)
                drawText(r, topLeft = Offset((rx - r.size.width / 2f).coerceIn(0f, size.width - r.size.width), 0f))
            }
            val left = measurer.measure("${minHz.roundToInt()} Hz", labelStyle)
            val right = measurer.measure("${maxHz.roundToInt()} Hz", labelStyle)
            val top = measurer.measure("${oneDecimal(maxG)} g", labelStyle)
            drawText(left, topLeft = Offset(area.left, size.height - left.size.height))
            drawText(right, topLeft = Offset(area.right - right.size.width, size.height - right.size.height))
            drawText(top, topLeft = Offset(area.left + 4.dp.toPx(), area.top))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "How strongly the actuator can shake at each frequency. Sharpness 0 (round) to 1 (crisp) " +
                "maps onto the shaded band, where it reaches at least 0.1 g.",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}
