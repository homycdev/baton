package com.homycdev.baton.ui.screens.lab

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.haptics.HapticsLab
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.random.Random

private class Grain(val atMs: Long, val level: Float)

private const val STRIP_MS = 3_000L

/**
 * Feel an agent typing: a fake token stream at [rate] chars/s goes through the same governor as
 * real sessions (its own instance, so it works while streaming texture is off). Runs only while
 * the switch is on, this card is composed and the screen is resumed.
 */
@Composable
internal fun TextureSimulator(
    lab: HapticsLab,
    player: LabPlayer,
    running: Boolean,
    onRunningChange: (Boolean) -> Unit,
    rate: Float,
    onRateChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val grains = remember { mutableStateListOf<Grain>() }
    var now by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }
    var perSecond by remember { mutableIntStateOf(0) }
    var fatigued by remember { mutableStateOf(false) }
    val currentRate by rememberUpdatedState(rate)
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(running, lifecycleOwner, lab) {
        if (!running) {
            lab.textureReset()
            fatigued = false
            perSecond = 0
            return@LaunchedEffect
        }
        try {
            lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var last = SystemClock.uptimeMillis()
                var carry = 0f
                while (true) {
                    delay(Random.nextLong(30L, 70L)) // tokens arrive in uneven chunks
                    val t = SystemClock.uptimeMillis()
                    carry += currentRate * (t - last) / 1000f * (0.6f + Random.nextFloat() * 0.8f)
                    last = t
                    val chars = carry.toInt()
                    if (chars <= 0) continue
                    carry -= chars
                    val level = lab.textureDelta(chars)
                    if (level != null) {
                        grains += Grain(t, level)
                        player.kick((level * 2.6f).coerceAtMost(1f), 0.85f)
                    }
                    while (grains.isNotEmpty() && t - grains.first().atMs > STRIP_MS) grains.removeAt(0)
                    perSecond = (grains.count { t - it.atMs <= 2_000L } + 1) / 2
                    fatigued = lab.textureFatigued()
                }
            }
        } finally {
            lab.textureReset()
        }
    }
    // Scroll the strip only while running (frames stop on their own when the screen stops). Only the
    // strip's draw phase reads [now], so this redraws it without recomposing the card.
    LaunchedEffect(running) {
        while (running) withFrameMillis { now = SystemClock.uptimeMillis() }
    }

    LabCard(modifier) {
        // One switch node for TalkBack: the row's text is its label.
        Row(
            Modifier
                .toggleable(value = running, enabled = lab.connected, role = Role.Switch, onValueChange = onRunningChange)
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Simulate an agent typing", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (lab.connected) "Grains are thinned to at most ~10 per second, then fewer after 20 s." else "Needs Baton's haptics engine.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = running, onCheckedChange = null, enabled = lab.connected)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Speed", style = MaterialTheme.typography.labelLarge, modifier = Modifier.widthIn(min = 56.dp))
            Slider(
                value = rate,
                onValueChange = onRateChange,
                valueRange = 20f..600f,
                modifier = Modifier
                    .weight(1f)
                    .semantics { contentDescription = "Typing speed" },
            )
            Text(
                "${rate.roundToInt()} chars/s",
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurfaceVariant,
                modifier = Modifier
                    .widthIn(min = 92.dp)
                    .padding(start = 8.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(MaterialTheme.shapes.medium)
                .background(scheme.surfaceContainerHighest)
                .semantics { contentDescription = "Grain strip: $perSecond grains per second" },
        ) {
            val stroke = 3.dp.toPx()
            val baseline = size.height - 6.dp.toPx()
            val top = 6.dp.toPx()
            grains.forEach { g ->
                val age = (now - g.atMs).toFloat()
                if (age < 0f || age > STRIP_MS) return@forEach
                val x = size.width - age / STRIP_MS * size.width
                val h = (g.level / 0.35f).coerceIn(0.15f, 1f) * (baseline - top)
                val alpha = 1f - age / STRIP_MS * 0.7f
                drawLine(
                    scheme.primary.copy(alpha = alpha),
                    Offset(x, baseline),
                    Offset(x, baseline - h),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                !running -> speedWord(rate)
                fatigued -> "Fatigue guard on: one grain every 0.6 s so it never gets tiring."
                else -> "${speedWord(rate)} · about $perSecond grains per second"
            },
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

private fun speedWord(rate: Float): String = when {
    rate < 80f -> "A slow trickle"
    rate < 250f -> "Steady prose"
    else -> "A fast code dump"
}
