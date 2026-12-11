package com.homycdev.baton.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.StatusPill
import com.homycdev.baton.ui.components.plural
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

internal enum class SessionQuickAction { Open, Interrupt, TakeOver, CopyResume, Rename }

internal fun sessionDisplayTitle(session: Session): String =
    session.title.ifBlank { session.projectName.ifBlank { "Untitled session" } }

/** Which quick actions make sense for this session right now (long-press menu + TalkBack actions). */
internal fun quickActionsFor(entry: SessionEntry): List<SessionQuickAction> {
    val s = entry.session
    val caps = s.capabilities
    return buildList {
        add(SessionQuickAction.Open)
        if (entry.online && caps.interrupt && (s.status == SessionStatus.Running || s.status == SessionStatus.Waiting)) {
            add(SessionQuickAction.Interrupt)
        }
        if (entry.online && caps.takeover && s.control != Control.Managed) add(SessionQuickAction.TakeOver)
        if (!s.resumeCommand.isNullOrBlank()) add(SessionQuickAction.CopyResume)
        if (entry.online && caps.rename) add(SessionQuickAction.Rename)
    }
}

private fun SessionQuickAction.label(): String = when (this) {
    SessionQuickAction.Open -> "Open session"
    SessionQuickAction.Interrupt -> "Interrupt"
    SessionQuickAction.TakeOver -> "Take over in Baton"
    SessionQuickAction.CopyResume -> "Copy resume command"
    SessionQuickAction.Rename -> "Rename"
}

private fun SessionQuickAction.icon(): ImageVector = when (this) {
    SessionQuickAction.Open -> Icons.AutoMirrored.Rounded.OpenInNew
    SessionQuickAction.Interrupt -> Icons.Rounded.StopCircle
    SessionQuickAction.TakeOver -> Icons.Rounded.SwapHoriz
    SessionQuickAction.CopyResume -> Icons.Rounded.ContentCopy
    SessionQuickAction.Rename -> Icons.Rounded.DriveFileRenameOutline
}

private val OfflineDesaturate: ColorFilter by lazy {
    ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.12f) })
}

/**
 * One session (docs/DESIGN.md §7): avatar, title, project · model · branch, status pill, last
 * activity (monospace for commands), plan progress, control badge and age. Tap opens it;
 * long-press shows quick actions. [emphasis] tints cards in the "Needs you" stack.
 */
@Composable
internal fun SessionCard(
    entry: SessionEntry,
    now: Long,
    shape: Shape,
    onOpen: () -> Unit,
    onAction: (SessionQuickAction) -> Unit,
    modifier: Modifier = Modifier,
    emphasis: Triage? = null,
) {
    val session = entry.session
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    var menuOpen by remember { mutableStateOf(false) }
    val online = entry.online
    val badge = controlBadge(session)
    val title = sessionDisplayTitle(session)
    val meta = listOfNotNull(
        session.projectName.takeIf { it.isNotBlank() && session.title.isNotBlank() },
        prettyModel(session.model),
        // "HEAD" means a detached checkout or no repository: not a branch worth showing.
        session.gitBranch?.takeIf { it.isNotBlank() && it != "HEAD" },
    ).joinToString(" · ")
    val waiting = online && session.status == SessionStatus.Waiting
    val activity = if (waiting) {
        val where = if (session.control == Control.Managed) "Waiting for you" else "Waiting in ${badge.label}"
        listOfNotNull(where, session.waitingFor?.takeIf { it.isNotBlank() }).joinToString(" · ")
    } else {
        session.lastActivity?.takeIf { it.isNotBlank() }
            // Assistant text arrives as markdown: show it as plain text (commands stay verbatim).
            ?.let { if (looksLikeCommand(it)) it else plainPreview(it) }
            ?.takeIf { it.isNotBlank() }
    }
    val monoActivity = !waiting && looksLikeCommand(activity)
    val container = when (emphasis) {
        Triage.NeedsInput, Triage.NeedsApproval -> lerp(scheme.surfaceContainer, colors.waiting, 0.10f)
        Triage.Failed -> lerp(scheme.surfaceContainer, colors.error, 0.10f)
        Triage.DoneUnread -> lerp(scheme.surfaceContainer, colors.idle, 0.07f)
        else -> scheme.surfaceContainer
    }
    val actions = quickActionsFor(entry)
    val a11yActions = actions.filter { it != SessionQuickAction.Open }.map { action ->
        CustomAccessibilityAction(action.label()) {
            onAction(action)
            true
        }
    }
    val spoken = buildString {
        append(session.agent.displayName).append(" session, ").append(title).append(". ")
        append(spokenStatus(entry, now))
        if (entry.unread) append(", unread")
        if (meta.isNotEmpty()) append(". ").append(meta.replace(" · ", ", "))
        if (activity != null) {
            append(". ")
            if (monoActivity) append("Last command: ")
            append(activity.take(200).replace(" · ", ", "))
        }
        session.progress?.takeIf { it.total > 0 }?.let { p ->
            append(". Step ").append(p.done).append(" of ").append(p.total)
            p.current?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
        }
        append(". ").append(badge.label)
        if (entry.viewOnly) append(", view only")
        append(". Updated ").append(relativeTimeLong(session.updatedAt, now))
    }

    Box(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    if (!online) {
                        alpha = 0.72f
                        colorFilter = OfflineDesaturate
                    }
                }
                .clip(shape)
                .background(container)
                .combinedClickable(
                    onClickLabel = "Open session",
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
                    onClick(label = "Open session") {
                        onOpen()
                        true
                    }
                    onLongClick(label = "Quick actions") {
                        menuOpen = true
                        true
                    }
                    customActions = a11yActions
                }
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            AgentAvatar(
                agent = session.agent,
                status = if (online) session.status else null,
                size = 40.dp,
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (entry.unread) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(scheme.primary, CircleShape),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    if (online) {
                        StatusPill(status = session.status, since = session.turnStartedAt)
                    } else {
                        OfflinePill()
                    }
                }
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (activity != null) {
                    Row(Modifier.padding(top = 3.dp), verticalAlignment = Alignment.Top) {
                        if (monoActivity) {
                            Icon(
                                imageVector = Icons.Rounded.Terminal,
                                contentDescription = null,
                                modifier = Modifier.padding(top = 2.dp).size(14.dp),
                                tint = scheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            text = activity,
                            style = if (monoActivity) BatonCode.small else MaterialTheme.typography.bodyMedium,
                            color = if (waiting) colors.waiting else scheme.onSurface.copy(alpha = 0.86f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                session.progress?.takeIf { it.total > 0 }?.let { p ->
                    val fraction = (p.done.toFloat() / p.total).coerceIn(0f, 1f)
                    val moving = online && session.status == SessionStatus.Running
                    Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearWavyProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                            amplitude = { if (moving) 1f else 0f },
                        )
                        Text(
                            text = "${p.done}/${p.total}" + (p.current?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    MetaBadge(badge.icon, badge.label)
                    if (entry.viewOnly) {
                        Spacer(Modifier.width(12.dp))
                        MetaBadge(Icons.Rounded.Visibility, "View only")
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = relativeTime(session.updatedAt, now),
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
        }
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            offset = DpOffset(56.dp, 0.dp),
        ) {
            actions.forEach { action ->
                DropdownMenuItem(
                    text = { Text(action.label()) },
                    onClick = {
                        menuOpen = false
                        onAction(action)
                    },
                    leadingIcon = { Icon(action.icon(), contentDescription = null) },
                )
            }
        }
    }
}

/** "working for 3 minutes", "needs you", "offline", ... (spoken; the pill shows the short form). */
private fun spokenStatus(entry: SessionEntry, now: Long): String {
    if (!entry.online) return "Offline, last known state"
    val s = entry.session
    return when (s.status) {
        SessionStatus.Running -> {
            val minutes = s.turnStartedAt?.let { ((now - it).coerceAtLeast(0L) / 60_000L).toInt() }
            when {
                minutes == null -> "Working"
                minutes < 1 -> "Working, just started"
                minutes < 60 -> "Working for ${plural(minutes, "minute")}"
                else -> "Working for ${plural(minutes / 60, "hour")}" +
                    (minutes % 60).let { m -> if (m > 0) " ${plural(m, "minute")}" else "" }
            }
        }
        SessionStatus.Waiting -> "Needs you"
        SessionStatus.Idle -> "Ready"
        SessionStatus.Error -> "Failed"
        SessionStatus.Ended -> "Ended"
    }
}

@Composable
private fun OfflinePill() {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .background(scheme.surfaceContainerHighest, CircleShape)
            .padding(start = 6.dp, end = 10.dp, top = 3.dp, bottom = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CloudOff, contentDescription = null, modifier = Modifier.size(14.dp), tint = scheme.onSurfaceVariant)
        Spacer(Modifier.width(5.dp))
        Text("Offline", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
internal fun RenameSessionDialog(initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, selection = TextRange(0, initial.length)))
    }
    val valid = value.text.isNotBlank() && value.text.trim() != initial.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null) },
        title = { Text("Rename session") },
        text = {
            val focus = remember { FocusRequester() }
            LaunchedEffect(focus) { runCatching { focus.requestFocus() } }
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Title") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { if (valid) onConfirm(value.text.trim()) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.text.trim()) }, enabled = valid) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
