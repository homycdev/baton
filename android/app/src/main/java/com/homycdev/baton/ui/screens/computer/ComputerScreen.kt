package com.homycdev.baton.ui.screens.computer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallExtendedFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.screens.home.CardContext
import com.homycdev.baton.ui.screens.home.CountBubble
import com.homycdev.baton.ui.screens.home.EmptyMessage
import com.homycdev.baton.ui.screens.home.MenuItem
import com.homycdev.baton.ui.screens.home.SessionCard
import com.homycdev.baton.ui.screens.home.rememberScreenClock
import com.homycdev.baton.ui.screens.home.rememberSessionQuickActions
import com.homycdev.baton.ui.screens.home.sessionKey
import com.homycdev.baton.ui.screens.home.triageOf
import com.homycdev.baton.ui.screens.machines.identityChangedAdvice
import com.homycdev.baton.ui.screens.machines.isIdentityError
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Search and filter chips appear once a computer has this many chats. */
private const val FindThreshold = 6

/** Open/closed choices by key (computer cards, project sections); keys without a choice follow their default. */
internal val BooleanMapSaver: Saver<Map<String, Boolean>, Any> = listSaver(
    save = { choices -> choices.map { (key, open) -> (if (open) "+" else "-") + key } },
    restore = { saved -> saved.filter { it.isNotEmpty() }.associate { it.substring(1) to (it[0] == '+') } },
)

private val KeySetSaver: Saver<Set<String>, Any> = listSaver(
    save = { it.toList() },
    restore = { it.toSet() },
)

/**
 * One computer: every chat on it, grouped by project (the folder it runs in), newest activity
 * first. Search, filter chips, collapsible project sections with "Show older" and a "+" that starts
 * a session in that project. The title's pencil renames the computer; the gear opens its settings.
 * Fan-out runs offer "Compare fan-out runs" ([onOpenFanOut]) in their long-press menu.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComputerScreen(
    machineId: String,
    onBack: () -> Unit,
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    onNewSession: (machineId: String, cwd: String?) -> Unit,
    onOpenSettings: () -> Unit,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenFanOut: ((groupId: String) -> Unit)? = null,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val layoutDirection = LocalLayoutDirection.current
    val machines by repo.machines.collectAsStateWithLifecycle()
    val sessions by repo.sessions.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val now = rememberScreenClock()
    val machine = machines.firstOrNull { it.id == machineId }

    // Leave when the computer is forgotten while this screen is open. Right after a cold start the
    // computers may still be loading: only say "not found" when it stays missing.
    var seen by remember { mutableStateOf(false) }
    var missing by remember { mutableStateOf(false) }
    LaunchedEffect(machine == null) {
        if (machine != null) {
            seen = true
            missing = false
        } else if (seen) {
            onBack()
        } else {
            delay(1_500)
            missing = true
        }
    }

    val mine = remember(sessions, machineId) { sessions.filter { it.machineId == machineId } }
    val machineApprovals = remember(approvals, machineId) { approvals.filter { it.machineId == machineId } }
    val approvalKeys = remember(machineApprovals) { machineApprovals.mapTo(HashSet()) { it.sessionKey() } }

    var filter by rememberSaveable { mutableStateOf(ChatFilter.All) }
    var query by rememberSaveable { mutableStateOf("") }
    var sectionChoices by rememberSaveable(stateSaver = BooleanMapSaver) { mutableStateOf(emptyMap<String, Boolean>()) }
    var olderShown by rememberSaveable(stateSaver = KeySetSaver) { mutableStateOf(emptySet<String>()) }

    val counts = remember(mine, approvalKeys, query) { chatCounts(mine.filter { it.matchesQuery(query) }, approvalKeys) }
    val groups = remember(mine, approvalKeys, filter, query, now) { buildProjectGroups(mine, approvalKeys, filter, query, now) }
    val narrowed = filter != ChatFilter.All || query.isNotBlank()
    val canFind = mine.size >= FindThreshold || narrowed

    val snackbar = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()
    val renamer = rememberComputerRenamer(snackbar)
    val onSessionAction = rememberSessionQuickActions(mine, snackbar, onOpenSession, onOpenFanOut)
    val name = machine?.displayName ?: "Computer"
    val online = machine?.online == true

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
                    repo.machines.first { list -> list.none { it.id == machineId && it.link == LinkState.Connecting } }
                }
                refreshing = false
            }
        }
    }
    val reconnect: () -> Unit = {
        haptics.play(HapticSignature.Tick)
        refresh()
    }
    val newSession: (String?) -> Unit = { cwd ->
        haptics.play(HapticSignature.Press)
        onNewSession(machineId, cwd)
    }

    val itemFadeIn = remember(motion) { motion.defaultEffectsSpec<Float>() }
    val itemPlacement = remember(motion) { motion.defaultSpatialSpec<IntOffset>() }
    val itemFadeOut = remember(motion) { motion.fastEffectsSpec<Float>() }

    Scaffold(
        modifier = modifier,
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                subtitle = machine?.let { m ->
                    { Text(computerSubtitle(m, now), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (machine != null) {
                        IconButton(onClick = { renamer.open(machineId) }) {
                            Icon(Icons.Rounded.Edit, contentDescription = "Rename $name")
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Rounded.Settings, contentDescription = "$name settings")
                        }
                        ComputerOverflow(
                            machine = machine,
                            onReconnect = reconnect,
                            onNewSession = { newSession(null) },
                            onPair = onPair,
                            onOpenSettings = onOpenSettings,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.surface,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            AnimatedVisibility(
                // Out of the way while the keyboard is up for search.
                visible = online && !WindowInsets.isImeVisible,
                enter = scaleIn(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                exit = scaleOut(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                label = "computerFab",
            ) {
                SmallExtendedFloatingActionButton(
                    text = { Text("New session") },
                    // The expanded label is hidden from TalkBack by the FAB itself: the icon carries the name.
                    icon = { Icon(Icons.Rounded.Add, contentDescription = "New session on $name") },
                    onClick = { newSession(null) },
                    expanded = fabExpanded,
                    containerColor = scheme.primaryContainer,
                    contentColor = scheme.onPrimaryContainer,
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = scheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        if (machine == null) {
            if (missing) {
                EmptyMessage(
                    icon = Icons.Rounded.LinkOff,
                    tint = scheme.primary,
                    title = "Computer not found",
                    body = "This computer isn't paired with this phone anymore.",
                    modifier = Modifier.padding(padding),
                )
            }
        } else {
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = refresh,
                state = pullState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = padding.calculateTopPadding()),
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
                    // The top bar collapses and expands before pull to refresh takes over.
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(scrollBehavior.nestedScrollConnection)
                        .nestedScroll(fabConnection),
                    contentPadding = PaddingValues(
                        start = 16.dp + padding.calculateStartPadding(layoutDirection),
                        end = 16.dp + padding.calculateEndPadding(layoutDirection),
                        top = 4.dp,
                        bottom = 112.dp + padding.calculateBottomPadding(),
                    ),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (!machine.online) {
                        item(key = "status", contentType = "status") {
                            StatusBanner(
                                machine = machine,
                                onRetry = reconnect,
                                onPair = onPair,
                                onOpenSettings = onOpenSettings,
                                modifier = Modifier
                                    .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                    .padding(bottom = 10.dp),
                            )
                        }
                    }
                    if (canFind) {
                        item(key = "search", contentType = "search") {
                            SearchField(
                                query = query,
                                onQuery = { query = it },
                                placeholder = "Search chats on $name",
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                            )
                        }
                        item(key = "filters", contentType = "filters") {
                            FilterRow(
                                selected = filter,
                                counts = counts,
                                onSelect = {
                                    haptics.play(HapticSignature.Tick)
                                    filter = it
                                },
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                            )
                        }
                    }

                    when {
                        mine.isEmpty() -> item(key = "empty", contentType = "state") {
                            EmptyMessage(
                                icon = Icons.Rounded.Forum,
                                tint = scheme.primary,
                                title = if (online) "No chats on $name yet" else "No chats seen yet",
                                body = "Chats you start from Baton or in a terminal on $name show up here, grouped by project.",
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                action = if (online) {
                                    {
                                        TextButton(onClick = { newSession(null) }, shapes = ButtonDefaults.shapes()) {
                                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text("Start a session")
                                        }
                                    }
                                } else null,
                            )
                        }
                        groups.isEmpty() -> item(key = "nomatch", contentType = "state") {
                            EmptyMessage(
                                icon = if (query.isNotBlank()) Icons.Rounded.Search else Icons.Rounded.FilterList,
                                tint = scheme.primary,
                                title = noMatchTitle(filter, query),
                                body = "Try another word or filter.",
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                action = {
                                    TextButton(
                                        onClick = {
                                            haptics.play(HapticSignature.Tick)
                                            query = ""
                                            filter = ChatFilter.All
                                        },
                                        shapes = ButtonDefaults.shapes(),
                                    ) { Text("Show all chats") }
                                },
                            )
                        }
                    }

                    groups.forEachIndexed { index, group ->
                        val key = group.key
                        // A lone project always opens: there is nothing else to scan.
                    val expanded = sectionChoices[key] ?: (narrowed || group.defaultExpanded || groups.size == 1)
                        val showOlder = key in olderShown
                        val chats = if (expanded) visibleChats(group, showOlder, narrowed) else emptyList()
                        val offerOlder = expanded && offersShowOlder(group, narrowed)
                        val segments = 1 + chats.size + (if (offerOlder) 1 else 0)
                        item(key = "p:$key", contentType = "project") {
                            ProjectHeader(
                                group = group,
                                expanded = expanded,
                                joined = segments > 1,
                                now = now,
                                canStart = online && group.path != null,
                                onToggle = {
                                    haptics.play(HapticSignature.Tick)
                                    sectionChoices = sectionChoices + (key to !expanded)
                                },
                                onNewSession = { newSession(group.path) },
                                modifier = Modifier
                                    .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                    .padding(top = if (index == 0 && !canFind && machine.online) 4.dp else 14.dp),
                            )
                        }
                        itemsIndexed(chats, key = { _, e -> "s:" + e.key }, contentType = { _, _ -> "session" }) { i, e ->
                            SessionCard(
                                entry = e,
                                now = now,
                                shape = groupedItemShape(i + 1, segments),
                                onOpen = { onOpenSession(e.machineId, e.session.id) },
                                onAction = { onSessionAction(e, it) },
                                emphasis = if (e.wantsAttention(approvalKeys)) triageOf(e, machineApprovals) else null,
                                context = CardContext.Project,
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                            )
                        }
                        if (offerOlder) {
                            item(key = "o:$key", contentType = "older") {
                                OlderRow(
                                    shown = showOlder,
                                    count = group.older.size,
                                    shape = groupedItemShape(segments - 1, segments),
                                    onToggle = {
                                        haptics.play(HapticSignature.Tick)
                                        olderShown = if (showOlder) olderShown - key else olderShown + key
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
}

private fun noMatchTitle(filter: ChatFilter, query: String): String = when {
    query.isNotBlank() -> "No chats match “${query.trim()}”"
    filter == ChatFilter.NeedsYou -> "Nothing needs you here"
    filter == ChatFilter.Working -> "Nothing is working right now"
    filter == ChatFilter.Claude -> "No Claude chats"
    filter == ChatFilter.Codex -> "No Codex chats"
    else -> "No chats"
}

@Composable
private fun ComputerOverflow(
    machine: MachineState,
    onReconnect: () -> Unit,
    onNewSession: () -> Unit,
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Rounded.MoreVert, contentDescription = "More for ${machine.displayName}")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuItem("Reconnect", Icons.Rounded.Refresh) { open = false; onReconnect() }
            if (machine.online) MenuItem("New session here", Icons.Rounded.Add) { open = false; onNewSession() }
            // A changed identity is never fixed by pairing over it: Computer settings has Forget (then pair again).
            if (machine.link == LinkState.Unauthorized) {
                MenuItem("Pair again", Icons.Rounded.QrCodeScanner) { open = false; onPair() }
            }
            MenuItem("Computer settings", Icons.Rounded.Settings) { open = false; onOpenSettings() }
        }
    }
}

/** Why the chats below may be stale, and what to do about it. */
@Composable
private fun StatusBanner(
    machine: MachineState,
    onRetry: () -> Unit,
    onPair: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val name = machine.displayName
    val identity = machine.link == LinkState.Error && isIdentityError(machine.error)
    val problem = machine.link == LinkState.Unauthorized || identity
    val (icon, text) = when {
        machine.link == LinkState.Unauthorized -> Icons.Rounded.LinkOff to "$name removed this phone. Pair again to reconnect."
        identity -> Icons.Rounded.GppMaybe to identityChangedAdvice("$name's identity changed.")
        machine.link == LinkState.Connecting -> null to "Connecting to $name…"
        machine.link == LinkState.Error ->
            Icons.Rounded.ErrorOutline to (machine.error?.takeIf { it.isNotBlank() } ?: "Can't connect to $name.")
        else -> Icons.Rounded.CloudOff to "Can't reach $name · showing the last known chats"
    }
    val container = if (problem) scheme.errorContainer else scheme.surfaceContainerHigh
    val content = if (problem) scheme.onErrorContainer else scheme.onSurfaceVariant
    Row(
        modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(container)
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = content)
        } else {
            LoadingIndicator(Modifier.size(24.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.weight(1f))
        if (machine.link != LinkState.Connecting) {
            val (label, action) = when {
                identity -> "Settings" to onOpenSettings
                problem -> "Pair again" to onPair
                else -> "Retry" to onRetry
            }
            TextButton(onClick = action, shapes = ButtonDefaults.shapes()) {
                Text(label, color = if (problem) scheme.onErrorContainer else scheme.primary)
            }
        }
    }
}

@Composable
private fun SearchField(query: String, onQuery: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onQuery,
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQuery("") }) {
                    Icon(Icons.Rounded.Close, contentDescription = "Clear search")
                }
            }
        } else null,
        singleLine = true,
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = scheme.surfaceContainerHigh,
            unfocusedContainerColor = scheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
        ),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    )
}

/** Single-select filter chips with counts; the row scrolls edge to edge past the list's side padding. */
@Composable
private fun FilterRow(
    selected: ChatFilter,
    counts: ChatCounts,
    onSelect: (ChatFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val bleed = 16.dp
    Row(
        modifier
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
        ChatFilter.entries.forEach { f ->
            val on = f == selected
            val count = counts[f]
            FilterChip(
                selected = on,
                onClick = { if (!on) onSelect(f) },
                label = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(f.label, maxLines = 1)
                        if (count > 0 && f != ChatFilter.All) {
                            Spacer(Modifier.width(6.dp))
                            CountBubble(count)
                        }
                    }
                },
                leadingIcon = when (f) {
                    ChatFilter.Claude -> {
                        { ChipAvatar(Agent.Claude) }
                    }
                    ChatFilter.Codex -> {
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
private fun OlderRow(
    shown: Boolean,
    count: Int,
    shape: Shape,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val label = when {
        shown -> "Hide older chats"
        count == 1 -> "Show 1 older chat"
        else -> "Show $count older chats"
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainer)
            .clickable(role = Role.Button, onClick = onToggle)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (shown) Icons.Rounded.ExpandLess else Icons.Rounded.History,
            contentDescription = null,
            tint = scheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(text = label, style = MaterialTheme.typography.labelLarge, color = scheme.primary)
    }
}
