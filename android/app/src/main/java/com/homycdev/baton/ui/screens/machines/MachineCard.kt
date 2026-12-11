package com.homycdev.baton.ui.screens.machines

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.theme.BatonCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private data class AwayOption(val mode: AwayMode, val label: String, val icon: ImageVector)

private val AwayOptions = listOf(
    AwayOption(AwayMode.Auto, "Auto", Icons.Rounded.BrightnessAuto),
    AwayOption(AwayMode.On, "Away", Icons.Rounded.Smartphone),
    AwayOption(AwayMode.Off, "Here", Icons.Rounded.Computer),
)

/**
 * One paired computer: identity and link, agents, session counts, away mode, the two opt-in
 * controls (terminal approvals, Codex terminal control) and rename / reconnect / forget.
 * Repository calls run in the screen's [scope] so they finish even if the card scrolls away.
 */
@Composable
internal fun MachineCard(
    state: MachineState,
    stats: MachineSessionStats,
    scope: CoroutineScope,
    onPair: () -> Unit,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val name = state.displayName

    // Results of our own calls, shown until the repository publishes newer state.
    var infoOverride by remember(state.info) { mutableStateOf<MachineInfo?>(null) }
    var settingsOverride by remember(state.settings) { mutableStateOf<BridgeSettings?>(null) }
    val info = infoOverride ?: state.info
    val settings = settingsOverride ?: state.settings
    val online = state.online

    var menuOpen by remember { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var forgetting by rememberSaveable { mutableStateOf(false) }
    var explainHooks by rememberSaveable { mutableStateOf(false) }
    var explainCodex by rememberSaveable { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var awayPending by remember { mutableStateOf<AwayMode?>(null) }
    var hooksPending by remember { mutableStateOf<Boolean?>(null) }
    var codexPending by remember { mutableStateOf<Boolean?>(null) }

    val identityProblem = state.link == LinkState.Error && isIdentityError(state.error)
    val unreachable = state.link == LinkState.Offline || (state.link == LinkState.Error && !identityProblem)

    fun changeAway(mode: AwayMode) {
        val current = awayPending ?: settings?.awayMode
        if (mode == current || awayPending != null) return
        haptics.play(HapticSignature.Tick)
        awayPending = mode
        scope.launch {
            repo.setAwayMode(state.id, mode)
                .onSuccess { settingsOverride = it }
                .onFailure { e ->
                    haptics.play(HapticSignature.Alarm)
                    onMessage("Couldn't change away mode on $name: ${e.message ?: "no answer"}")
                }
            awayPending = null
        }
    }

    fun setHooks(on: Boolean) {
        hooksPending = on
        scope.launch {
            if (on) {
                val confirmed = SecureConfirm.confirm(
                    context,
                    "Approve terminal prompts from your phone",
                    "Baton will add hooks to Claude Code's settings on $name",
                )
                if (!confirmed) {
                    hooksPending = null
                    return@launch
                }
            }
            repo.setHooksInstalled(state.id, on)
                .onSuccess {
                    infoOverride = it
                    haptics.play(if (on) HapticSignature.Approve else HapticSignature.Tick)
                    onMessage(
                        if (on) "Terminal prompts on $name can now come to your phone"
                        else "Removed Baton's hooks from Claude Code on $name",
                    )
                }
                .onFailure { e ->
                    haptics.play(HapticSignature.Alarm)
                    onMessage("Couldn't change Claude Code hooks on $name: ${e.message ?: "no answer"}")
                }
            hooksPending = null
        }
    }

    fun setCodex(on: Boolean) {
        codexPending = on
        scope.launch {
            repo.setCodexSharedServer(state.id, on)
                .onSuccess {
                    settingsOverride = it
                    onMessage(if (on) "Codex terminal control is on for $name" else "Codex terminal control is off for $name")
                }
                .onFailure { e ->
                    haptics.play(HapticSignature.Alarm)
                    onMessage("Couldn't change Codex terminal control on $name: ${e.message ?: "no answer"}")
                }
            codexPending = null
        }
    }

    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = cs.surfaceContainer) {
        Column(Modifier.padding(vertical = 16.dp)) {
            // Header: avatar, name, link, meta, overflow menu.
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
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                            onClick = { menuOpen = false; renaming = true },
                        )
                        DropdownMenuItem(
                            text = { Text("Reconnect") },
                            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                haptics.play(HapticSignature.Tick)
                                repo.reconnectAll()
                            },
                        )
                        if (state.link == LinkState.Unauthorized || identityProblem) {
                            DropdownMenuItem(
                                text = { Text("Pair again") },
                                leadingIcon = { Icon(Icons.Rounded.QrCodeScanner, contentDescription = null) },
                                onClick = { menuOpen = false; onPair() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Forget", color = cs.error) },
                            leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null, tint = cs.error) },
                            onClick = { menuOpen = false; forgetting = true },
                        )
                    }
                }
            }

            // Problems that need the user.
            when {
                state.link == LinkState.Unauthorized -> ProblemBanner(
                    icon = Icons.Rounded.LinkOff,
                    title = "$name removed this phone",
                    body = "Pair again to reconnect, or forget this computer.",
                    primary = "Pair again" to onPair,
                    secondary = "Forget" to { forgetting = true },
                )
                identityProblem -> ProblemBanner(
                    icon = Icons.Rounded.GppMaybe,
                    title = "This computer's identity changed",
                    body = "Don't continue unless you reinstalled the Baton bridge or reset its certificate. " +
                        "Pair again to trust the new identity.",
                    primary = "Pair again" to onPair,
                    secondary = null,
                )
            }
            if (unreachable) {
                Column(Modifier.padding(start = 88.dp, end = 16.dp, top = 8.dp)) {
                    Text(
                        if (state.info != null) "Showing the last known state." else "Baton hasn't reached this computer yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                    )
                    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = {
                                haptics.play(HapticSignature.Press)
                                repo.reconnectAll()
                            },
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Reconnect")
                        }
                        TextButton(onClick = { showHelp = !showHelp }, shapes = ButtonDefaults.shapes()) {
                            Icon(Icons.AutoMirrored.Rounded.HelpOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (showHelp) "Hide tips" else "Troubleshoot")
                        }
                    }
                    AnimatedVisibility(visible = showHelp, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        TroubleshootTips(state.activeHost ?: state.machine.lastHost ?: state.machine.hosts.firstOrNull())
                    }
                }
            }

            // Agents.
            CardLabel("Agents")
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgentTile(Agent.Claude, info?.agents?.claude, Modifier.weight(1f))
                AgentTile(Agent.Codex, info?.agents?.codex, Modifier.weight(1f))
            }
            sessionSummary(stats)?.let { summary ->
                Row(
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Terminal, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(summary, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                }
            }

            // Away mode.
            if (settings != null) {
                val awayMode = awayPending ?: settings.awayMode
                CardLabel("Away mode")
                Column(Modifier.padding(horizontal = 16.dp).alpha(if (online) 1f else 0.6f)) {
                    ButtonGroup(
                        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    ) {
                        AwayOptions.forEachIndexed { index, option ->
                            customItem(
                                buttonGroupContent = {
                                    val interaction = remember { MutableInteractionSource() }
                                    ToggleButton(
                                        checked = awayMode == option.mode,
                                        onCheckedChange = { changeAway(option.mode) },
                                        enabled = online,
                                        interactionSource = interaction,
                                        shapes = when (index) {
                                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                            AwayOptions.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                        },
                                        colors = segmentedToggleColors(),
                                        modifier = Modifier.weight(1f).animateWidth(interaction),
                                    ) {
                                        Icon(
                                            if (awayMode == option.mode) Icons.Rounded.Check else option.icon,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(option.label, maxLines = 1)
                                    }
                                },
                                menuContent = { menuState ->
                                    DropdownMenuItem(
                                        text = { Text(option.label) },
                                        leadingIcon = { Icon(option.icon, contentDescription = null) },
                                        trailingIcon = if (awayMode == option.mode) {
                                            { Icon(Icons.Rounded.Check, contentDescription = "Selected") }
                                        } else null,
                                        enabled = online,
                                        onClick = {
                                            changeAway(option.mode)
                                            menuState.dismiss()
                                        },
                                    )
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        awayExplanation(awayMode, settings.awayIdleSeconds),
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                    )
                    if (online && info != null) {
                        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                if (info.away) Icons.Rounded.Bedtime else Icons.Rounded.Computer,
                                contentDescription = null,
                                tint = cs.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (info.away) "Right now: you're away from $name" else "Right now: you're at $name",
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.primary,
                            )
                        }
                    }
                }
            }

            // Opt-in controls.
            val claudeAvailable = info?.agents?.claude?.available == true
            val codexAvailable = info?.agents?.codex?.available == true
            val hooksOn = hooksPending ?: (info?.hooksInstalled == true)
            val codexOn = codexPending ?: (settings?.codexSharedServer == true)
            SegmentedGroup(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)) {
                item { shape ->
                    SwitchRow(
                        shape = shape,
                        title = "Approve terminal prompts from phone",
                        summary = when {
                            !online -> "Connect to $name to change this"
                            hooksOn -> "Claude Code in your terminals asks your phone when you're away"
                            !claudeAvailable -> "Claude Code isn't installed on $name"
                            else -> "Off · terminal sessions ask on the computer"
                        },
                        icon = Icons.Rounded.VerifiedUser,
                        checked = hooksOn,
                        enabled = online && info != null && (claudeAvailable || hooksOn),
                        busy = hooksPending != null,
                        containerColor = cs.surfaceContainerHigh,
                        onCheckedChange = { on -> if (on) explainHooks = true else setHooks(false) },
                    )
                }
                item { shape ->
                    SwitchRow(
                        shape = shape,
                        title = "Codex terminal control",
                        summary = when {
                            !online -> "Connect to $name to change this"
                            codexOn -> "New codex terminal sessions attach to the bridge"
                            !codexAvailable -> "Codex isn't installed on $name"
                            else -> "Off · steer only sessions started from Baton"
                        },
                        icon = Icons.Rounded.Terminal,
                        checked = codexOn,
                        enabled = online && settings != null && (codexAvailable || codexOn),
                        busy = codexPending != null,
                        containerColor = cs.surfaceContainerHigh,
                        onCheckedChange = { on -> if (on) explainCodex = true else setCodex(false) },
                    )
                }
            }
        }
    }

    if (renaming) {
        RenameDialog(
            current = name,
            onDismiss = { renaming = false },
            onRename = { newName ->
                renaming = false
                haptics.play(HapticSignature.Press)
                scope.launch {
                    repo.renameMachine(state.id, newName)
                        .onSuccess { onMessage("Renamed to $newName") }
                        .onFailure { onMessage(it.message ?: "Couldn't rename the computer") }
                }
            },
        )
    }
    if (forgetting) {
        AlertDialog(
            onDismissRequest = { forgetting = false },
            icon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
            title = { Text("Forget $name?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Baton removes this computer and its sign-in from this phone. You can pair it again later.")
                    Text("To also remove this phone on the computer, run this there:")
                    CommandChip("baton devices revoke ${state.machine.deviceId}")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        forgetting = false
                        haptics.play(HapticSignature.Press)
                        scope.launch {
                            repo.forgetMachine(state.id)
                            onMessage("Forgot $name")
                        }
                    },
                ) { Text("Forget", color = cs.error) }
            },
            dismissButton = { TextButton(onClick = { forgetting = false }) { Text("Cancel") } },
        )
    }
    if (explainHooks) {
        AlertDialog(
            onDismissRequest = { explainHooks = false },
            icon = { Icon(Icons.Rounded.VerifiedUser, contentDescription = null) },
            title = { Text("Approve terminal prompts from your phone?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Baton adds hook entries to ~/.claude/settings.json on $name (saving a backup of the file " +
                            "first) and a small helper script in ~/.baton/bin.",
                    )
                    Text(
                        "Claude Code sessions in your terminals then send their permission prompts to Baton. " +
                            "They come to your phone when you're away (see Away mode) and stay on the computer otherwise.",
                    )
                    Text("You can turn this off anytime; Baton removes its entries again.")
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        explainHooks = false
                        setHooks(true)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Turn on") }
            },
            dismissButton = { TextButton(onClick = { explainHooks = false }) { Text("Cancel") } },
        )
    }
    if (explainCodex) {
        AlertDialog(
            onDismissRequest = { explainCodex = false },
            icon = { Icon(Icons.Rounded.Terminal, contentDescription = null) },
            title = { Text("Turn on Codex terminal control?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "New codex sessions you start in a terminal on $name attach to the bridge, so you can " +
                            "steer them and approve their requests from your phone.",
                    )
                    Text(
                        "They run commands in the bridge's environment (its PATH and variables) and lose their " +
                            "backend if the bridge stops. Sessions already running aren't affected.",
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        explainCodex = false
                        setCodex(true)
                    },
                    shapes = ButtonDefaults.shapes(),
                ) { Text("Turn on") }
            },
            dismissButton = { TextButton(onClick = { explainCodex = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CardLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun AgentTile(agent: Agent, info: AgentInfo?, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val available = info?.available == true
    Surface(modifier = modifier, shape = MaterialTheme.shapes.medium, color = cs.surfaceContainerHigh) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AgentAvatar(agent, modifier = Modifier.alpha(if (available) 1f else 0.4f), size = 28.dp)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(agentProductName(agent), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    agentStatusText(info),
                    style = if (available) BatonCode.small else MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ProblemBanner(
    icon: ImageVector,
    title: String,
    body: String,
    primary: Pair<String, () -> Unit>,
    secondary: Pair<String, () -> Unit>?,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = cs.errorContainer,
        contentColor = cs.onErrorContainer,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleSmall)
            }
            Spacer(Modifier.height(6.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = primary.second,
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(primary.first)
                }
                if (secondary != null) {
                    TextButton(onClick = secondary.second, shapes = ButtonDefaults.shapes()) {
                        Text(secondary.first, color = cs.onErrorContainer)
                    }
                }
            }
        }
    }
}

@Composable
private fun TroubleshootTips(host: String?) {
    val cs = MaterialTheme.colorScheme
    val route = routeLabel(host)
    val tips = buildList {
        add("Is the computer awake and the bridge running? Check with:")
        add(
            when (route) {
                "Tailscale" -> "Is Tailscale connected on this phone and on the computer?"
                "LAN" -> "Is this phone on the same Wi-Fi as the computer (not mobile data)?"
                else -> "Are both devices on the same Wi-Fi, or both on Tailscale?"
            },
        )
        add("Does the computer's firewall allow incoming connections to the bridge (port 22866)?")
    }
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tips.forEachIndexed { index, tip ->
            Row {
                Text("•", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(tip, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            }
            if (index == 0) CommandChip("baton status")
        }
    }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(current, selection = TextRange(0, current.length)))
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val trimmed = value.text.trim()
    val valid = trimmed.isNotEmpty() && trimmed != current && trimmed.length <= 60
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
        title = { Text("Rename computer") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Name") },
                singleLine = true,
                supportingText = { Text("Only on this phone. The bridge keeps its own name.") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) onRename(trimmed) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(onClick = { onRename(trimmed) }, enabled = valid) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
