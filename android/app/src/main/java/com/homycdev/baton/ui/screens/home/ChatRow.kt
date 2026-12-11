package com.homycdev.baton.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.StatusPill
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.screens.computer.projectNameOf

/** Statuses worth a pill in a compact row (history and stale states only show their age). */
private fun SessionEntry.showsPill(): Boolean = online && session.status != SessionStatus.Ended

/**
 * A compact chat row for a computer card's dropdown: agent avatar, the project (prominent) over
 * the chat title, a status pill for live chats and the age. Tap opens the chat; long-press shows
 * the quick actions.
 */
@Composable
internal fun ChatRow(
    entry: SessionEntry,
    now: Long,
    shape: Shape,
    containerColor: Color,
    onOpen: () -> Unit,
    onAction: (SessionQuickAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    var menuOpen by remember { mutableStateOf(false) }
    val title = sessionDisplayTitle(session)
    val project = projectNameOf(session)
    val headline = project ?: title
    val subline = if (project != null) title else controlBadge(session).label
    val actions = quickActionsFor(entry)
    val a11yActions = sessionA11yActions(actions, onAction)
    val spoken = buildString {
        if (project != null) append(project).append(", ")
        append(title).append(". ")
        append(session.agent.displayName).append(", ").append(spokenStatus(entry, now).replaceFirstChar { it.lowercase() })
        if (entry.unread) append(", unread")
        append(". Updated ").append(relativeTimeLong(session.updatedAt, now))
    }

    Box(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(containerColor)
                .combinedClickable(
                    onClickLabel = "Open chat",
                    onLongClickLabel = "Quick actions",
                    onLongClick = {
                        haptics.play(HapticSignature.Press)
                        menuOpen = true
                    },
                    hapticFeedbackEnabled = false,
                    onClick = onOpen,
                )
                .clearAndSetSemantics {
                    contentDescription = spoken
                    onClick(label = "Open chat") {
                        onOpen()
                        true
                    }
                    onLongClick(label = "Quick actions") {
                        menuOpen = true
                        true
                    }
                    customActions = a11yActions
                }
                .heightIn(min = 64.dp)
                .padding(start = 12.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AgentAvatar(
                agent = session.agent,
                status = if (entry.online) session.status else null,
                size = 32.dp,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (entry.unread) {
                        UnreadDot()
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (entry.showsPill()) {
                        Spacer(Modifier.width(8.dp))
                        StatusPill(status = session.status, since = session.turnStartedAt)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = subline,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = relativeTime(session.updatedAt, now),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        QuickActionsMenu(
            expanded = menuOpen,
            actions = actions,
            onDismiss = { menuOpen = false },
            onAction = onAction,
            offset = DpOffset(48.dp, 0.dp),
        )
    }
}
