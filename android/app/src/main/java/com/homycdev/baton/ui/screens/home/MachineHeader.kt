package com.homycdev.baton.ui.screens.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.RoundedPolygon
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.ui.components.clockTime
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.theme.LocalBatonColors

private val MachineGlyphShapes: List<RoundedPolygon> by lazy {
    listOf(
        MaterialShapes.Cookie4Sided,
        MaterialShapes.Pentagon,
        MaterialShapes.Gem,
        MaterialShapes.Clover4Leaf,
        MaterialShapes.Arch,
        MaterialShapes.Bun,
        MaterialShapes.Puffy,
        MaterialShapes.SoftBurst,
    )
}

/** A stable, per-computer shape so each machine is recognisable at a glance. */
private fun machineShape(machine: MachineState): RoundedPolygon =
    if (machine.online || machine.link == LinkState.Connecting) {
        MachineGlyphShapes[Math.floorMod(machine.id.hashCode(), MachineGlyphShapes.size)]
    } else {
        MaterialShapes.PixelCircle
    }

private fun osIcon(machine: MachineState): ImageVector = when (machine.machine.os ?: machine.info?.os) {
    OsKind.MacOs -> Icons.Rounded.LaptopMac
    OsKind.Windows -> Icons.Rounded.DesktopWindows
    OsKind.Linux, null -> Icons.Rounded.Computer
}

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

/**
 * Computer section header (docs/DESIGN.md §7): name, OS glyph in a per-machine shape, link dot
 * and latency, counts and an overflow menu.
 */
@Composable
internal fun MachineHeader(
    section: MachineSection,
    now: Long,
    onNewSession: () -> Unit,
    onReconnect: () -> Unit,
    onOpenMachines: (() -> Unit)?,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val machine = section.machine
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    var menuOpen by remember { mutableStateOf(false) }
    val active = machine.online || machine.link == LinkState.Connecting
    val counts = buildList {
        if (section.needsYou > 0) add(if (section.needsYou == 1) "1 needs you" else "${section.needsYou} need you")
        if (section.working > 0) add("${section.working} working")
        if (isEmpty() && section.total > 0) add(if (section.total == 1) "1 session" else "${section.total} sessions")
    }
    val status = (listOf(linkLabel(machine, now)) + counts).joinToString(" · ")
    val dotColor: Color = when (machine.link) {
        LinkState.Online -> colors.idle
        LinkState.Connecting -> colors.waiting
        LinkState.Offline -> scheme.outline
        LinkState.Unauthorized, LinkState.Error -> colors.error
    }

    Row(
        modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .semantics(mergeDescendants = true) { heading() },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .background(
                        if (active) scheme.secondaryContainer else scheme.surfaceContainerHighest,
                        machineShape(machine).toShape(),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = osIcon(machine),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (active) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = machine.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (active) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (machine.link == LinkState.Connecting) {
                        LoadingIndicator(modifier = Modifier.size(14.dp), color = dotColor)
                    } else {
                        Box(Modifier.size(8.dp).background(dotColor, CircleShape))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = status,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Rounded.MoreVert, contentDescription = "More for ${machine.displayName}")
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (machine.online) {
                    DropdownMenuItem(
                        text = { Text("New session here") },
                        onClick = {
                            menuOpen = false
                            onNewSession()
                        },
                        leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                    )
                }
                DropdownMenuItem(
                    text = { Text("Reconnect") },
                    onClick = {
                        menuOpen = false
                        onReconnect()
                    },
                    leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                )
                if (machine.link == LinkState.Unauthorized) {
                    DropdownMenuItem(
                        text = { Text("Pair again") },
                        onClick = {
                            menuOpen = false
                            onPair()
                        },
                        leadingIcon = { Icon(Icons.Rounded.QrCodeScanner, contentDescription = null) },
                    )
                }
                if (onOpenMachines != null) {
                    DropdownMenuItem(
                        text = { Text("Open Computers") },
                        onClick = {
                            menuOpen = false
                            onOpenMachines()
                        },
                        leadingIcon = { Icon(Icons.Rounded.Devices, contentDescription = null) },
                    )
                }
            }
        }
    }
}

/**
 * Inline note under a computer that isn't online but still has cached sessions (or was unpaired).
 */
@Composable
internal fun MachineNote(
    machine: MachineState,
    onRetry: () -> Unit,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val (icon, text, action) = when (machine.link) {
        LinkState.Unauthorized -> Triple(
            Icons.Rounded.LinkOff,
            "${machine.displayName} no longer accepts this phone. Pair again to reconnect.",
            "Pair again",
        )
        LinkState.Error -> Triple(
            Icons.Rounded.SyncProblem,
            machine.error?.takeIf { it.isNotBlank() } ?: "Can't connect to ${machine.displayName}.",
            "Retry",
        )
        else -> Triple(
            Icons.Rounded.CloudOff,
            "Can't reach ${machine.displayName}. Showing the last known state.",
            "Retry",
        )
    }
    Row(
        modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(scheme.surfaceContainerLow)
            .heightIn(min = 48.dp)
            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = if (machine.link == LinkState.Unauthorized) onPair else onRetry) { Text(action) }
    }
}

/** Shown under a computer with no sessions at all. */
@Composable
internal fun MachineEmptyRow(
    machine: MachineState,
    onNewSession: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(scheme.surfaceContainerLow)
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (machine.link == LinkState.Connecting) {
            LoadingIndicator(modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(10.dp))
        }
        Text(
            text = when (machine.link) {
                LinkState.Online -> "No sessions yet"
                LinkState.Connecting -> "Connecting…"
                else -> "No sessions seen yet"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (machine.online) {
            TextButton(onClick = onNewSession) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Start one")
            }
        }
    }
}
