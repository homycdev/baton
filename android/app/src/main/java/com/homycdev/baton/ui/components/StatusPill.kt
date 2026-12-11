package com.homycdev.baton.ui.components

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.delay

/**
 * "Working 2m" / "Needs you" / "Ready" / "Failed" / "Ended". [since] = turn start for the running
 * timer, which ticks every second for the first minute and then on minute boundaries (only while
 * the screen is visible). Each state has its own glyph (a tiny morphing LoadingIndicator while
 * running) next to the label, so colour is never the only signal.
 */
@Composable
fun StatusPill(
    status: SessionStatus,
    modifier: Modifier = Modifier,
    since: Long? = null,
) {
    val colors = LocalBatonColors.current
    val tint by animateColorAsState(
        targetValue = colors.status(status),
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "statusPillTint",
    )
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val start = since?.takeIf { status == SessionStatus.Running }
    val now by produceState(System.currentTimeMillis(), start, lifecycle) {
        if (start == null) return@produceState
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val t = System.currentTimeMillis()
                value = t
                val elapsed = (t - start).coerceAtLeast(0L)
                delay(if (elapsed < 60_000L) 1_000L - elapsed % 1_000L else 60_000L - elapsed % 60_000L)
            }
        }
    }
    val elapsed = start?.let { (now - it).coerceAtLeast(0L) }
    val label = pillLabel(status, elapsed)
    val spoken = pillSpokenLabel(status, elapsed)

    Row(
        modifier
            .clearAndSetSemantics { contentDescription = spoken }
            .heightIn(min = 24.dp)
            .background(tint.copy(alpha = 0.14f), CircleShape)
            .padding(start = 6.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PillGlyph(status, tint)
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = tint,
            maxLines = 1,
        )
    }
}

@Composable
private fun PillGlyph(status: SessionStatus, tint: Color) {
    if (status == SessionStatus.Running) {
        if (pillReduceMotion(LocalContext.current)) {
            Box(
                Modifier
                    .size(11.dp)
                    .background(tint, MaterialShapes.Cookie4Sided.toShape()),
            )
        } else {
            LoadingIndicator(modifier = Modifier.size(16.dp), color = tint)
        }
    } else {
        Icon(
            imageVector = pillIcon(status),
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = tint,
        )
    }
}

private fun pillIcon(status: SessionStatus): ImageVector = when (status) {
    SessionStatus.Waiting -> Icons.Rounded.PriorityHigh
    SessionStatus.Idle -> Icons.Rounded.Check
    SessionStatus.Error -> Icons.Rounded.ErrorOutline
    SessionStatus.Ended, SessionStatus.Running -> Icons.Rounded.Flag
}

private fun pillLabel(status: SessionStatus, elapsedMs: Long?): String = when (status) {
    SessionStatus.Running -> if (elapsedMs == null) "Working" else "Working ${pillElapsedShort(elapsedMs)}"
    SessionStatus.Waiting -> "Needs you"
    SessionStatus.Idle -> "Ready"
    SessionStatus.Error -> "Failed"
    SessionStatus.Ended -> "Ended"
}

private fun pillSpokenLabel(status: SessionStatus, elapsedMs: Long?): String = when (status) {
    SessionStatus.Running -> if (elapsedMs == null) "Working" else "Working for ${pillElapsedLong(elapsedMs)}"
    else -> pillLabel(status, null)
}

/** "12s", "4m", "1h 5m". */
private fun pillElapsedShort(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    return when {
        s < 60 -> "${s}s"
        h == 0L -> "${m}m"
        m == 0L -> "${h}h"
        else -> "${h}h ${m}m"
    }
}

private fun pillElapsedLong(ms: Long): String {
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    fun unit(n: Long, one: String) = "$n ${if (n == 1L) one else one + "s"}"
    return when {
        s < 60 -> unit(s, "second")
        h == 0L -> unit(m, "minute")
        m == 0L -> unit(h, "hour")
        else -> unit(h, "hour") + " " + unit(m, "minute")
    }
}

@Composable
private fun pillReduceMotion(context: Context): Boolean = remember(context) {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}
