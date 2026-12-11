package com.homycdev.baton.ui.screens.machines

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.screens.computer.needsYou
import com.homycdev.baton.ui.screens.computer.rememberComputerRenamer
import com.homycdev.baton.ui.screens.offline.rememberPhoneOnline
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Computers" tab: one card per paired computer (link, agents and versions, chats); a card opens
 * the computer ([onOpenMachine]: its chats by project) and its menu renames it or opens its
 * settings ([onOpenMachineSettings]: away mode, terminal approvals, Codex terminal control,
 * forget). Pull to reconnect, and pairing.
 */
@Composable
fun MachinesScreen(
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenMachine: ((machineId: String) -> Unit)? = null,
    onOpenMachineSettings: ((machineId: String) -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val haptics = LocalHaptics.current
    val machines by repo.machines.collectAsStateWithLifecycle()
    val sessions by repo.sessions.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val renamer = rememberComputerRenamer(snackbar)
    val phoneOnline = rememberPhoneOnline()
    val sorted = remember(machines) {
        machines.sortedWith(
            compareBy<MachineState>(
                {
                    when (it.link) {
                        LinkState.Online -> 0
                        LinkState.Connecting -> 1
                        LinkState.Unauthorized, LinkState.Error -> 2
                        LinkState.Offline -> 3
                    }
                },
                { it.displayName.lowercase() },
                { it.id },
            ),
        )
    }
    val stats = remember(sessions, approvals) {
        val approvalKeys = approvals.mapTo(HashSet()) { "${it.machineId}/${it.approval.sessionId}" }
        sessions.groupBy { it.machineId }.mapValues { (_, list) ->
            MachineSessionStats(
                // An unreachable computer's states are stale: count only what is live now.
                working = list.count { it.online && it.session.status == SessionStatus.Running },
                // The same rule as Home and the computer screen.
                needsYou = list.count { it.needsYou(approvalKeys) },
                live = list.count { it.online && it.session.status != SessionStatus.Ended },
                total = list.size,
            )
        }
    }

    var refreshing by remember { mutableStateOf(false) }
    val refreshState = rememberPullToRefreshState()

    Scaffold(
        modifier = modifier,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Computers") },
                // When this phone has no network, say so: the computers aren't the problem.
                subtitle = { Text(computersSubtitle(machines.map { it.link }, phoneOnline)) },
                actions = {
                    if (machines.isNotEmpty()) {
                        FilledTonalButton(
                            onClick = {
                                haptics.play(HapticSignature.Press)
                                onPair()
                            },
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Pair")
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        // The app's bottom bar already pads the bottom (the modifier from BatonAppRoot).
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
    ) { padding ->
        if (machines.isEmpty()) {
            EmptyComputers(
                demoMode = settings.demoMode,
                onPair = {
                    haptics.play(HapticSignature.Press)
                    onPair()
                },
                onExploreDemo = {
                    haptics.play(HapticSignature.Press)
                    scope.launch { container.settings.update { it.copy(demoMode = true) } }
                },
                modifier = Modifier.padding(padding),
            )
        } else {
            val layoutDirection = LocalLayoutDirection.current
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    repo.reconnectAll()
                    scope.launch {
                        delay(700)
                        withTimeoutOrNull(6_000) {
                            repo.machines.first { list -> list.none { it.link == LinkState.Connecting } }
                        }
                        refreshing = false
                    }
                },
                state = refreshState,
                modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
                indicator = {
                    PullToRefreshDefaults.LoadingIndicator(
                        state = refreshState,
                        isRefreshing = refreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                },
            ) {
                LazyColumn(
                    // The top bar collapses before pull-to-refresh starts.
                    modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
                    contentPadding = PaddingValues(
                        start = 16.dp + padding.calculateStartPadding(layoutDirection),
                        end = 16.dp + padding.calculateEndPadding(layoutDirection),
                        top = 8.dp,
                        bottom = 24.dp + padding.calculateBottomPadding(),
                    ),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(sorted, key = { it.id }) { machine ->
                        MachineCard(
                            state = machine,
                            stats = stats[machine.id] ?: MachineSessionStats(),
                            onOpen = {
                                haptics.play(HapticSignature.Tick)
                                (onOpenMachine ?: onOpenMachineSettings)?.invoke(machine.id)
                            },
                            onRename = { renamer.open(machine.id) },
                            onOpenSettings = { (onOpenMachineSettings ?: onOpenMachine)?.invoke(machine.id) },
                            onReconnect = {
                                haptics.play(HapticSignature.Tick)
                                repo.reconnectAll()
                            },
                            onPair = onPair,
                            modifier = Modifier.animateItem(),
                        )
                    }
                    item(key = "pair-another") {
                        OutlinedButton(
                            onClick = {
                                haptics.play(HapticSignature.Press)
                                onPair()
                            },
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .animateItem(),
                        ) {
                            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("Pair another computer")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyComputers(
    demoMode: Boolean,
    onPair: () -> Unit,
    onExploreDemo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ShapeCluster(extent = 200.dp)
        Spacer(Modifier.height(16.dp))
        Text(
            "Pair your first computer",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Baton talks straight to a small bridge on your computer, over your Wi-Fi or Tailscale. " +
                "Nothing goes through the cloud.",
            style = MaterialTheme.typography.bodyLarge,
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 480.dp),
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = onPair,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp).heightIn(min = ButtonDefaults.MediumContainerHeight),
            contentPadding = ButtonDefaults.contentPaddingFor(ButtonDefaults.MediumContainerHeight),
        ) {
            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(ButtonDefaults.MediumContainerHeight)))
            Spacer(Modifier.width(10.dp))
            Text("Pair a computer", style = ButtonDefaults.textStyleFor(ButtonDefaults.MediumContainerHeight))
        }
        if (!demoMode) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onExploreDemo,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp).heightIn(min = 48.dp),
            ) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Explore the demo")
            }
        }
        Spacer(Modifier.height(32.dp))
        Row(Modifier.fillMaxWidth().widthIn(max = 480.dp)) {
            Text("Set up a computer", style = MaterialTheme.typography.titleMedium, color = cs.primary)
        }
        Spacer(Modifier.height(16.dp))
        SetupSteps(Modifier.widthIn(max = 480.dp))
        Spacer(Modifier.height(24.dp))
    }
}
