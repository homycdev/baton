package com.homycdev.baton.ui.screens.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.ApprovalCard
import com.homycdev.baton.ui.screens.computer.BooleanMapSaver
import com.homycdev.baton.ui.screens.computer.rememberComputerRenamer
import com.homycdev.baton.ui.screens.fanout.FanOutBoard
import com.homycdev.baton.ui.screens.fanout.buildFanOutBoards
import com.homycdev.baton.ui.screens.fanout.homeFanOuts
import com.homycdev.baton.ui.screens.fanout.rememberFanOutStore
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Home ("Sessions" tab): triage first, then one card per computer
 * (docs/DESIGN.md §8, docs/research/ux-landscape.md §2.6 and §4.2).
 *
 * - "Needs you": swipeable approval cards, then sessions waiting without a phone-answerable
 *   approval, then unread failed and finished turns, each naming "Computer › project".
 * - "Computers": a card per computer (online first) with live counts. Its "Recent chats" dropdown
 *   lists the latest chats; the card opens the computer's own screen with every chat by project.
 * - "Fan-outs": a compact card per running fan-out (one task on several agents) with a dot per
 *   run; once every run finished it moves to "Needs you" until the user keeps one.
 * - Pull to refresh reconnects every computer; the FAB starts a new session.
 *
 * [onOpenMachine] opens a computer's screen and [onOpenMachineSettings] its settings; without
 * them the cards fall back to [onOpenMachines] (the Computers tab). [onOpenFanOut] opens a
 * fan-out; without it fan-out cards open their first run.
 */
@Composable
fun HomeScreen(
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    onNewSession: (preselectMachineId: String?) -> Unit,
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenMachines: (() -> Unit)? = null,
    onOpenMachine: ((machineId: String) -> Unit)? = null,
    onOpenMachineSettings: ((machineId: String) -> Unit)? = null,
    onOpenFanOut: ((groupId: String) -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val machines by repo.machines.collectAsStateWithLifecycle()
    val sessions by repo.sessions.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val fanOutStore = rememberFanOutStore()
    val fanOutMemory by fanOutStore.memory.collectAsStateWithLifecycle()
    val now = rememberScreenClock()

    val fanOuts = remember(sessions, approvals, fanOutMemory, now) {
        val memory = fanOutMemory
        homeFanOuts(
            boards = buildFanOutBoards(sessions, approvals, memory?.launches.orEmpty(), memory?.choices.orEmpty()),
            now = now,
            choicesKnown = memory != null,
        )
    }
    val model = remember(machines, sessions, approvals, now, fanOuts) {
        buildHomeModel(
            machines = machines,
            sessions = sessions,
            approvals = approvals,
            now = now,
            fanOutsAwaiting = fanOuts.awaiting.size,
            fanOutSessionKeys = fanOuts.representedSessionKeys,
        )
    }
    val subtitle = homeSubtitle(model)
    // Which computer cards the user opened or closed (machine id → open); others follow their default.
    var expandChoices by rememberSaveable(stateSaver = BooleanMapSaver) { mutableStateOf(emptyMap<String, Boolean>()) }
    // "Show all" in Needs you / New results (otherwise each shows its first few).
    var showAllNeeds by rememberSaveable { mutableStateOf(false) }
    var showAllResults by rememberSaveable { mutableStateOf(false) }
    // Bumped by pull to refresh: the recent-chats dropdowns take their live order again.
    var orderGeneration by rememberSaveable { mutableIntStateOf(0) }

    val snackbar = remember { SnackbarHostState() }
    val responder = rememberApprovalResponder(snackbar)
    val uiScope = rememberCoroutineScope()
    val renamer = rememberComputerRenamer(snackbar)
    val onSessionAction = rememberSessionQuickActions(sessions, snackbar, onOpenSession, onOpenFanOut)
    val openComputer: (String) -> Unit = { id ->
        haptics.play(HapticSignature.Tick)
        if (onOpenMachine != null) onOpenMachine(id) else onOpenMachines?.invoke()
    }
    val openComputerSettings: (String) -> Unit = { id ->
        if (onOpenMachineSettings != null) onOpenMachineSettings(id) else openComputer(id)
    }
    val openFanOut: (FanOutBoard) -> Unit = { board ->
        haptics.play(HapticSignature.Tick)
        if (onOpenFanOut != null) {
            onOpenFanOut(board.groupId)
        } else {
            board.started.firstOrNull()?.let { onOpenSession(it.machineId, it.entry.session.id) }
        }
    }
    val dismissFanOut: (FanOutBoard) -> Unit = { board ->
        fanOutStore.dismiss(board.groupId)
        uiScope.launch {
            val result = snackbar.showSnackbar("Taken off Home", actionLabel = "Undo", withDismissAction = true)
            if (result == SnackbarResult.ActionPerformed) fanOutStore.reopen(board.groupId)
        }
    }

    LaunchedEffect(approvals) { responder.retain(approvals.mapTo(HashSet()) { it.key }) }

    // "Answered on <machine>" when an approval on screen was resolved at the computer.
    val seenApprovals = remember { LinkedHashMap<String, String>() }
    SideEffect {
        model.approvals.forEach { seenApprovals[it.key] = it.machineName }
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
            orderGeneration++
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
    val reconnect: () -> Unit = {
        haptics.play(HapticSignature.Tick)
        repo.reconnectAll()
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
                    // The expanded label is hidden from TalkBack by the FAB itself: the icon carries the name.
                    icon = { Icon(Icons.Rounded.Add, contentDescription = "New session") },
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
                        val nothingOnline = model.onlineMachines == 0 && model.connectingMachines == 0
                        // An unpaired computer says so on its own card.
                        val anyUnpaired = machines.any { it.link == LinkState.Unauthorized }
                        if (nothingOnline && sessions.isEmpty() && !anyUnpaired) {
                            item(key = "offline:all", contentType = "state") {
                                AllOfflineState(
                                    singleName = machines.singleOrNull()?.displayName,
                                    onRetry = refresh,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                        } else if (nothingOnline) {
                            item(key = "offline:banner", contentType = "banner") {
                                OfflineBanner(
                                    text = if (machines.size == 1) "Can't reach ${machines[0].displayName} · showing the last known state"
                                    else "Can't reach your computers · showing the last known state",
                                    onRetry = refresh,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                        }

                        // ---------------------------------------------------------------- Needs you
                        // Requests and sessions waiting elsewhere: the most urgent as full cards, the rest as rows,
                        // capped, so the computers and their recent chats stay within reach.
                        if (model.hasNeedsYou) {
                            item(key = "h:needs", contentType = "header") {
                                SectionHeader(
                                    title = "Needs you",
                                    count = model.needsYou,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            val (needs, needsHidden) = needsYouItems(model, showAll = showAllNeeds)
                            val grouped = needs.filterNot { it is NeedsItem.Request && it.full }
                            val needsToggle = needsHidden > 0 || (showAllNeeds && model.needsYou > HomeSectionPreview)
                            val groupSize = grouped.size + if (needsToggle) 1 else 0
                            for (needsItem in needs) {
                                when (needsItem) {
                                    is NeedsItem.Request -> if (needsItem.full) {
                                        val entry = needsItem.entry
                                        item(key = needsItem.key, contentType = "approval") {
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
                                    } else {
                                        val entry = needsItem.entry
                                        val index = grouped.indexOf(needsItem)
                                        item(key = needsItem.key, contentType = "requestRow") {
                                            RequestRow(
                                                entry = entry,
                                                now = now,
                                                shape = groupedItemShape(index, groupSize),
                                                onClick = { onOpenSession(entry.machineId, entry.approval.sessionId) },
                                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                            )
                                        }
                                    }
                                    is NeedsItem.Waiting -> {
                                        val e = needsItem.entry
                                        val index = grouped.indexOf(needsItem)
                                        item(key = needsItem.key, contentType = "session") {
                                            SessionCard(
                                                entry = e,
                                                now = now,
                                                shape = groupedItemShape(index, groupSize),
                                                onOpen = { onOpenSession(e.machineId, e.session.id) },
                                                onAction = { onSessionAction(e, it) },
                                                emphasis = triageOf(e, emptyList()),
                                                context = CardContext.Triage,
                                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                            )
                                        }
                                    }
                                }
                            }
                            if (needsToggle) {
                                item(key = "more:needs", contentType = "more") {
                                    ShowAllRow(
                                        hidden = needsHidden,
                                        shape = groupedItemShape(groupSize - 1, groupSize),
                                        onClick = {
                                            haptics.play(HapticSignature.Tick)
                                            showAllNeeds = !showAllNeeds
                                        },
                                        modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                    )
                                }
                            }
                        }

                        // ---------------------------------------------------------------- New results
                        // Turns that finished or failed since you last looked, and fan-outs to keep a run of:
                        // something to read, nothing to answer.
                        val results: List<Any> = fanOuts.awaiting + model.unread
                        if (results.isNotEmpty()) {
                            item(key = "h:new", contentType = "header") {
                                SectionHeader(
                                    title = "New results",
                                    count = results.size,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            val (shownResults, resultsHidden) = sectionPreview(results, showAll = showAllResults)
                            val resultsToggle = resultsHidden > 0 || (showAllResults && results.size > HomeSectionPreview)
                            val sessionsShown = shownResults.filterIsInstance<SessionEntry>()
                            val resultsGroup = sessionsShown.size + if (resultsToggle) 1 else 0
                            for (result in shownResults) {
                                when (result) {
                                    is FanOutBoard -> item(key = "f:" + result.groupId, contentType = "fanout") {
                                        FanOutCard(
                                            board = result,
                                            awaiting = true,
                                            now = now,
                                            shape = FanOutCardShape,
                                            onOpen = { openFanOut(result) },
                                            onDismiss = { dismissFanOut(result) },
                                            modifier = Modifier
                                                .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                                .padding(bottom = 8.dp),
                                        )
                                    }
                                    is SessionEntry -> {
                                        val index = sessionsShown.indexOf(result)
                                        item(key = "n:" + result.key, contentType = "session") {
                                            SessionCard(
                                                entry = result,
                                                now = now,
                                                shape = groupedItemShape(index, resultsGroup),
                                                onOpen = { onOpenSession(result.machineId, result.session.id) },
                                                onAction = { onSessionAction(result, it) },
                                                emphasis = triageOf(result, emptyList()),
                                                context = CardContext.Triage,
                                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                            )
                                        }
                                    }
                                }
                            }
                            if (resultsToggle) {
                                item(key = "more:new", contentType = "more") {
                                    ShowAllRow(
                                        hidden = resultsHidden,
                                        shape = groupedItemShape(resultsGroup - 1, resultsGroup),
                                        onClick = {
                                            haptics.play(HapticSignature.Tick)
                                            showAllResults = !showAllResults
                                        },
                                        modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                    )
                                }
                            }
                        }

                        // ---------------------------------------------------------------- Fan-outs
                        if (fanOuts.running.isNotEmpty()) {
                            item(key = "h:fanouts", contentType = "header") {
                                SectionHeader(
                                    title = "Fan-outs",
                                    count = fanOuts.running.size,
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            itemsIndexed(fanOuts.running, key = { _, b -> "f:" + b.groupId }, contentType = { _, _ -> "fanout" }) { i, board ->
                                FanOutCard(
                                    board = board,
                                    awaiting = false,
                                    now = now,
                                    shape = groupedItemShape(i, fanOuts.running.size),
                                    onOpen = { openFanOut(board) },
                                    onDismiss = { dismissFanOut(board) },
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                        }

                        // ---------------------------------------------------------------- Computers
                        item(key = "h:computers", contentType = "header") {
                            SectionHeader(
                                title = if (model.computers.size == 1) "Computer" else "Computers",
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                            )
                        }
                        items(model.computers, key = { "c:" + it.id }, contentType = { "computer" }) { summary ->
                            val id = summary.id
                            val expanded = expandChoices[id] ?: summary.defaultExpanded
                            ComputerCard(
                                summary = summary,
                                expanded = expanded,
                                now = now,
                                orderGeneration = orderGeneration,
                                onToggle = {
                                    haptics.play(HapticSignature.Tick)
                                    expandChoices = expandChoices + (id to !expanded)
                                },
                                onOpen = { openComputer(id) },
                                onOpenSession = { e -> onOpenSession(e.machineId, e.session.id) },
                                onSessionAction = onSessionAction,
                                onRename = { renamer.open(id) },
                                onNewSession = {
                                    haptics.play(HapticSignature.Press)
                                    onNewSession(id)
                                },
                                onReconnect = reconnect,
                                onPair = onPair,
                                onOpenSettings = { openComputerSettings(id) },
                                modifier = Modifier
                                    .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                    .padding(bottom = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** "Show all · N more" under a capped Home section, "Show fewer" once it shows everything. */
@Composable
private fun ShowAllRow(hidden: Int, shape: Shape, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(showAllLabel(hidden), style = MaterialTheme.typography.labelLarge, color = scheme.primary, modifier = Modifier.weight(1f))
        Icon(
            if (hidden > 0) Icons.Rounded.ExpandMore else Icons.Rounded.ExpandLess,
            contentDescription = null,
            tint = scheme.primary,
        )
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

@Composable
internal fun OfflineBanner(text: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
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
