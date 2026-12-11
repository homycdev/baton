package com.homycdev.baton.ui.screens.home

import android.content.ClipData
import android.os.Build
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
import androidx.compose.material.icons.automirrored.rounded.CallSplit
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
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.homycdev.baton.LocalAppContainer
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
import com.homycdev.baton.ui.screens.computer.projectNameOf
import com.homycdev.baton.ui.screens.session.ConfirmTakeoverDialog
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.launch

internal enum class SessionQuickAction { Open, Compare, Interrupt, TakeOver, CopyResume, Rename }

/** Where a session card is shown, which decides what its top line names. */
internal enum class CardContext {
    /** Outside any computer ("Needs you"): the top line reads "Computer › project". */
    Triage,

    /** Inside a computer's project section: the section names the project already. */
    Project,
}

internal fun sessionDisplayTitle(session: Session): String =
    session.title.ifBlank { session.projectName.ifBlank { "Untitled session" } }

/** Which quick actions make sense for this session right now (long-press menu + TalkBack actions). */
internal fun quickActionsFor(entry: SessionEntry): List<SessionQuickAction> {
    val s = entry.session
    val caps = s.capabilities
    return buildList {
        add(SessionQuickAction.Open)
        if (s.group != null) add(SessionQuickAction.Compare)
        if (entry.online && caps.interrupt && (s.status == SessionStatus.Running || s.status == SessionStatus.Waiting)) {
            add(SessionQuickAction.Interrupt)
        }
        if (entry.online && caps.takeover && s.control != Control.Managed) add(SessionQuickAction.TakeOver)
        if (!s.resumeCommand.isNullOrBlank()) add(SessionQuickAction.CopyResume)
        if (entry.online && caps.rename) add(SessionQuickAction.Rename)
    }
}

/**
 * Whether "Take over in Baton" asks first: a session observed in a terminal or another app keeps running there, and
 * taking it over may fork a copy in the same folder (the session screen warns the same way). History resumes at once.
 */
internal fun takeoverNeedsConfirmation(entry: SessionEntry): Boolean = entry.session.control == Control.Observed

internal fun SessionQuickAction.label(): String = when (this) {
    SessionQuickAction.Open -> "Open session"
    SessionQuickAction.Compare -> "Compare fan-out runs"
    SessionQuickAction.Interrupt -> "Interrupt"
    SessionQuickAction.TakeOver -> "Take over in Baton"
    SessionQuickAction.CopyResume -> "Copy resume command"
    SessionQuickAction.Rename -> "Rename"
}

private fun SessionQuickAction.icon(): ImageVector = when (this) {
    SessionQuickAction.Open -> Icons.AutoMirrored.Rounded.OpenInNew
    SessionQuickAction.Compare -> Icons.AutoMirrored.Rounded.CallSplit
    SessionQuickAction.Interrupt -> Icons.Rounded.StopCircle
    SessionQuickAction.TakeOver -> Icons.Rounded.SwapHoriz
    SessionQuickAction.CopyResume -> Icons.Rounded.ContentCopy
    SessionQuickAction.Rename -> Icons.Rounded.DriveFileRenameOutline
}

/** Grey wash for things on an unreachable computer (its state is stale). */
internal val OfflineDesaturate: ColorFilter by lazy {
    ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.12f) })
}

/** TalkBack actions for a session (everything but Open, which is the click). */
internal fun sessionA11yActions(
    actions: List<SessionQuickAction>,
    onAction: (SessionQuickAction) -> Unit,
): List<CustomAccessibilityAction> = actions.filter { it != SessionQuickAction.Open }.map { action ->
    CustomAccessibilityAction(action.label()) {
        onAction(action)
        true
    }
}

/**
 * "Studio › baton": the computer quiet, the project prominent. Either part may be missing.
 */
@Composable
internal fun whereText(machineName: String?, project: String?): AnnotatedString {
    val scheme = MaterialTheme.colorScheme
    return buildAnnotatedString {
        if (!machineName.isNullOrBlank()) {
            withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append(machineName) }
            if (!project.isNullOrBlank()) withStyle(SpanStyle(color = scheme.outline)) { append("  ›  ") }
        }
        if (!project.isNullOrBlank()) {
            withStyle(SpanStyle(color = scheme.primary, fontWeight = FontWeight.SemiBold)) { append(project) }
        }
    }
}

/** The long-press menu of a session card or chat row. */
@Composable
internal fun QuickActionsMenu(
    expanded: Boolean,
    actions: List<SessionQuickAction>,
    onDismiss: () -> Unit,
    onAction: (SessionQuickAction) -> Unit,
    offset: DpOffset = DpOffset(56.dp, 0.dp),
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, offset = offset) {
        actions.forEach { action ->
            DropdownMenuItem(
                text = { Text(action.label()) },
                onClick = {
                    onDismiss()
                    onAction(action)
                },
                leadingIcon = { Icon(action.icon(), contentDescription = null) },
            )
        }
    }
}

/**
 * One session (docs/DESIGN.md §7): avatar, title, model · branch, status pill, last activity
 * (monospace for commands), plan progress, control badge and age. Tap opens it; long-press shows
 * quick actions. In the [CardContext.Triage] context the top line names "Computer › project";
 * [emphasis] tints cards that need the user.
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
    context: CardContext = CardContext.Triage,
) {
    val session = entry.session
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    var menuOpen by remember { mutableStateOf(false) }
    val online = entry.online
    val badge = controlBadge(session)
    val title = sessionDisplayTitle(session)
    val project = projectNameOf(session)
    val showWhere = context == CardContext.Triage
    val meta = listOfNotNull(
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
    val a11yActions = sessionA11yActions(actions, onAction)
    val spoken = buildString {
        append(session.agent.displayName).append(" session, ").append(title).append(". ")
        if (showWhere) {
            append("On ").append(entry.machineName)
            if (project != null) append(", project ").append(project)
            append(". ")
        }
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
        session.group?.let { g -> append(", fan-out run ").append(g.index + 1).append(" of ").append(g.size) }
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
                        UnreadDot()
                        Spacer(Modifier.width(6.dp))
                    }
                    if (showWhere) {
                        Text(
                            text = whereText(entry.machineName, project),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    if (online) {
                        StatusPill(status = session.status, since = session.turnStartedAt)
                    } else {
                        OfflinePill()
                    }
                }
                if (showWhere) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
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
                    session.group?.let { g ->
                        Spacer(Modifier.width(12.dp))
                        MetaBadge(Icons.AutoMirrored.Rounded.CallSplit, "Run ${g.index + 1} of ${g.size}")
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
        QuickActionsMenu(
            expanded = menuOpen,
            actions = actions,
            onDismiss = { menuOpen = false },
            onAction = onAction,
        )
    }
}

@Composable
internal fun UnreadDot(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    Box(
        modifier
            .size(8.dp)
            .background(color, CircleShape),
    )
}

/** "working for 3 minutes", "needs you", "offline", ... (spoken; the pill shows the short form). */
internal fun spokenStatus(entry: SessionEntry, now: Long): String {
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
            LaunchedEffect(focus) {
                try {
                    focus.requestFocus()
                } catch (_: RuntimeException) {
                    // not attached yet
                }
            }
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

/**
 * Runs the long-press quick actions of session cards and chat rows (compare a fan-out's runs,
 * interrupt, take over, copy the resume command, rename) with snackbar feedback, and hosts the
 * rename dialog. [sessions] is where the rename dialog finds its session. Without [onOpenFanOut]
 * "Compare" opens the session itself.
 */
@Composable
internal fun rememberSessionQuickActions(
    sessions: List<SessionEntry>,
    snackbar: SnackbarHostState,
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    onOpenFanOut: ((groupId: String) -> Unit)? = null,
): (SessionEntry, SessionQuickAction) -> Unit {
    val repo = LocalAppContainer.current.repository
    val uiScope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    var renameKey by rememberSaveable { mutableStateOf<String?>(null) }
    var takeoverKey by rememberSaveable { mutableStateOf<String?>(null) }
    val open by rememberUpdatedState(onOpenSession)
    val openFanOut by rememberUpdatedState(onOpenFanOut)

    fun takeOver(e: SessionEntry) {
        val name = sessionDisplayTitle(e.session)
        launchRequest(
            uiScope = uiScope,
            snackbar = snackbar,
            machineName = e.machineName,
            request = { repo.takeover(e.machineId, e.session.id) },
            // A session still open in a terminal continues in Baton as a copy (a new session).
            success = { taken -> if (taken.id != e.session.id) "“$name” continues in Baton as a copy" else "“$name” now runs in Baton" },
            actionLabel = "Open",
            onAction = { taken -> open(e.machineId, taken.id) },
        )
    }

    // Taking over a session that runs elsewhere gets the same warning as on the session screen (two agents could edit
    // the same files); history sessions resume at once.
    takeoverKey?.let { key ->
        val target = sessions.firstOrNull { it.key == key }
        if (target == null) {
            SideEffect { takeoverKey = null }
        } else {
            ConfirmTakeoverDialog(
                entry = target,
                onDismiss = { takeoverKey = null },
                onConfirm = {
                    takeoverKey = null
                    takeOver(target)
                },
            )
        }
    }

    renameKey?.let { key ->
        val target = sessions.firstOrNull { it.key == key }
        if (target == null) {
            SideEffect { renameKey = null }
        } else {
            RenameSessionDialog(
                initial = target.session.title,
                onDismiss = { renameKey = null },
                onConfirm = { title ->
                    renameKey = null
                    launchRequest(
                        uiScope = uiScope,
                        snackbar = snackbar,
                        machineName = target.machineName,
                        request = { repo.rename(target.machineId, target.session.id, title) },
                        success = { "Renamed to “$title”" },
                    )
                },
            )
        }
    }

    return remember(repo, uiScope, clipboard, snackbar) {
        { e, action ->
            val s = e.session
            val name = sessionDisplayTitle(s)
            when (action) {
                SessionQuickAction.Open -> open(e.machineId, s.id)
                SessionQuickAction.Compare -> {
                    val group = s.group?.id
                    val compare = openFanOut
                    if (group != null && compare != null) compare(group) else open(e.machineId, s.id)
                }
                SessionQuickAction.Interrupt -> launchRequest(
                    uiScope = uiScope,
                    snackbar = snackbar,
                    machineName = e.machineName,
                    request = { repo.interrupt(e.machineId, s.id) },
                    success = { "Interrupted “$name”" },
                )
                SessionQuickAction.TakeOver -> if (takeoverNeedsConfirmation(e)) takeoverKey = e.key else takeOver(e)
                SessionQuickAction.CopyResume -> s.resumeCommand?.takeIf { it.isNotBlank() }?.let { command ->
                    uiScope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Resume command", command)))
                        // Android 13+ confirms clipboard writes itself.
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            snackbar.showSnackbar("Copied “$command”", withDismissAction = true)
                        }
                    }
                }
                SessionQuickAction.Rename -> renameKey = e.key
            }
        }
    }
}
