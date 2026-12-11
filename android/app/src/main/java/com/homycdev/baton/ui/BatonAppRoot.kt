package com.homycdev.baton.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.SpaceDashboard
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.nav.Navigator
import com.homycdev.baton.ui.nav.Route
import com.homycdev.baton.ui.nav.isTab
import com.homycdev.baton.ui.screens.computer.ComputerScreen
import com.homycdev.baton.ui.screens.computer.ComputerSettingsScreen
import com.homycdev.baton.ui.screens.home.HomeScreen
import com.homycdev.baton.ui.screens.inbox.InboxScreen
import com.homycdev.baton.ui.screens.lab.HapticsLabScreen
import com.homycdev.baton.ui.screens.machines.MachinesScreen
import com.homycdev.baton.ui.screens.newsession.NewSessionSheet
import com.homycdev.baton.ui.screens.onboarding.OnboardingScreen
import com.homycdev.baton.ui.screens.pair.PairScreen
import com.homycdev.baton.ui.screens.session.SessionScreen
import com.homycdev.baton.ui.screens.settings.SettingsScreen
import kotlinx.coroutines.flow.Flow

private data class Tab(val route: Route, val label: String, val icon: ImageVector)

private val Tabs = listOf(
    Tab(Route.Home, "Sessions", Icons.Rounded.SpaceDashboard),
    Tab(Route.Inbox, "Inbox", Icons.Rounded.Inbox),
    Tab(Route.Machines, "Computers", Icons.Rounded.Devices),
)

/**
 * App root: back stack, bottom navigation, the new-session sheet, deep links and the foreground
 * haptic reactions to live events (docs/DESIGN.md §6).
 */
@Composable
fun BatonAppRoot(pendingRoutes: Flow<Route>, modifier: Modifier = Modifier) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val haptics = LocalHaptics.current
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val inbox by repo.inbox.collectAsStateWithLifecycle()

    val navigator = rememberSaveable(saver = Navigator.Saver) {
        Navigator(listOf(if (settings.onboardingDone || settings.demoMode) Route.Home else Route.Onboarding))
    }
    val stateHolder = rememberSaveableStateHolder()
    var showNewSession by rememberSaveable { mutableStateOf(false) }
    var preselectMachine by rememberSaveable { mutableStateOf<String?>(null) }
    var preselectCwd by rememberSaveable { mutableStateOf<String?>(null) }

    // Deep links / notification taps.
    LaunchedEffect(navigator) {
        pendingRoutes.collect { route ->
            when {
                route.isTab -> navigator.selectTab(route)
                navigator.current == Route.Onboarding &&
                    (route is Route.Session || route is Route.Machine || route is Route.MachineSettings) -> {
                    navigator.resetTo(Route.Home); navigator.push(route)
                }
                else -> navigator.push(route)
            }
        }
    }

    // Drop saved UI state of screens that left the back stack.
    LaunchedEffect(navigator) {
        var previous = emptySet<String>()
        snapshotFlow { navigator.backStack.map { it.key }.toSet() }.collect { keys ->
            (previous - keys).forEach { stateHolder.removeState(it) }
            previous = keys
        }
    }

    // Foreground haptics for live events.
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentSettings by rememberUpdatedState(settings)
    LaunchedEffect(repo, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            repo.events.collect { event ->
                val signature = when (event) {
                    is RepoEvent.ApprovalRequested -> HapticSignature.Knock
                    is RepoEvent.NoticeReceived -> when (event.notice.kind) {
                        NoticeKind.TurnComplete -> HapticSignature.Chime
                        NoticeKind.Error -> HapticSignature.Alarm
                        NoticeKind.NeedsInput, NoticeKind.Info -> HapticSignature.Message
                        NoticeKind.SessionStarted -> HapticSignature.Spark
                        NoticeKind.SessionEnded -> null
                    }
                    is RepoEvent.LinkChanged -> when {
                        event.from == LinkState.Online && event.to != LinkState.Online -> HapticSignature.Disconnect
                        event.to == LinkState.Online && event.from == LinkState.Offline -> HapticSignature.Reconnect
                        else -> null
                    }
                    is RepoEvent.StreamingTick -> {
                        val open = navigator.current as? Route.Session
                        if (currentSettings.streamingTexture && open != null &&
                            open.machineId == event.machineId && open.sessionId == event.sessionId
                        ) HapticSignature.Texture else null
                    }
                    else -> null
                }
                signature?.let(haptics::play)
            }
        }
    }

    BackHandler(enabled = navigator.canPop) { navigator.pop() }

    val unreadInbox = inbox.count { !it.read }

    Scaffold(
        modifier = modifier,
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            AnimatedVisibility(
                visible = navigator.current.isTab,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
            ) {
                ShortNavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    Tabs.forEach { tab ->
                        val badge = when (tab.route) {
                            Route.Home -> approvals.size
                            Route.Inbox -> unreadInbox
                            else -> 0
                        }
                        ShortNavigationBarItem(
                            selected = navigator.currentTab == tab.route,
                            onClick = {
                                if (navigator.currentTab != tab.route) haptics.play(HapticSignature.Tick)
                                navigator.selectTab(tab.route)
                            },
                            icon = {
                                BadgedBox(badge = { if (badge > 0) Badge { Text(badge.toString()) } }) {
                                    Icon(tab.icon, contentDescription = null)
                                }
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { inner ->
        AnimatedContent(
            targetState = navigator.current,
            contentKey = { it.key },
            transitionSpec = {
                val bothTabs = initialState.isTab && targetState.isTab
                val forward = navigator.backStack.contains(initialState)
                when {
                    bothTabs -> fadeIn(tween(220, delayMillis = 60)) togetherWith fadeOut(tween(120))
                    forward -> (slideInHorizontally(tween(320)) { it / 4 } + fadeIn(tween(220))) togetherWith
                        (slideOutHorizontally(tween(320)) { -it / 8 } + fadeOut(tween(160)))
                    else -> (slideInHorizontally(tween(320)) { -it / 8 } + fadeIn(tween(220))) togetherWith
                        (slideOutHorizontally(tween(320)) { it / 4 } + fadeOut(tween(160)))
                }
            },
            label = "nav",
        ) { route ->
            stateHolder.SaveableStateProvider(route.key) {
                val tabModifier = Modifier.padding(bottom = inner.calculateBottomPadding())
                val openSession: (String, String) -> Unit = { m, s -> navigator.push(Route.Session(m, s)) }
                val openMachine: (String) -> Unit = { m -> navigator.push(Route.Machine(m)) }
                val openMachineSettings: (String) -> Unit = { m -> navigator.push(Route.MachineSettings(m)) }
                val newSession: (String?, String?) -> Unit = { m, cwd ->
                    preselectMachine = m
                    preselectCwd = cwd
                    showNewSession = true
                }
                when (route) {
                    Route.Home -> HomeScreen(
                        onOpenSession = openSession,
                        onNewSession = { machineId -> newSession(machineId, null) },
                        onPair = { navigator.push(Route.Pair()) },
                        onOpenSettings = { navigator.push(Route.Settings) },
                        modifier = tabModifier,
                        onOpenMachines = { navigator.selectTab(Route.Machines) },
                        onOpenMachine = openMachine,
                        onOpenMachineSettings = openMachineSettings,
                    )
                    Route.Inbox -> InboxScreen(onOpenSession = openSession, modifier = tabModifier)
                    Route.Machines -> MachinesScreen(
                        onPair = { navigator.push(Route.Pair()) },
                        onOpenSettings = { navigator.push(Route.Settings) },
                        modifier = tabModifier,
                        onOpenMachine = openMachine,
                        onOpenMachineSettings = openMachineSettings,
                    )
                    is Route.Machine -> ComputerScreen(
                        machineId = route.machineId,
                        onBack = { navigator.pop() },
                        onOpenSession = openSession,
                        onNewSession = newSession,
                        onOpenSettings = { openMachineSettings(route.machineId) },
                        onPair = { navigator.push(Route.Pair()) },
                    )
                    is Route.MachineSettings -> ComputerSettingsScreen(
                        machineId = route.machineId,
                        onBack = { navigator.pop() },
                        onPair = { navigator.push(Route.Pair()) },
                        onForgotten = {
                            // Every screen of a forgotten computer leaves the back stack.
                            val id = route.machineId
                            navigator.removeWhere { r ->
                                (r is Route.Machine && r.machineId == id) ||
                                    (r is Route.MachineSettings && r.machineId == id) ||
                                    (r is Route.Session && r.machineId == id)
                            }
                        },
                    )
                    is Route.Session -> SessionScreen(
                        machineId = route.machineId,
                        sessionId = route.sessionId,
                        onBack = { navigator.pop() },
                        onOpenSession = { m, s ->
                            navigator.pop()
                            navigator.push(Route.Session(m, s))
                        },
                    )
                    Route.Settings -> SettingsScreen(
                        onBack = { navigator.pop() },
                        onOpenHapticsLab = { navigator.push(Route.HapticsLab) },
                    )
                    Route.HapticsLab -> HapticsLabScreen(onBack = { navigator.pop() })
                    is Route.Pair -> PairScreen(
                        initialLink = route.link,
                        onDone = {
                            if (navigator.backStack.any { it == Route.Onboarding }) navigator.resetTo(Route.Home)
                            else navigator.pop()
                        },
                        onBack = { navigator.pop() },
                    )
                    Route.Onboarding -> OnboardingScreen(
                        onPair = { navigator.push(Route.Pair()) },
                        onDone = { navigator.resetTo(Route.Home) },
                    )
                }
            }
        }
    }

    if (showNewSession) {
        NewSessionSheet(
            preselectMachineId = preselectMachine,
            onDismiss = { showNewSession = false },
            onStarted = { machineId, sessionId ->
                showNewSession = false
                haptics.play(HapticSignature.Spark)
                navigator.push(Route.Session(machineId, sessionId))
            },
            preselectCwd = preselectCwd,
        )
    }
}
