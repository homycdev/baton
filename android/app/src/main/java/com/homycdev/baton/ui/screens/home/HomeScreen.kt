package com.homycdev.baton.ui.screens.home

import android.content.ClipData
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.ApprovalCard
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Home ("Sessions" tab): the triage view of every agent on every paired computer
 * (docs/DESIGN.md §8, docs/research/ux-landscape.md §2.6 and §4.2).
 *
 * - "Needs you": swipeable approval cards, then sessions waiting without a phone-answerable
 *   approval, then unread failed and finished turns.
 * - One section per computer (online first) with grouped session cards; history older than
 *   24 h sits behind "Show older".
 * - Pull to refresh reconnects every computer; the FAB starts a new session.
 *
 * [onOpenMachines] (optional) opens the Computers tab from a computer's overflow menu.
 */
@Composable
fun HomeScreen(
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    onNewSession: (preselectMachineId: String?) -> Unit,
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenMachines: (() -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val machines by repo.machines.collectAsStateWithLifecycle()
    val sessions by repo.sessions.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val now = rememberScreenClock()

    var filter by rememberSaveable { mutableStateOf(HomeFilter.All) }
    var expandedOlder by rememberSaveable { mutableStateOf(listOf<String>()) }
    var renameKey by rememberSaveable { mutableStateOf<String?>(null) }

    val model = remember(machines, sessions, approvals, now) { buildHomeModel(machines, sessions, approvals, now) }
    val view = remember(model, filter) { model.filtered(filter) }
    val subtitle = homeSubtitle(model)

    val snackbar = remember { SnackbarHostState() }
    val responder = rememberApprovalResponder(snackbar)
    val uiScope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current

    LaunchedEffect(approvals) { responder.retain(approvals.mapTo(HashSet()) { it.key }) }

    // "Answered on <machine>" when an approval on screen was resolved at the computer.
    val seenApprovals = remember { LinkedHashMap<String, String>() }
    SideEffect {
        view.approvals.forEach { seenApprovals[it.key] = it.machineName }
        while (seenApprovals.size > 64) seenApprovals.remove(seenApprovals.keys.first())
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentResponder by rememberUpdatedState(responder)
    LaunchedEffect(repo, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            repo.events.collect { event ->
                if (event !is RepoEvent.ApprovalResolved) return@collect
                val key = "${event.machineId}/${event.approvalId}"
                val machineName = seenApprovals[key] ?: return@collect
                if (currentResponder.isInFlight(key)) return@collect
                val text = when (event.resolvedBy) {
                    "local" -> "Answered on $machineName"
                    "timeout" -> "Request timed out on $machineName"
                    else -> return@collect
                }
                seenApprovals.remove(key)
                launch { snackbar.showSnackbar(text, withDismissAction = true) }
            }
        }
    }

    // Collapsing large title; the FAB shrinks to its icon while scrolling down.
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val listState = rememberLazyListState()
    var fabExpanded by rememberSaveable { mutableStateOf(true) }
    val fabConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -2f) fabExpanded = false else if (available.y > 2f) fabExpanded = true
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 24 }
            .collect { atTop -> if (atTop) fabExpanded = true }
    }

    // Pull to refresh = reconnect every computer.
    var refreshing by remember { mutableStateOf(false) }
    val pullState = rememberPullToRefreshState()
    LaunchedEffect(pullState) {
        snapshotFlow { pullState.distanceFraction >= 1f }
            .distinctUntilChanged()
            .drop(1)
            .collect { past -> if (past && !refreshing) haptics.play(HapticSignature.Detent) }
    }
    val refresh: () -> Unit = {
        if (!refreshing) {
            refreshing = true
            repo.reconnectAll()
            uiScope.launch {
                delay(600)
                withTimeoutOrNull(8_000) {
                    repo.machines.first { list -> list.none { it.link == LinkState.Connecting } }
                }
                refreshing = false
            }
        }
    }

    val onSessionAction: (SessionEntry, SessionQuickAction) -> Unit = { e, action ->
        val s = e.session
        val name = sessionDisplayTitle(s)
        when (action) {
            SessionQuickAction.Open -> onOpenSession(e.machineId, s.id)
            SessionQuickAction.Interrupt -> launchRequest(
                uiScope = uiScope,
                snackbar = snackbar,
                machineName = e.machineName,
                request = { repo.interrupt(e.machineId, s.id) },
                success = { "Interrupted “$name”" },
            )
            SessionQuickAction.TakeOver -> launchRequest(
                uiScope = uiScope,
                snackbar = snackbar,
                machineName = e.machineName,
                request = { repo.takeover(e.machineId, s.id) },
                success = { "“$name” now runs in Baton" },
                actionLabel = "Open",
                onAction = { taken -> onOpenSession(e.machineId, taken.id) },
            )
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

    val itemFadeIn = remember(motion) { motion.defaultEffectsSpec<Float>() }
    val itemPlacement = remember(motion) { motion.defaultSpatialSpec<IntOffset>() }
    val itemFadeOut = remember(motion) { motion.fastEffectsSpec<Float>() }
    val onlineMachines = machines.filter { it.online }

    Scaffold(
        modifier = modifier,
        topBar = { HomeTopBar(subtitle, scrollBehavior, onOpenSettings) },
        floatingActionButton = {
            AnimatedVisibility(
                visible = onlineMachines.isNotEmpty(),
                enter = scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                exit = scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                label = "homeFab",
            ) {
                SmallExtendedFloatingActionButton(
                    text = { Text("New session") },
                    icon = { Icon(Icons.Rounded.Add, contentDescription = if (fabExpanded) null else "New session") },
                    onClick = {
                        haptics.play(HapticSignature.Press)
                        onNewSession(onlineMachines.singleOrNull()?.id)
                    },
                    expanded = fabExpanded,
                    containerColor = scheme.primaryContainer,
                    contentColor = scheme.onPrimaryContainer,
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = scheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
    ) { padding ->
        if (machines.isEmpty()) {
            NoComputersState(
                onPair = onPair,
                onExploreDemo = {
                    haptics.play(HapticSignature.Press)
                    uiScope.launch { container.settings.update { it.copy(demoMode = true) } }
                },
                modifier = Modifier.padding(padding),
            )
        } else {
            KeyboardAwareBox(
                Modifier
                    .padding(padding)
                    .fillMaxSize(),
            ) {
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = refresh,
                    state = pullState,
                    modifier = Modifier.fillMaxSize(),
                    indicator = {
                        PullToRefreshDefaults.LoadingIndicator(
                            state = pullState,
                            isRefreshing = refreshing,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    },
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollBehavior.nestedScrollConnection)
                            .nestedScroll(fabConnection),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 112.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        item(key = "filters", contentType = "filters") {
                            FilterRow(
                                selected = filter,
                                needsYou = model.needsYou,
                                working = model.working,
                                onSelect = {
                                    haptics.play(HapticSignature.Tick)
                                    filter = it
                                },
                            )
                        }

                        val nothingOnline = model.onlineMachines == 0 && model.connectingMachines == 0
                        // An unpaired computer gets its own "Pair again" note in its section instead.
                        val anyUnpaired = machines.any { it.link == LinkState.Unauthorized }
                        if (nothingOnline && sessions.isEmpty() && !anyUnpaired) {
                            item(key = "offline:all", contentType = "state") {
                                AllOfflineState(
                                    singleName = machines.singleOrNull()?.displayName,
                                    onRetry = refresh,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            return@LazyColumn
                        }
                        if (nothingOnline) {
                            item(key = "offline:banner", contentType = "banner") {
                                OfflineBanner(
                                    text = if (machines.size == 1) "Can't reach ${machines[0].displayName} · showing the last known state"
                                    else "Can't reach your computers · showing the last known state",
                                    onRetry = refresh,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                        }

                        // ------------------------------------------------------------ Needs you
                        if (view.hasNeedsYou) {
                            item(key = "h:needs", contentType = "header") {
                                SectionHeader(
                                    title = "Needs you",
                                    count = view.needsYou,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            items(view.approvals, key = { "a:" + it.key }, contentType = { "approval" }) { entry ->
                                ApprovalCard(
                                    entry = entry,
                                    onDecision = { decision, message, answers -> responder.respond(entry, decision, message, answers) },
                                    modifier = Modifier
                                        .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                        .padding(bottom = 8.dp),
                                    swipeable = true,
                                    onOpen = { onOpenSession(entry.machineId, entry.approval.sessionId) },
                                    inFlight = responder.isInFlight(entry.key),
                                )
                            }
                            val attention = view.waiting + view.unread
                            itemsIndexed(attention, key = { _, e -> "s:" + e.key }, contentType = { _, _ -> "session" }) { i, e ->
                                SessionCard(
                                    entry = e,
                                    now = now,
                                    shape = groupedItemShape(i, attention.size),
                                    onOpen = { onOpenSession(e.machineId, e.session.id) },
                                    onAction = { onSessionAction(e, it) },
                                    emphasis = triageOf(e, emptyList()),
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                        } else if (filter == HomeFilter.NeedsYou) {
                            item(key = "empty:caughtup", contentType = "state") {
                                CaughtUpState(Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut))
                            }
                        }

                        // ------------------------------------------------------------ Computers
                        view.sections.forEach { section ->
                            val m = section.machine
                            item(key = "m:" + m.id, contentType = "machine") {
                                MachineHeader(
                                    section = section,
                                    now = now,
                                    onNewSession = { onNewSession(m.id) },
                                    onReconnect = refresh,
                                    onOpenMachines = onOpenMachines,
                                    onPair = onPair,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            val hasCached = section.recent.isNotEmpty() || section.older.isNotEmpty()
                            if (!m.online && m.link != LinkState.Connecting && (hasCached || m.link == LinkState.Unauthorized)) {
                                item(key = "note:" + m.id, contentType = "note") {
                                    MachineNote(
                                        machine = m,
                                        onRetry = refresh,
                                        onPair = onPair,
                                        modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                    )
                                }
                            }
                            val showOlder = m.id in expandedOlder
                            val visible = if (showOlder) section.recent + section.older else section.recent
                            itemsIndexed(visible, key = { _, e -> "s:" + e.key }, contentType = { _, _ -> "session" }) { i, e ->
                                SessionCard(
                                    entry = e,
                                    now = now,
                                    shape = groupedItemShape(i, visible.size),
                                    onOpen = { onOpenSession(e.machineId, e.session.id) },
                                    onAction = { onSessionAction(e, it) },
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            if (section.older.isNotEmpty()) {
                                item(key = "older:" + m.id, contentType = "older") {
                                    ShowOlderRow(
                                        expanded = showOlder,
                                        count = section.older.size,
                                        onToggle = {
                                            haptics.play(HapticSignature.Tick)
                                            expandedOlder = if (showOlder) expandedOlder - m.id else expandedOlder + m.id
                                        },
                                        modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                    )
                                }
                            }
                            if (filter == HomeFilter.All && section.total == 0 && m.link != LinkState.Unauthorized) {
                                item(key = "empty:" + m.id, contentType = "machineEmpty") {
                                    MachineEmptyRow(
                                        machine = m,
                                        onNewSession = { onNewSession(m.id) },
                                        modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                    )
                                }
                            }
                        }

                        if (filter != HomeFilter.All && filter != HomeFilter.NeedsYou && view.sections.isEmpty() && !view.hasNeedsYou) {
                            item(key = "empty:filter", contentType = "state") {
                                FilterEmptyState(
                                    filter = filter,
                                    onShowAll = {
                                        haptics.play(HapticSignature.Tick)
                                        filter = HomeFilter.All
                                    },
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                        }
                    }
                }
            }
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
}

@Composable
private fun HomeTopBar(subtitle: String, scrollBehavior: TopAppBarScrollBehavior, onOpenSettings: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    LargeFlexibleTopAppBar(
        title = { Text("Baton") },
        subtitle = {
            AnimatedContent(
                targetState = subtitle,
                transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
                label = "homeSubtitle",
            ) { text ->
                Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        actions = {
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "Settings")
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = scheme.surface,
            scrolledContainerColor = scheme.surfaceContainer,
        ),
        scrollBehavior = scrollBehavior,
    )
}

/** Single-select filter chips; the row scrolls edge to edge past the list's side padding. */
@Composable
private fun FilterRow(
    selected: HomeFilter,
    needsYou: Int,
    working: Int,
    onSelect: (HomeFilter) -> Unit,
) {
    val bleed = 16.dp
    Row(
        Modifier
            .layout { measurable, constraints ->
                val extra = bleed.roundToPx() * 2
                val width = constraints.maxWidth + extra
                val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
            }
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = bleed, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HomeFilter.entries.forEach { f ->
            val on = f == selected
            val count = when (f) {
                HomeFilter.NeedsYou -> needsYou
                HomeFilter.Working -> working
                else -> 0
            }
            FilterChip(
                selected = on,
                onClick = { if (!on) onSelect(f) },
                label = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(f.label, maxLines = 1)
                        if (count > 0) {
                            Spacer(Modifier.width(6.dp))
                            CountBubble(count)
                        }
                    }
                },
                leadingIcon = when (f) {
                    HomeFilter.Claude -> {
                        { ChipAvatar(Agent.Claude) }
                    }
                    HomeFilter.Codex -> {
                        { ChipAvatar(Agent.Codex) }
                    }
                    else -> if (on) {
                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
                    } else {
                        null
                    }
                },
            )
        }
    }
}

/** The chip's label already names the agent, so the avatar is decorative here. */
@Composable
private fun ChipAvatar(agent: Agent) {
    Box(Modifier.clearAndSetSemantics { }) { AgentAvatar(agent, size = 18.dp) }
}

@Composable
private fun ShowOlderRow(expanded: Boolean, count: Int, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(top = 2.dp)) {
        TextButton(onClick = onToggle) {
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.History,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(if (expanded) "Hide older" else "Show older ($count)")
        }
    }
}

@Composable
private fun OfflineBanner(text: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .clip(MaterialTheme.shapes.large)
            .background(scheme.surfaceContainerHigh)
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CloudOff, contentDescription = null, modifier = Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}
