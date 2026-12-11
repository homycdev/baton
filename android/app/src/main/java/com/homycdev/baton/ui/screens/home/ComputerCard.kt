package com.homycdev.baton.ui.screens.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.clockTime
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.screens.machines.LinkStatusLine
import com.homycdev.baton.ui.screens.machines.MachineAvatar
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.theme.LocalBatonColors
import com.homycdev.baton.ui.theme.groupedItemShape

/** "Online · 24 ms", "Connecting…", "Offline since 14:02", ... */
internal fun linkLabel(machine: MachineState, now: Long): String = when (machine.link) {
    LinkState.Online -> machine.latencyMs?.let { "Online · $it ms" } ?: "Online"
    LinkState.Connecting -> "Connecting…"
    LinkState.Offline -> machine.lastSeen?.let { seen ->
        if (now - seen < 20L * 60 * 60 * 1000) "Offline since ${clockTime(seen)}" else "Offline since ${relativeTime(seen, now)}"
    } ?: "Offline"
    LinkState.Unauthorized -> "Not paired anymore"
    LinkState.Error -> "Connection problem"
}

/** The last row of an open card: "All 12 chats on Studio", or "Open Studio" when every chat is listed. */
internal fun allChatsLabel(summary: ComputerSummary): String =
    if (summary.total > summary.recent.size) "All ${summary.total} chats on ${summary.machine.displayName}"
    else "Open ${summary.machine.displayName}"

private val CardOuter = 28.dp
private val CardInset = 8.dp
private val InnerOuter = CardOuter - CardInset

/**
 * One computer on Home (docs/DESIGN.md §7 MachineHeader, grown into a card): avatar with the OS
 * glyph, name, link and latency, live counts and the agents in use. Tapping the header opens the
 * computer; the "Recent chats" bar drops down the [RecentChatsLimit] most recent chats (spring
 * motion, the bar morphs into the head of the list), ending with "All N chats on <computer>".
 * An unreachable computer is desaturated and still opens (last known chats).
 */
@Composable
internal fun ComputerCard(
    summary: ComputerSummary,
    expanded: Boolean,
    now: Long,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
    onOpenSession: (SessionEntry) -> Unit,
    onSessionAction: (SessionEntry, SessionQuickAction) -> Unit,
    onRename: () -> Unit,
    onNewSession: () -> Unit,
    onReconnect: () -> Unit,
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    /** Changes (pull to refresh) when the dropdown should take the live order of the chats again. */
    orderGeneration: Int = 0,
) {
    val machine = summary.machine
    val scheme = MaterialTheme.colorScheme
    val name = machine.displayName
    val reachable = machine.online || machine.link == LinkState.Connecting
    val unpaired = machine.link == LinkState.Unauthorized

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                if (!reachable) {
                    colorFilter = OfflineDesaturate
                    alpha = 0.86f
                }
            },
        shape = RoundedCornerShape(CardOuter),
        color = scheme.surfaceContainer,
    ) {
        Column(Modifier.padding(bottom = CardInset)) {
            Row(verticalAlignment = Alignment.Top) {
                ComputerHeader(
                    summary = summary,
                    now = now,
                    onOpen = onOpen,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = CardInset, top = CardInset),
                )
                ComputerMenu(
                    machine = machine,
                    onRename = onRename,
                    onNewSession = onNewSession,
                    onReconnect = onReconnect,
                    onPair = onPair,
                    onOpenSettings = onOpenSettings,
                    modifier = Modifier.padding(top = 12.dp, end = 4.dp),
                )
            }
            Column(Modifier.padding(horizontal = CardInset)) {
                when {
                    unpaired -> UnpairedRow(name = name, onPair = onPair)
                    summary.total == 0 -> EmptyChatsRow(machine = machine, onNewSession = onNewSession)
                    else -> RecentChats(
                        summary = summary,
                        expanded = expanded,
                        now = now,
                        orderGeneration = orderGeneration,
                        onToggle = onToggle,
                        onOpen = onOpen,
                        onOpenSession = onOpenSession,
                        onSessionAction = onSessionAction,
                    )
                }
            }
        }
    }
}

@Composable
private fun ComputerHeader(
    summary: ComputerSummary,
    now: Long,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val machine = summary.machine
    val scheme = MaterialTheme.colorScheme
    val name = machine.displayName
    val lastActive = summary.lastActivity?.let { relativeTime(it, now) }
    Row(
        modifier
            .clip(RoundedCornerShape(InnerOuter))
            .clickable(onClickLabel = "Open $name", role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) { heading() }
            .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        MachineAvatar(
            machineId = machine.id,
            os = machine.info?.os ?: machine.machine.os,
            link = machine.link,
            size = 52.dp,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (summary.agentsInUse.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    AgentsInUse(summary.agentsInUse)
                }
            }
            LinkStatusLine(machine)
            ActivityLine(summary = summary, lastActive = lastActive, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

/** "◌ 2 working  ! 1 needs you" as small tinted pills, or a quiet "12 chats · last active 3h". */
@Composable
private fun ActivityLine(summary: ComputerSummary, lastActive: String?, modifier: Modifier = Modifier) {
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val live = summary.machine.online && (summary.working > 0 || summary.needsYou > 0 || summary.fresh > 0)
    if (live) {
        FlowRow(
            modifier,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (summary.working > 0) {
                CountPill(
                    text = "${summary.working} working",
                    tint = colors.running,
                    glyph = { WorkingGlyph(colors.running) },
                )
            }
            if (summary.needsYou > 0) {
                CountPill(
                    text = if (summary.needsYou == 1) "1 needs you" else "${summary.needsYou} need you",
                    tint = colors.waiting,
                    glyph = { Icon(Icons.Rounded.PriorityHigh, null, Modifier.size(14.dp), tint = colors.waiting) },
                )
            }
            if (summary.fresh > 0) {
                CountPill(
                    text = "${summary.fresh} new",
                    tint = colors.idle,
                    glyph = { Icon(Icons.Rounded.Check, null, Modifier.size(14.dp), tint = colors.idle) },
                )
            }
        }
    } else {
        Text(
            text = computerActivity(summary, lastActive),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

@Composable
private fun AgentsInUse(agents: List<Agent>) {
    Row(
        Modifier.clearAndSetSemantics { },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        agents.forEach { AgentAvatar(it, size = 20.dp) }
    }
}

@Composable
private fun WorkingGlyph(tint: Color) {
    if (rememberReducedMotion()) {
        Box(Modifier.size(10.dp).background(tint, MaterialShapes.Cookie4Sided.toShape()))
    } else {
        LoadingIndicator(modifier = Modifier.size(16.dp), color = tint)
    }
}

@Composable
private fun CountPill(text: String, tint: Color, glyph: @Composable () -> Unit) {
    Row(
        Modifier
            .heightIn(min = 24.dp)
            .background(tint.copy(alpha = 0.14f), CircleShape)
            .padding(start = 6.dp, end = 10.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        glyph()
        Spacer(Modifier.width(5.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = tint, maxLines = 1)
    }
}

@Composable
private fun ComputerMenu(
    machine: MachineState,
    onRename: () -> Unit,
    onNewSession: () -> Unit,
    onReconnect: () -> Unit,
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Rounded.MoreVert, contentDescription = "More for ${machine.displayName}")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuItem("Rename", Icons.Rounded.Edit) { open = false; onRename() }
            if (machine.online) MenuItem("New session here", Icons.Rounded.Add) { open = false; onNewSession() }
            MenuItem("Reconnect", Icons.Rounded.Refresh) { open = false; onReconnect() }
            if (machine.link == LinkState.Unauthorized) {
                MenuItem("Pair again", Icons.Rounded.QrCodeScanner) { open = false; onPair() }
            }
            MenuItem("Computer settings", Icons.Rounded.Settings) { open = false; onOpenSettings() }
        }
    }
}

@Composable
internal fun MenuItem(text: String, icon: ImageVector, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text) },
        onClick = onClick,
        leadingIcon = { Icon(icon, contentDescription = null) },
    )
}

/** The dropdown: a tonal bar that turns into the head of the chat list when open. */
@Composable
private fun RecentChats(
    summary: ComputerSummary,
    expanded: Boolean,
    now: Long,
    orderGeneration: Int,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
    onOpenSession: (SessionEntry) -> Unit,
    onSessionAction: (SessionEntry, SessionQuickAction) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val inner = innerSurface()
    // Rows on screen keep their places while their chats stream, work and finish, so a tap never lands on a chat that
    // just moved under the finger. The live order comes back when the dropdown opens again, the card comes back on
    // screen, or on pull to refresh.
    val order = remember(orderGeneration, expanded) { RowOrder() }
    val rows = order.arrange(summary.recent)
    val count = rows.size + 2 // bar + rows + "All chats"
    val progress by animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = motion.defaultSpatialSpec(),
        label = "recentChats",
    )
    val bottomCorner = InnerOuter + (6.dp - InnerOuter) * progress.coerceIn(0f, 1f)
    val barShape = RoundedCornerShape(
        topStart = InnerOuter,
        topEnd = InnerOuter,
        bottomStart = bottomCorner,
        bottomEnd = bottomCorner,
    )
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(barShape)
                .background(inner)
                .clickable(
                    onClickLabel = if (expanded) "Hide recent chats" else "Show recent chats",
                    role = Role.Button,
                    onClick = onToggle,
                )
                .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                .heightIn(min = 48.dp)
                .padding(start = 16.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Recent chats",
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = if (summary.total > rows.size) "${rows.size} of ${summary.total}" else "${rows.size}",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .size(32.dp)
                    .background(scheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = scheme.onSecondaryContainer,
                    modifier = Modifier
                        .size(22.dp)
                        .rotate(180f * progress),
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top) +
                fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkVertically(motion.fastSpatialSpec(), shrinkTowards = Alignment.Top) +
                fadeOut(motion.fastEffectsSpec()),
            label = "recentChatsList",
        ) {
            Column(
                Modifier.padding(top = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                rows.forEachIndexed { i, e ->
                    // Keyed: a press stays with its chat even if the rows change meanwhile.
                    key(e.key) {
                        ChatRow(
                            entry = e,
                            now = now,
                            shape = groupedItemShape(i + 1, count),
                            containerColor = inner,
                            onOpen = { onOpenSession(e) },
                            onAction = { onSessionAction(e, it) },
                        )
                    }
                }
                AllChatsRow(
                    label = allChatsLabel(summary),
                    shape = groupedItemShape(count - 1, count),
                    onClick = onOpen,
                )
            }
        }
    }
}

/** The dropdown's row order while it is shown ([stableRecentChats]); one per showing of the dropdown. */
private class RowOrder {
    private var keys: List<String> = emptyList()

    fun arrange(fresh: List<SessionEntry>): List<SessionEntry> =
        stableRecentChats(keys, fresh).also { rows -> keys = rows.map { it.key } }
}

/** Rows inside a card: a step above the card in dark theme, crisp white in light theme. */
@Composable
private fun innerSurface(): Color {
    val scheme = MaterialTheme.colorScheme
    return if (LocalBatonColors.current.isDark) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest
}

@Composable
private fun AllChatsRow(label: String, shape: androidx.compose.ui.graphics.Shape, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(innerSurface())
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(start = 16.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = scheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun EmptyChatsRow(machine: MachineState, onNewSession: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(InnerOuter))
            .background(innerSurface())
            .heightIn(min = 52.dp)
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when (machine.link) {
                LinkState.Online -> "No chats yet"
                LinkState.Connecting -> "Looking for chats…"
                else -> "No chats seen yet"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (machine.online) {
            TextButton(onClick = onNewSession, shapes = ButtonDefaults.shapes()) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Start one")
            }
        }
    }
}

@Composable
private fun UnpairedRow(name: String, onPair: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(InnerOuter))
            .background(scheme.errorContainer.copy(alpha = 0.55f))
            .heightIn(min = 52.dp)
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp), tint = scheme.onErrorContainer)
        Spacer(Modifier.width(10.dp))
        Text(
            text = "$name no longer accepts this phone",
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onErrorContainer,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onPair, shapes = ButtonDefaults.shapes()) { Text("Pair again") }
    }
}
