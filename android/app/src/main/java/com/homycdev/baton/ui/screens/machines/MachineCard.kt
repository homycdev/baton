package com.homycdev.baton.ui.screens.machines

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.theme.BatonCode

/**
 * One paired computer on the Computers tab: identity, link, agents with versions and session
 * counts. Tapping it opens the computer (its chats by project); the overflow renames it, opens its
 * settings or reconnects. Problems that need the user (this phone was removed, the identity
 * changed) show right on the card.
 */
@Composable
internal fun MachineCard(
    state: MachineState,
    stats: MachineSessionStats,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val name = state.displayName
    val info = state.info
    val identityProblem = state.link == LinkState.Error && isIdentityError(state.error)
    var menuOpen by remember { mutableStateOf(false) }

    Surface(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = cs.surfaceContainer,
    ) {
        Column(Modifier.padding(top = 16.dp, bottom = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
                MachineAvatar(state.id, info?.os ?: state.machine.os, state.link)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f).padding(top = 2.dp)) {
                    Text(
                        name,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    LinkStatusLine(state)
                    val meta = machineMeta(info?.os ?: state.machine.os, info?.arch, info?.bridgeVersion, info?.hostname)
                    if (meta.isNotEmpty()) {
                        Text(meta, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = "More options for $name")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        MenuRow("Rename", Icons.Rounded.Edit) { menuOpen = false; onRename() }
                        MenuRow("Computer settings", Icons.Rounded.Settings) { menuOpen = false; onOpenSettings() }
                        MenuRow("Reconnect", Icons.Rounded.Refresh) { menuOpen = false; onReconnect() }
                        // A changed identity is never fixed by pairing over it: Computer settings has Forget.
                        if (state.link == LinkState.Unauthorized) {
                            MenuRow("Pair again", Icons.Rounded.QrCodeScanner) { menuOpen = false; onPair() }
                        }
                    }
                }
            }

            if (info != null) {
                FlowRow(
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AgentChip(Agent.Claude, info.agents.claude)
                    AgentChip(Agent.Codex, info.agents.codex)
                }
            }

            when {
                state.link == LinkState.Unauthorized -> CardProblem(
                    icon = Icons.Rounded.LinkOff,
                    text = "$name removed this phone. Pair again to reconnect.",
                    action = "Pair again",
                    actionIcon = Icons.Rounded.QrCodeScanner,
                    onAction = onPair,
                )
                identityProblem -> CardProblem(
                    icon = Icons.Rounded.GppMaybe,
                    text = identityChangedAdvice("This computer's identity changed."),
                    action = "Computer settings",
                    actionIcon = Icons.Rounded.Settings,
                    onAction = onOpenSettings,
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp)
                    .heightIn(min = 32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = sessionSummary(stats) ?: "No chats yet",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Text("Open", style = MaterialTheme.typography.labelLarge, color = cs.primary)
                Icon(
                    Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun MenuRow(text: String, icon: ImageVector, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        onClick = onClick,
    )
}

/** "Claude Code 2.1.345" with the agent's avatar; dimmed when the agent isn't installed. */
@Composable
private fun AgentChip(agent: Agent, info: AgentInfo) {
    val cs = MaterialTheme.colorScheme
    val available = info.available
    Row(
        Modifier
            .alpha(if (available) 1f else 0.55f)
            .background(cs.surfaceContainerHigh, CircleShape)
            .heightIn(min = 32.dp)
            .padding(start = 6.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AgentAvatar(agent, size = 22.dp)
        Spacer(Modifier.width(8.dp))
        Text(agentProductName(agent), style = MaterialTheme.typography.labelLarge, maxLines = 1)
        Spacer(Modifier.width(6.dp))
        Text(
            agentStatusText(info),
            style = if (available) BatonCode.tiny else MaterialTheme.typography.labelSmall,
            color = cs.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CardProblem(icon: ImageVector, text: String, action: String, actionIcon: ImageVector, onAction: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.large,
        color = cs.errorContainer,
        contentColor = cs.onErrorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 14.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onAction,
                shapes = ButtonDefaults.shapes(),
                colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
            ) {
                Icon(actionIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(action)
            }
        }
    }
}
