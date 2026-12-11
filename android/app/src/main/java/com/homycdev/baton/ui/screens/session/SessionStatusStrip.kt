package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Commit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FrontHand
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

private enum class StripKind { Offline, Stopping, Approval, Running, Waiting, Error, Idle, Ended }

/**
 * "Working · 2m 14s · 18 tools" under the top bar, plus plan progress ("3/7 · Run the tests")
 * when the agent publishes one. A fan-out run shows "Fan-out 2/3" (opens the comparison) and its
 * worktree's branch (opens the details).
 */
@Composable
internal fun SessionStatusStrip(
    entry: SessionEntry,
    toolsInTurn: Int,
    /** The kinds of the session's pending requests (docked below), oldest first. */
    pendingKinds: List<ApprovalKind>,
    stopping: Boolean,
    modifier: Modifier = Modifier,
    onOpenFanOut: ((groupId: String) -> Unit)? = null,
    onOpenDetails: () -> Unit = {},
) {
    val session = entry.session
    val baton = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val running = session.status == SessionStatus.Running
    val pendingApprovals = pendingKinds.size
    val kind = when {
        !entry.online -> StripKind.Offline
        stopping && running -> StripKind.Stopping
        pendingApprovals > 0 -> StripKind.Approval
        running -> StripKind.Running
        session.status == SessionStatus.Waiting -> StripKind.Waiting
        session.status == SessionStatus.Error -> StripKind.Error
        session.status == SessionStatus.Idle -> StripKind.Idle
        else -> StripKind.Ended
    }
    val turnStart = session.turnStartedAt?.takeIf { it > 0 }
    val now = rememberNow(kind == StripKind.Running && turnStart != null)

    val label = when (kind) {
        StripKind.Offline -> "Offline"
        StripKind.Stopping -> "Stopping…"
        StripKind.Approval -> "Needs you"
        StripKind.Running -> "Working"
        StripKind.Waiting -> "Waiting"
        StripKind.Error -> "Failed"
        StripKind.Idle -> "Ready"
        StripKind.Ended -> if (session.control == Control.History) "History" else "Ended"
    }
    val meta = when (kind) {
        StripKind.Offline -> "Showing last known state"
        StripKind.Stopping -> "Asking the agent to stop"
        StripKind.Approval -> SessionText.pendingBelow(pendingKinds)
        StripKind.Running -> listOfNotNull(
            turnStart?.let { formatDuration((now - it).coerceAtLeast(0)) },
            toolsInTurn.takeIf { it > 0 }?.let { if (it == 1) "1 tool" else "$it tools" },
        ).joinToString(" · ").ifEmpty { session.lastActivity?.takeIf { it.isNotBlank() } ?: "On it" }
        StripKind.Waiting -> session.waitingFor?.takeIf { it.isNotBlank() }?.let { "for $it" } ?: "for input"
        StripKind.Error -> "The last turn ended with an error"
        StripKind.Idle -> session.updatedAt.takeIf { it > 0 }?.let { "Last active ${relativeTimeLong(it)}" } ?: "Waiting for your next message"
        StripKind.Ended -> if (session.control == Control.History) "Read only" else "Session ended"
    }
    val trailing = when {
        session.control == Control.Observed && !session.capabilities.nudge -> "View only"
        session.origin != Origin.Baton && session.origin != Origin.Unknown -> originLabel(session.origin)
        else -> null
    }

    val container = when (kind) {
        StripKind.Running -> scheme.primaryContainer
        StripKind.Approval, StripKind.Waiting -> baton.waitingContainer
        StripKind.Error -> scheme.errorContainer
        else -> scheme.surfaceContainerHigh
    }
    val content = when (kind) {
        StripKind.Running -> scheme.onPrimaryContainer
        StripKind.Approval, StripKind.Waiting -> baton.waiting
        StripKind.Error -> scheme.onErrorContainer
        StripKind.Idle -> scheme.onSurface
        else -> scheme.onSurfaceVariant
    }
    val animatedContainer by animateColorAsState(container, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "stripContainer")
    val animatedContent by animateColorAsState(content, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "stripContent")

    Column(modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                modifier = Modifier
                    .background(animatedContainer, CircleShape)
                    .heightIn(min = 32.dp)
                    .padding(start = 8.dp, end = 12.dp)
                    .semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = "Status: $label"
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StripGlyph(kind, animatedContent, session.control == Control.History)
                Spacer(Modifier.width(6.dp))
                Text(text = label, style = MaterialTheme.typography.labelLarge, color = animatedContent, maxLines = 1)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = meta,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (trailing != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = trailing,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        val group = session.group
        val worktree = session.worktree
        if (group != null || worktree != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (group != null) {
                    ContextChip(
                        icon = Icons.AutoMirrored.Rounded.AltRoute,
                        text = SessionText.fanOutChip(group),
                        spoken = SessionText.fanOutSpoken(group) + if (onOpenFanOut != null) ". Compare the runs" else "",
                        emphasized = true,
                        onClick = onOpenFanOut?.let { open -> { open(group.id) } },
                    )
                }
                if (worktree != null && worktree.branch.isNotBlank()) {
                    ContextChip(
                        icon = Icons.Rounded.Commit,
                        text = worktree.branch,
                        spoken = "Own worktree on branch ${worktree.branch}. Details",
                        mono = true,
                        onClick = onOpenDetails,
                    )
                }
            }
        }
        val progress = session.progress
        if (progress != null && progress.total > 0 && session.status != SessionStatus.Ended) {
            PlanProgress(
                done = progress.done.coerceIn(0, progress.total),
                total = progress.total,
                current = progress.current,
                animate = running && entry.online,
            )
        }
    }
}

@Composable
private fun StripGlyph(kind: StripKind, tint: Color, history: Boolean) {
    val baton = LocalBatonColors.current
    val icon: ImageVector? = when (kind) {
        StripKind.Offline -> Icons.Rounded.CloudOff
        StripKind.Approval -> Icons.Rounded.FrontHand
        StripKind.Waiting -> Icons.Rounded.HourglassTop
        StripKind.Error -> Icons.Rounded.ErrorOutline
        StripKind.Idle -> Icons.Rounded.CheckCircle
        StripKind.Ended -> if (history) Icons.Rounded.History else Icons.Rounded.StopCircle
        StripKind.Running, StripKind.Stopping -> null
    }
    if (icon == null) {
        BusyGlyph(modifier = Modifier.size(22.dp), color = tint)
    } else {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (kind == StripKind.Idle) baton.idle else tint,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun PlanProgress(done: Int, total: Int, current: String?, animate: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val reduced = LocalReducedMotion.current
    val fraction by animateFloatAsState(done.toFloat() / total, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "plan")
    val description = buildString {
        append("Plan progress: $done of $total steps done")
        if (!current.isNullOrBlank()) append(". Now: $current")
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clearAndSetSemantics { contentDescription = description },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "$done/$total",
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                fontWeight = FontWeight.SemiBold,
                color = scheme.primary,
            )
            if (!current.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = current,
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        LinearWavyProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
            amplitude = { p -> if (!animate || reduced || p <= 0.04f || p >= 0.98f) 0f else 1f },
        )
    }
}

/** A small tonal chip under the status: the fan-out run, the worktree's branch. */
@Composable
private fun ContextChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    spoken: String,
    onClick: (() -> Unit)?,
    emphasized: Boolean = false,
    mono: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (emphasized) scheme.secondaryContainer else scheme.surfaceContainerHigh
    val content = if (emphasized) scheme.onSecondaryContainer else scheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .then(if (onClick != null) Modifier.minimumInteractiveComponentSize() else Modifier)
            .clip(CircleShape)
            .background(container)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .clearAndSetSemantics { contentDescription = spoken }
            .heightIn(min = 30.dp)
            .padding(start = 10.dp, end = if (onClick != null) 6.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            style = if (mono) BatonCode.small else MaterialTheme.typography.labelLarge,
            color = content,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.widthIn(max = 220.dp),
        )
        if (onClick != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
        }
    }
}
