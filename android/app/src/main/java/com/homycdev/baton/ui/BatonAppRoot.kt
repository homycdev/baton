package com.homycdev.baton.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.SpaceDashboard
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.settings.AppSettings
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.system.StatusSummary
import com.homycdev.baton.ui.nav.NavDirection
import com.homycdev.baton.ui.nav.Navigator
import com.homycdev.baton.ui.nav.Route
import com.homycdev.baton.ui.nav.isTab
import com.homycdev.baton.ui.nav.navDirection
import com.homycdev.baton.ui.screens.computer.ComputerScreen
import com.homycdev.baton.ui.screens.computer.ComputerSettingsScreen
import com.homycdev.baton.ui.screens.fanout.FanOutScreen
import com.homycdev.baton.ui.screens.fanout.FanOutStore
import com.homycdev.baton.ui.screens.home.HomeScreen
import com.homycdev.baton.ui.screens.inbox.InboxScreen
import com.homycdev.baton.ui.screens.lab.HapticsLabScreen
import com.homycdev.baton.ui.screens.machines.MachinesScreen
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.screens.newsession.NewSessionPrefsStore
import com.homycdev.baton.ui.screens.newsession.NewSessionSheet
import com.homycdev.baton.ui.screens.offline.PhoneOfflineHost
import com.homycdev.baton.ui.screens.onboarding.OnboardingScreen
import com.homycdev.baton.ui.screens.pair.PairScreen
import com.homycdev.baton.ui.screens.session.SessionScreen
import com.homycdev.baton.ui.screens.settings.SettingsScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private data class Tab(val route: Route, val label: String, val icon: ImageVector)

/** Length of the back transition a predictive back gesture scrubs (the rest plays after the finger lifts). */
private const val PredictiveBackMs = 360

private val Tabs = listOf(
    Tab(Route.Home, "Sessions", Icons.Rounded.SpaceDashboard),
    Tab(Route.Inbox, "Inbox", Icons.Rounded.Inbox),
    Tab(Route.Machines, "Computers", Icons.Rounded.Devices),
)

/** Where the app starts: onboarding until it was finished (or the demo explored), Home after that. */
internal fun firstRoute(settings: AppSettings): Route =
    if (settings.onboardingDone || settings.demoMode) Route.Home else Route.Onboarding

/**
 * App root: back stack, bottom navigation, the new-session sheet, deep links and the foreground
 * haptic reactions to live events (docs/DESIGN.md §6).
 *
 * Screens change with shared-axis X motion built from the theme's [MotionScheme] springs; a predictive back
 * gesture scrubs the same transition, so the screen below shows while the finger moves (docs/DESIGN.md §5).
 */
@Composable
fun BatonAppRoot(pendingRoutes: Flow<Route>, modifier: Modifier = Modifier) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val settings by container.settings.settings.collectAsStateWithLifecycle()
    // The Sessions badge counts what "need you" means everywhere (Home, the shade, the tile): every pending request
    // plus every session waiting for an answer the phone can't give.
    val needsYou by remember(repo) {
        combine(repo.machines, repo.sessions, repo.approvals) { m, s, a -> StatusSummary.snapshot(m, s, a).needsYou }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = 0)
    val inbox by repo.inbox.collectAsStateWithLifecycle()
    val motion = MaterialTheme.motionScheme
    val reducedMotion = rememberReducedMotion()

    // Composed once the settings are read (MainActivity waits for AppSettingsStore.ready), so this is the real choice.
    val navigator = rememberSaveable(saver = Navigator.Saver) { Navigator(listOf(firstRoute(settings))) }
    val stateHolder = rememberSaveableStateHolder()
    var showNewSession by rememberSaveable { mutableStateOf(false) }
    var preselectMachine by rememberSaveable { mutableStateOf<String?>(null) }
    var preselectCwd by rememberSaveable { mutableStateOf<String?>(null) }

    // Read the remembered new-session choices and fan-out records early (off the main thread), so the sheet and
    // Home open with them.
    LaunchedEffect(context) {
        NewSessionPrefsStore.get(context)
        FanOutStore.get(context)
    }

    // Deep links / notification taps.
    LaunchedEffect(navigator) {
        pendingRoutes.collect { route ->
            when {
                route.isTab -> navigator.selectTab(route)
                navigator.current == Route.Onboarding &&
                    (route is Route.Session || route is Route.Machine || route is Route.MachineSettings || route is Route.FanOut) -> {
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

    // ------------------------------------------------------------------------------ predictive back
    // While a back gesture runs, [backPreview] is the screen below and [backProgress] scrubs the transition to it.
    // [gestureBack] stays on until that transition settled (after the finger lifted), for its look.
    var backPreview by remember { mutableStateOf<Route?>(null) }
    var backProgress by remember { mutableFloatStateOf(0f) }
    var gestureBack by remember { mutableStateOf(false) }
    PredictiveBackHandler(enabled = navigator.canPop) { events ->
        val below = navigator.peekBack()
        backProgress = 0f
        try {
            events.collect { event ->
                if (below != null) {
                    gestureBack = true
                    backPreview = below
                    backProgress = event.progress
                }
            }
            backPreview = null
            navigator.pop()
        } catch (e: CancellationException) {
            backPreview = null
        }
    }

    val target = navigator.current
    val transitionState = remember { SeekableTransitionState(target) }
    val transition = rememberTransition(transitionState, label = "nav")
    val preview = backPreview
    if (preview != null) {
        LaunchedEffect(preview, backProgress) {
            transitionState.seekTo(backProgress.coerceIn(0f, 1f), preview)
        }
    } else {
        LaunchedEffect(target) {
            if (transitionState.currentState != target) {
                transitionState.animateTo(target)
                gestureBack = false
            } else if (transitionState.targetState != target || transitionState.fraction > 0f) {
                // A cancelled back gesture: run the scrubbed part backwards, then settle on this screen.
                val totalMs = transition.totalDurationNanos / 1_000_000
                val durationMs = (transitionState.fraction * totalMs).toInt().coerceAtLeast(0)
                animate(transitionState.fraction, 0f, animationSpec = tween(durationMs)) { value, _ ->
                    this@LaunchedEffect.launch {
                        if (value > 0f) transitionState.seekTo(value)
                        if (value == 0f) {
                            transitionState.snapTo(target)
                            gestureBack = false
                        }
                    }
                }
            }
        }
    }

    val unreadInbox = inbox.count { !it.read }

    // Says so when the phone itself is offline, instead of every screen blaming the computers.
    PhoneOfflineHost(modifier = modifier) {
        Scaffold(
            modifier = Modifier,
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                AnimatedVisibility(
                    visible = navigator.current.isTab,
                    enter = slideInVertically(motion.defaultSpatialSpec()) { it } + fadeIn(motion.defaultEffectsSpec()),
                    exit = slideOutVertically(motion.fastSpatialSpec()) { it } + fadeOut(motion.fastEffectsSpec()),
                ) {
                    ShortNavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                        Tabs.forEach { tab ->
                            val badge = when (tab.route) {
                                Route.Home -> needsYou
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
            transition.AnimatedContent(
                contentKey = { it.key },
                transitionSpec = {
                    navTransform(
                        direction = navDirection(navigator.backStack, initialState, targetState),
                        motion = motion,
                        reducedMotion = reducedMotion,
                        predictive = gestureBack,
                    )
                },
            ) { route ->
                // While a back gesture previews the screen below, the top screen rounds its corners like a card.
                val corner by this.transition.animateDp(label = "backCorner") { state ->
                    if (state == EnterExitState.PostExit && gestureBack && !reducedMotion) 28.dp else 0.dp
                }
                Box(
                    Modifier.graphicsLayer {
                        if (corner > 0.dp) {
                            shape = RoundedCornerShape(corner)
                            clip = true
                        }
                    },
                ) {
                    stateHolder.SaveableStateProvider(route.key) {
                        val tabModifier = Modifier.padding(bottom = inner.calculateBottomPadding())
                        val openSession: (String, String) -> Unit = { m, s -> navigator.push(Route.Session(m, s)) }
                        val openMachine: (String) -> Unit = { m -> navigator.push(Route.Machine(m)) }
                        val openMachineSettings: (String) -> Unit = { m -> navigator.push(Route.MachineSettings(m)) }
                        val openFanOut: (String) -> Unit = { g -> navigator.push(Route.FanOut(g)) }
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
                                onOpenFanOut = openFanOut,
                            )
                            Route.Inbox -> InboxScreen(
                                onOpenSession = openSession,
                                modifier = tabModifier,
                                onOpenMachine = openMachine,
                                onReviewApprovals = { navigator.selectTab(Route.Home) },
                            )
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
                                onOpenFanOut = openFanOut,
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
                                onOpenFanOut = openFanOut,
                            )
                            is Route.FanOut -> FanOutScreen(
                                groupId = route.groupId,
                                onBack = { navigator.pop() },
                                onOpenSession = openSession,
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
                                onStartSession = { m ->
                                    if (navigator.backStack.any { it == Route.Onboarding }) navigator.resetTo(Route.Home)
                                    else navigator.pop()
                                    newSession(m, null)
                                },
                            )
                            Route.Onboarding -> OnboardingScreen(
                                onPair = { navigator.push(Route.Pair()) },
                                onDone = { navigator.resetTo(Route.Home) },
                            )
                        }
                    }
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
            onStartedFanOut = { groupId ->
                showNewSession = false
                haptics.play(HapticSignature.Spark)
                navigator.push(Route.FanOut(groupId))
            },
        )
    }
}

/**
 * Shared-axis X on the theme's springs: a new screen slides in from the end while the old one drifts back; going
 * back, the top screen slides away and shrinks a little above the one below. Tabs cross-fade. With "Remove
 * animations" on, screens only cross-fade.
 *
 * A predictive back gesture ([predictive]) scrubs the back transition with the finger, so it uses timings that
 * follow the finger evenly: the top screen shrinks and shifts as a card and only fades near the end.
 */
private fun AnimatedContentTransitionScope<Route>.navTransform(
    direction: NavDirection,
    motion: MotionScheme,
    reducedMotion: Boolean,
    predictive: Boolean = false,
): ContentTransform {
    if (reducedMotion) return fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
    if (predictive && direction == NavDirection.Back) {
        val total = PredictiveBackMs
        return ContentTransform(
            targetContentEnter = slideInHorizontally(tween(total, easing = LinearEasing)) { -it / 10 } +
                fadeIn(tween(total, easing = LinearEasing), initialAlpha = 0.5f),
            initialContentExit = slideOutHorizontally(tween(total, easing = LinearEasing)) { it / 5 } +
                scaleOut(tween(total, easing = LinearEasing), targetScale = 0.88f) +
                fadeOut(tween(total / 3, delayMillis = total * 2 / 3, easing = LinearEasing)),
            targetContentZIndex = -1f,
        )
    }
    val spatial = motion.defaultSpatialSpec<IntOffset>()
    return when (direction) {
        NavDirection.Switch -> fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
        NavDirection.Forward ->
            (slideInHorizontally(spatial) { it / 4 } + fadeIn(motion.defaultEffectsSpec())) togetherWith
                (slideOutHorizontally(spatial) { -it / 8 } + fadeOut(motion.fastEffectsSpec()))
        NavDirection.Back -> ContentTransform(
            targetContentEnter = slideInHorizontally(spatial) { -it / 8 } + fadeIn(motion.defaultEffectsSpec()),
            initialContentExit = slideOutHorizontally(spatial) { it / 3 } +
                scaleOut(motion.defaultSpatialSpec(), targetScale = 0.9f) +
                fadeOut(motion.defaultEffectsSpec()),
            // The screen that leaves stays on top while it slides away.
            targetContentZIndex = -1f,
        )
    }
}
