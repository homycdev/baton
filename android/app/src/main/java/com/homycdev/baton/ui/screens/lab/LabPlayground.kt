package com.homycdev.baton.ui.screens.lab

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.TrendingUp
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DoorFront
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Pets
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEachIndexed
import com.homycdev.baton.haptics.DesignLimits
import com.homycdev.baton.haptics.DesignMode
import com.homycdev.baton.haptics.DesignPoint
import com.homycdev.baton.haptics.DesignPreset
import com.homycdev.baton.haptics.EnvelopeDesign
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.HapticsLab
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.haptics.PrimitiveId
import com.homycdev.baton.haptics.PrimitivePlan
import com.homycdev.baton.haptics.TracePoint
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Draw a vibration: up to 16 control points (time, intensity) with per-point sharpness shown as
 * colour. With envelope support it plays exactly that BasicEnvelopeBuilder effect; otherwise the
 * closest approximation this phone can play, and it says so.
 */
@Composable
internal fun EnvelopePlayground(
    lab: HapticsLab,
    player: LabPlayer,
    points: List<DesignPoint>,
    onPointsChange: (List<DesignPoint>) -> Unit,
    selected: Int,
    onSelectedChange: (Int) -> Unit,
    mode: DesignMode?,
    onModeChange: (DesignMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val limits = lab.limits
    val scheme = MaterialTheme.colorScheme
    val sel = selected.coerceIn(0, (points.size - 1).coerceAtLeast(0))
    val problems = remember(points, limits) { EnvelopeDesign.validate(points, limits) }
    val silent = remember(points) { EnvelopeDesign.isSilent(points) }
    val playedTrace = remember(points, mode) { mode?.let { lab.designTrace(points, it) }.orEmpty() }
    var hint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(hint) {
        if (hint != null) {
            delay(2_500)
            hint = null
        }
    }

    LabCard(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DesignPreset.entries.forEach { preset ->
                val design = remember(preset, limits) { EnvelopeDesign.normalize(preset.points, limits) }
                FilterChip(
                    selected = points == design,
                    onClick = {
                        onPointsChange(design)
                        onSelectedChange(0)
                        val m = mode
                        if (m != null && lab.playDesign(design, m)) player.play(LabPlayer.PLAYGROUND, lab.designTrace(design, m))
                    },
                    label = { Text(preset.label) },
                    leadingIcon = { Icon(presetIcon(preset), contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        EnvelopeEditor(
            points = points,
            selected = sel,
            limits = limits,
            ghost = if (mode != null && mode != DesignMode.Envelope) playedTrace else emptyList(),
            player = player,
            onSelect = { i ->
                if (i != sel) haptics.play(HapticSignature.Tick)
                onSelectedChange(i)
            },
            onMove = { i, t, intensity ->
                val before = points.getOrNull(i)?.timeMs ?: 0L
                val moved = EnvelopeDesign.move(points, i, t, intensity, limits)
                if (moved[i].timeMs / 100 != before / 100) haptics.play(HapticSignature.Tick)
                onPointsChange(moved)
            },
            onInsert = { t, intensity ->
                val inserted = EnvelopeDesign.insert(points, t, intensity, limits)
                if (inserted == null) {
                    hint = if (points.size >= limits.capacity) "All ${limits.capacity} points are in use" else "No room there: points sit at least ${limits.minStepMs} ms apart"
                } else {
                    haptics.play(HapticSignature.Press)
                    onPointsChange(inserted.points)
                    onSelectedChange(inserted.index)
                }
            },
        )
        Spacer(Modifier.height(8.dp))
        Text(
            hint ?: "Total ${msLabel(EnvelopeDesign.durationMs(points))} · ${points.size} of ${limits.capacity} points · " +
                "steps of at least ${limits.minStepMs} ms. Drag a point, or tap empty space to add one.",
            style = MaterialTheme.typography.bodySmall,
            color = if (hint != null) scheme.tertiary else scheme.onSurfaceVariant,
        )

        if (points.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            PointControls(points, sel, limits, onPointsChange, onSelectedChange)
        }

        Spacer(Modifier.height(16.dp))
        Text("Play as", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
            val modes = DesignMode.entries
            modes.forEachIndexed { i, m ->
                val reason = lab.modeReason(m)
                ToggleButton(
                    checked = mode == m,
                    onCheckedChange = { if (it) onModeChange(m) },
                    enabled = reason == null,
                    shapes = when (i) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        modes.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { if (reason != null) stateDescription = reason },
                ) {
                    Text(
                        m.label,
                        maxLines = 1,
                        softWrap = false,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 14.sp),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        ModeCaption(lab, points, mode)

        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.Top) {
            val ok = problems.isEmpty() && !silent
            Icon(
                if (ok) Icons.Rounded.Check else Icons.Rounded.Info,
                contentDescription = null,
                tint = if (problems.isEmpty()) scheme.primary else scheme.error,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    problems.isNotEmpty() -> problems.joinToString("\n")
                    silent -> "Nothing to feel yet: raise a point."
                    else -> "Valid envelope: ${points.size} of at most ${limits.maxPoints} points, every step at least " +
                        "${limits.minStepMs} ms, ending at intensity 0."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (problems.isEmpty()) scheme.onSurfaceVariant else scheme.error,
            )
        }

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    val m = mode ?: return@Button
                    if (lab.playDesign(points, m)) player.play(LabPlayer.PLAYGROUND, playedTrace)
                },
                shapes = ButtonDefaults.shapes(),
                enabled = mode != null && problems.isEmpty() && !silent,
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text("Play")
            }
            OutlinedButton(
                onClick = {
                    onPointsChange(EnvelopeDesign.normalize(DesignPreset.Heartbeat.points, limits))
                    onSelectedChange(0)
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text("Reset")
            }
        }
    }
}

@Composable
private fun ModeCaption(lab: HapticsLab, points: List<DesignPoint>, mode: DesignMode?) {
    val noEnvelope = !lab.device.envelopes
    val text = when (mode) {
        null -> "This phone cannot play the playground."
        DesignMode.Envelope -> "Plays exactly this envelope: one BasicEnvelopeBuilder effect with ${points.size} control points."
        else -> {
            val how = when (mode) {
                DesignMode.Waveform -> "an amplitude waveform. Sharpness is not played"
                DesignMode.Primitives -> {
                    val steps = (lab.designPlan(points, mode) as? PrimitivePlan)?.steps.orEmpty()
                    val names = steps.map { PrimitiveId.name(it.id) }.distinct().joinToString()
                    "${steps.size} primitives ($names)"
                }
                else -> "on/off pulses at full strength"
            }
            if (noEnvelope) "Approximated: this phone has no envelope support. Plays $how." else "Approximated as $how."
        }
    }
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = if (mode != DesignMode.Envelope) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Accessible editing of the selected point: previous / next / delete and three sliders. */
@Composable
private fun PointControls(
    points: List<DesignPoint>,
    sel: Int,
    limits: DesignLimits,
    onPointsChange: (List<DesignPoint>) -> Unit,
    onSelectedChange: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val p = points[sel]
    val isEnd = sel == points.lastIndex
    val (lo, hi) = EnvelopeDesign.timeBounds(points, sel, limits)
    val removable = EnvelopeDesign.remove(points, sel, limits)
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onSelectedChange(sel - 1) }, enabled = sel > 0) {
            Icon(Icons.Rounded.ChevronLeft, contentDescription = "Previous point")
        }
        Text(
            if (isEnd) "End point (${sel + 1} of ${points.size})" else "Point ${sel + 1} of ${points.size}",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { onSelectedChange(sel + 1) }, enabled = sel < points.lastIndex) {
            Icon(Icons.Rounded.ChevronRight, contentDescription = "Next point")
        }
        IconButton(
            onClick = {
                if (removable != null) {
                    onPointsChange(removable)
                    onSelectedChange((sel - 1).coerceAtLeast(0))
                }
            },
            enabled = removable != null,
        ) {
            Icon(Icons.Rounded.Delete, contentDescription = "Delete point ${sel + 1}")
        }
    }
    val timeRange = if (hi > lo) lo.toFloat()..hi.toFloat() else lo.toFloat()..(lo + 1).toFloat()
    LabeledSlider(
        label = "Time",
        valueText = msLabel(p.timeMs),
        value = p.timeMs.toFloat().coerceIn(timeRange.start, timeRange.endInclusive),
        range = timeRange,
        enabled = hi > lo,
        onValueChange = { onPointsChange(EnvelopeDesign.move(points, sel, it.roundToLong(), p.intensity, limits)) },
    )
    LabeledSlider(
        label = "Intensity",
        valueText = if (isEnd) "always 0" else percent(p.intensity),
        value = p.intensity,
        range = 0f..1f,
        enabled = !isEnd,
        onValueChange = { onPointsChange(EnvelopeDesign.move(points, sel, p.timeMs, it, limits)) },
    )
    val color = sharpnessColor(scheme.tertiary, scheme.primary, p.sharpness)
    LabeledSlider(
        label = "Sharpness",
        valueText = sharpnessWord(p.sharpness),
        value = p.sharpness,
        range = 0f..1f,
        enabled = true,
        onValueChange = { onPointsChange(EnvelopeDesign.setSharpness(points, sel, it)) },
        thumbColor = color,
    )
}

@Composable
private fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    thumbColor: Color? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.widthIn(min = 76.dp))
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            enabled = enabled,
            colors = if (thumbColor != null) {
                SliderDefaults.colors(thumbColor = thumbColor, activeTrackColor = thumbColor)
            } else {
                SliderDefaults.colors()
            },
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = label },
        )
        Text(
            valueText,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .widthIn(min = 72.dp)
                .padding(start = 8.dp),
        )
    }
}

private fun sharpnessWord(s: Float): String = when {
    s < 0.34f -> "round ${percent(s)}"
    s < 0.67f -> "medium ${percent(s)}"
    else -> "crisp ${percent(s)}"
}

private fun presetIcon(preset: DesignPreset): ImageVector = when (preset) {
    DesignPreset.Heartbeat -> Icons.Rounded.MonitorHeart
    DesignPreset.Rise -> Icons.AutoMirrored.Rounded.TrendingUp
    DesignPreset.Rain -> Icons.Rounded.WaterDrop
    DesignPreset.Purr -> Icons.Rounded.Pets
    DesignPreset.Knock -> Icons.Rounded.DoorFront
}

/** The drawing area inside the editor canvas (room for touch targets at the edges and time labels). */
private fun Density.editorArea(size: Size): Rect =
    Rect(20.dp.toPx(), 18.dp.toPx(), size.width - 20.dp.toPx(), size.height - 26.dp.toPx())

/**
 * The editor canvas. Drag a point to move it (the end point only moves in time); tap empty space
 * to add a point. Vertical drags that start away from a point scroll the page.
 */
@Composable
private fun EnvelopeEditor(
    points: List<DesignPoint>,
    selected: Int,
    limits: DesignLimits,
    ghost: List<TracePoint>,
    player: LabPlayer,
    onSelect: (Int) -> Unit,
    onMove: (Int, Long, Float) -> Unit,
    onInsert: (Long, Float) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = scheme.onSurfaceVariant)
    val window = limits.windowMs.toFloat()
    val labels = remember(measurer, labelStyle, window) {
        (0..4).map { q -> val ms = (window * q / 4f).roundToInt(); ms to measurer.measure(if (q == 4) "$ms ms" else "$ms", labelStyle) }
    }
    val currentPoints by rememberUpdatedState(points)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnInsert by rememberUpdatedState(onInsert)
    val description = "Envelope editor: ${points.size} points over ${EnvelopeDesign.durationMs(points)} milliseconds. " +
        "Use the point controls below to edit without dragging."

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(220.dp)
            .clip(MaterialTheme.shapes.large)
            .background(scheme.surfaceContainerHighest)
            .semantics { contentDescription = description }
            .pointerInput(limits) {
                val touchRadius = 24.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val area = editorArea(Size(size.width.toFloat(), size.height.toFloat()))
                    val pts = currentPoints
                    var hit = -1
                    var best = touchRadius
                    pts.fastForEachIndexed { i, p ->
                        val dx = area.left + p.timeMs / window * area.width - down.position.x
                        val dy = area.bottom - p.intensity * area.height - down.position.y
                        val dist = hypot(dx, dy)
                        if (dist <= best) {
                            best = dist
                            hit = i
                        }
                    }
                    if (hit >= 0) {
                        down.consume()
                        currentOnSelect(hit)
                        drag(down.id) { change ->
                            val t = ((change.position.x - area.left) / area.width * window).roundToLong()
                            val intensity = (area.bottom - change.position.y) / area.height
                            currentOnMove(hit, t, intensity)
                            change.consume()
                        }
                    } else {
                        val up = waitForUpOrCancellation()
                        if (up != null && (up.position - down.position).getDistance() <= viewConfiguration.touchSlop) {
                            up.consume()
                            val t = ((up.position.x - area.left) / area.width * window).roundToLong()
                            val intensity = (area.bottom - up.position.y) / area.height
                            currentOnInsert(t, intensity)
                        }
                    }
                }
            },
    ) {
        val area = editorArea(size)
        val grid = scheme.outlineVariant
        val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 4.dp.toPx()))
        for (q in 1..3) {
            val y = area.bottom - q / 4f * area.height
            drawLine(grid, Offset(area.left, y), Offset(area.right, y), strokeWidth = 1.dp.toPx(), pathEffect = dash)
        }
        labels.forEach { (ms, layout) ->
            val x = area.left + ms / window * area.width
            drawLine(grid, Offset(x, area.top), Offset(x, area.bottom), strokeWidth = 1.dp.toPx(), pathEffect = dash)
            val left = (x - layout.size.width / 2f).coerceIn(0f, size.width - layout.size.width)
            drawText(layout, topLeft = Offset(left, area.bottom + 6.dp.toPx()))
        }
        drawLine(grid, Offset(area.left, area.bottom), Offset(area.right, area.bottom), strokeWidth = 1.dp.toPx())

        val stroke = 2.5.dp.toPx()
        val geometry = TraceGeometry.of(EnvelopeDesign.trace(points), window, area, scheme.tertiary, scheme.primary)
        val playing = player.isPlaying(LabPlayer.PLAYGROUND)
        val position = if (playing) player.positionMs else -1f
        geometry?.draw(this, stroke, fillAlpha = 0.3f, playedMs = position)
        if (ghost.size >= 2) {
            TraceGeometry.of(ghost, window, area, scheme.onSurfaceVariant, scheme.onSurfaceVariant, dim = scheme.onSurfaceVariant)
                ?.let { g ->
                    // Approximations: show what will actually play as a thin outline.
                    g.draw(this, 1.5.dp.toPx(), fillAlpha = 0.08f)
                }
        }
        if (playing && position <= window) {
            val x = area.left + position / window * area.width
            drawLine(scheme.onSurface, Offset(x, area.top), Offset(x, area.bottom), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }

        points.fastForEachIndexed { i, p ->
            val c = Offset(area.left + p.timeMs / window * area.width, area.bottom - p.intensity * area.height)
            val color = sharpnessColor(scheme.tertiary, scheme.primary, p.sharpness)
            val r = if (i == selected) 9.dp.toPx() else 6.5.dp.toPx()
            if (i == selected) drawCircle(scheme.onSurface, radius = r + 4.dp.toPx(), center = c, style = Stroke(2.dp.toPx()))
            if (i == points.lastIndex) {
                drawCircle(scheme.surfaceContainerHighest, radius = r, center = c)
                drawCircle(color, radius = r, center = c, style = Stroke(2.5.dp.toPx()))
            } else {
                drawCircle(color, radius = r, center = c)
            }
        }
    }
}
