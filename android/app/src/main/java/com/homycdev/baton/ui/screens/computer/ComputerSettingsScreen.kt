package com.homycdev.baton.ui.screens.computer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.LinkOff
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
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import com.homycdev.baton.ui.screens.home.requestScope
import com.homycdev.baton.ui.screens.machines.ClickRow
import com.homycdev.baton.ui.screens.machines.CommandChip
import com.homycdev.baton.ui.screens.machines.LinkStatusLine
import com.homycdev.baton.ui.screens.machines.MachineAvatar
import com.homycdev.baton.ui.screens.machines.SegmentedGroup
import com.homycdev.baton.ui.screens.machines.SegmentedRow
import com.homycdev.baton.ui.screens.machines.SwitchRow
import com.homycdev.baton.ui.screens.machines.agentProductName
import com.homycdev.baton.ui.screens.machines.agentStatusText
import com.homycdev.baton.ui.screens.machines.awayExplanation
import com.homycdev.baton.ui.screens.machines.isIdentityError
import com.homycdev.baton.ui.screens.machines.machineMeta
import com.homycdev.baton.ui.screens.machines.routeLabel
import com.homycdev.baton.ui.screens.machines.segmentedToggleColors
import com.homycdev.baton.ui.theme.BatonCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class AwayOption(val mode: AwayMode, val label: String, val icon: ImageVector)

private val AwayOptions = listOf(
    AwayOption(AwayMode.Auto, "Auto", Icons.Rounded.BrightnessAuto),
    AwayOption(AwayMode.On, "Away", Icons.Rounded.Smartphone),
    AwayOption(AwayMode.Off, "Here", Icons.Rounded.Computer),
)

/**
 * Everything about one computer in one place: name, agents and versions, Away mode, approving
 * terminal prompts from the phone, Codex terminal control, connection, and Forget.
 */
@Composable
fun ComputerSettingsScreen(
    machineId: String,
    onBack: () -> Unit,
    onPair: () -> Unit,
    onForgotten: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val repo = LocalAppContainer.current.repository
    val cs = MaterialTheme.colorScheme
    val layoutDirection = LocalLayoutDirection.current
    val machines by repo.machines.collectAsStateWithLifecycle()
    val state = machines.firstOrNull { it.id == machineId }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val renamer = rememberComputerRenamer(snackbar)
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val showMessage: (String) -> Unit = { text ->
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text, withDismissAction = true)
        }
    }

    var seen by remember { mutableStateOf(false) }
    var missing by remember { mutableStateOf(false) }
    LaunchedEffect(state == null) {
        if (state != null) {
            seen = true
            missing = false
        } else if (seen) {
            onForgotten()
        } else {
            delay(1_500)
            missing = true
        }
    }

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Computer settings", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = cs.surface,
                    scrolledContainerColor = cs.surfaceContainer,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = cs.surface,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        if (state == null) {
            if (missing) Text(
                "This computer isn't paired with this phone anymore.",
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(padding)
                    .fillMaxWidth()
                    .padding(32.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp + padding.calculateStartPadding(layoutDirection),
                    end = 16.dp + padding.calculateEndPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                    bottom = padding.calculateBottomPadding() + 32.dp,
                ),
            ) {
                item(key = "settings") {
                    ComputerSettingsContent(
                        state = state,
                        onRename = { renamer.open(machineId) },
                        onPair = onPair,
                        onMessage = showMessage,
                        onForget = onForgotten,
                    )
                }
            }
        }
    }
}

@Composable
private fun ComputerSettingsContent(
    state: MachineState,
    onRename: () -> Unit,
    onPair: () -> Unit,
    onMessage: (String) -> Unit,
    onForget: () -> Unit,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val name = state.displayName
    // Requests run in the process scope so they finish even if the user leaves this screen.
    val scope = requestScope

    // Results of our own calls, shown until the repository publishes newer state.
    var infoOverride by remember(state.info) { mutableStateOf<MachineInfo?>(null) }
    var settingsOverride by remember(state.settings) { mutableStateOf<BridgeSettings?>(null) }
    val info = infoOverride ?: state.info
    val settings = settingsOverride ?: state.settings
    val online = state.online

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

    Column {
        // ------------------------------------------------------------------------ identity
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MachineAvatar(state.id, info?.os ?: state.machine.os, state.link, size = 88.dp)
            Spacer(Modifier.height(14.dp))
            Text(
                name,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            LinkStatusLine(state)
            val meta = machineMeta(info?.os ?: state.machine.os, info?.arch, info?.bridgeVersion, info?.hostname)
            if (meta.isNotEmpty()) {
                Text(meta, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = onRename,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Rename")
                }
                FilledTonalButton(
                    onClick = {
                        haptics.play(HapticSignature.Tick)
                        repo.reconnectAll()
                    },
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Reconnect")
                }
            }
        }

        // ------------------------------------------------------------------------ problems
        when {
            state.link == LinkState.Unauthorized -> ProblemBanner(
                icon = Icons.Rounded.LinkOff,
                title = "$name removed this phone",
                body = "Pair again to reconnect, or forget this computer.",
                primary = "Pair again" to onPair,
                primaryIcon = Icons.Rounded.QrCodeScanner,
                secondary = "Forget" to { forgetting = true },
            )
            // Baton never swaps the certificate of a paired computer (a pairing code could name any computer): the
            // way to trust a new identity is to forget this one, then pair again.
            identityProblem -> ProblemBanner(
                icon = Icons.Rounded.GppMaybe,
                title = "This computer's identity changed",
                body = "Don't trust it unless you reinstalled Baton bridge there or reset its certificate. If you did, " +
                    "forget this computer, then pair it again.",
                primary = "Forget" to { forgetting = true },
                primaryIcon = Icons.Rounded.Delete,
                secondary = null,
            )
        }
        if (unreachable) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = cs.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        if (state.info != null) "$name isn't reachable. Showing the last known state."
                        else "Baton hasn't reached $name yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { showHelp = !showHelp },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.HelpOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (showHelp) "Hide tips" else "Troubleshoot")
                    }
                    AnimatedVisibility(visible = showHelp, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        TroubleshootTips(state.activeHost ?: state.machine.lastHost ?: state.machine.hosts.firstOrNull())
                    }
                }
            }
        }

        // ------------------------------------------------------------------------ agents
        GroupTitle("Agents")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AgentTile(Agent.Claude, info?.agents?.claude, Modifier.weight(1f))
            AgentTile(Agent.Codex, info?.agents?.codex, Modifier.weight(1f))
        }

        // ------------------------------------------------------------------------ away mode
        if (settings != null) {
            val awayMode = awayPending ?: settings.awayMode
            GroupTitle("Away mode")
            SegmentedGroup {
                item { shape ->
                    SegmentedRow(
                        shape = shape,
                        title = "When prompts come to your phone",
                        summary = awayExplanation(awayMode, settings.awayIdleSeconds),
                        icon = if (online && info?.away == true) Icons.Rounded.Bedtime else Icons.Rounded.Computer,
                        enabled = online,
                        below = {
                            Column(Modifier.alpha(if (online) 1f else 0.6f)) {
                                ButtonGroup(
                                    overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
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
                                if (online && info != null) {
                                    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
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
                        },
                    )
                }
            }
        }

        // ------------------------------------------------------------------------ control
        val claudeAvailable = info?.agents?.claude?.available == true
        val codexAvailable = info?.agents?.codex?.available == true
        val hooksOn = hooksPending ?: (info?.hooksInstalled == true)
        val codexOn = codexPending ?: (settings?.codexSharedServer == true)
        GroupTitle("Control from your phone")
        SegmentedGroup {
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
                    onCheckedChange = { on -> if (on) explainCodex = true else setCodex(false) },
                )
            }
        }

        // ------------------------------------------------------------------------ connection
        val host = state.activeHost ?: state.machine.lastHost ?: state.machine.hosts.firstOrNull()
        GroupTitle("Connection")
        SegmentedGroup {
            if (host != null) {
                item { shape ->
                    SegmentedRow(
                        shape = shape,
                        title = listOfNotNull(routeLabel(host), "port ${state.machine.port}").joinToString(" · "),
                        summary = host,
                        icon = Icons.Rounded.Lan,
                    )
                }
            }
            if (state.link == LinkState.Unauthorized) {
                item { shape ->
                    ClickRow(
                        shape = shape,
                        title = "Pair again",
                        summary = "Scan a new code from $name",
                        icon = Icons.Rounded.QrCodeScanner,
                        onClick = onPair,
                    )
                }
            }
            item { shape ->
                ClickRow(
                    shape = shape,
                    title = "Forget this computer",
                    summary = "Remove $name and its sign-in from this phone",
                    icon = Icons.Rounded.Delete,
                    accent = cs.error,
                    trailingIcon = null,
                    onClick = { forgetting = true },
                )
            }
        }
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
                            onForget()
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
private fun GroupTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun AgentTile(agent: Agent, info: AgentInfo?, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val available = info?.available == true
    Surface(modifier = modifier, shape = MaterialTheme.shapes.large, color = cs.surfaceContainer) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            AgentAvatar(agent, modifier = Modifier.alpha(if (available) 1f else 0.4f), size = 32.dp)
            Spacer(Modifier.width(12.dp))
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
    primaryIcon: ImageVector,
    secondary: Pair<String, () -> Unit>?,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.large,
        color = cs.errorContainer,
        contentColor = cs.onErrorContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 16.dp),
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
                    Icon(primaryIcon, contentDescription = null, modifier = Modifier.size(18.dp))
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
