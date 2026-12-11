package com.homycdev.baton.ui.screens.fanout

import android.content.ClipData
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.system.ForegroundState
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.screens.home.EmptyMessage
import com.homycdev.baton.ui.screens.home.launchRequest
import com.homycdev.baton.ui.screens.home.rememberScreenClock
import com.homycdev.baton.ui.screens.home.requestScope
import com.homycdev.baton.ui.screens.machines.agentProductName
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class FanOutView(val label: String, val icon: ImageVector) {
    Runs("Runs", Icons.Rounded.ViewAgenda),
    Compare("Compare answers", Icons.Rounded.ViewColumn),
}

/**
 * One fan-out (docs/PROTOCOL.md §6): its runs on every computer as cards with the same facts in the same places
 * (time, tokens, cost, steps, branch, latest activity), or their newest answers side by side. Each run can be opened,
 * stopped, have its worktree discarded, or be kept: "Keep this one" stops the others, can ask the kept run to merge
 * its branch and can discard the other worktrees. Runs on offline computers show their last known state; runs that
 * didn't start say why and can be tried again.
 */
@Composable
fun FanOutScreen(
    groupId: String,
    onBack: () -> Unit,
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    // While this fan-out is on screen, its "runs finished · pick the best" notification is skipped or cleared.
    DisposableEffect(groupId) {
        ForegroundState.setOpenFanOut(groupId)
        onDispose { ForegroundState.clearOpenFanOut(groupId) }
    }
    val layoutDirection = LocalLayoutDirection.current
    val clipboard = LocalClipboard.current
    val store = rememberFanOutStore()
    val sessions by repo.sessions.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val memory by store.memory.collectAsStateWithLifecycle()

    val board = remember(groupId, sessions, approvals, memory) {
        buildFanOutBoard(groupId, sessions, approvals, memory?.launches?.get(groupId), memory?.choices?.get(groupId))
    }
    val ticking = board?.runs?.any { it.state == RunState.Working } == true
    val now = rememberScreenClock(if (ticking) 1_000L else 30_000L)

    // Right after a cold start the sessions may still be loading: only say "not here" when it stays missing.
    var missing by remember { mutableStateOf(false) }
    LaunchedEffect(board == null) {
        missing = false
        if (board == null) {
            delay(2_000)
            missing = true
        }
    }

    var view by rememberSaveable { mutableStateOf(FanOutView.Runs) }
    var keepKey by rememberSaveable { mutableStateOf<String?>(null) }
    var discardKey by rememberSaveable { mutableStateOf<String?>(null) }
    var celebrateKey by remember { mutableStateOf<String?>(null) }
    var retrying by remember { mutableStateOf(emptySet<Int>()) }
    val snackbar = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()

    fun open(run: StartedRun) = onOpenSession(run.machineId, run.entry.session.id)

    fun stop(run: StartedRun) {
        val label = stopLabelFor(run) ?: return
        haptics.play(HapticSignature.Press)
        launchRequest(
            uiScope = uiScope,
            snackbar = snackbar,
            machineName = run.machineName,
            request = {
                if (label == "Stop") repo.stop(run.machineId, run.entry.session.id)
                else repo.interrupt(run.machineId, run.entry.session.id)
            },
            success = { if (label == "Stop") "Stopped run ${runNumber(run)}" else "Interrupted run ${runNumber(run)}" },
        )
    }

    fun discard(run: StartedRun, deleteBranch: Boolean) {
        haptics.play(HapticSignature.Press)
        launchRequest(
            uiScope = uiScope,
            snackbar = snackbar,
            machineName = run.machineName,
            request = { repo.discardWorktree(run.machineId, run.entry.session.id, deleteBranch) },
            success = { if (deleteBranch) "Run ${runNumber(run)}: worktree and branch removed" else "Run ${runNumber(run)}: worktree removed, branch kept" },
        )
    }

    fun copyBranch(branch: String) {
        haptics.play(HapticSignature.Tick)
        uiScope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Branch", branch)))
            // Android 13+ confirms clipboard writes itself.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) snackbar.showSnackbar("Copied $branch", withDismissAction = true)
        }
    }

    fun keep(winner: StartedRun, request: KeepRequest) {
        val current = board ?: return
        val plan = keepPlan(current, winner.key)
        keepKey = null
        haptics.play(HapticSignature.Approve)
        celebrateKey = winner.key
        val clock = System.currentTimeMillis()
        val times = current.started.mapNotNull { r -> runFacts(r, clock, current.frozenElapsed[r.key]).elapsedMs?.let { r.key to it } }.toMap()
        store.keep(groupId, winner.key, times)
        requestScope.launch {
            val discarding = if (request.discardOthers) plan.discardable else emptyList()
            val discardKeys = discarding.mapTo(HashSet()) { it.key }
            val problems = coroutineScope {
                buildList {
                    if (request.stopOthers) {
                        plan.stop.filter { it.key !in discardKeys }.forEach { r ->
                            add(async { repo.stop(r.machineId, r.entry.session.id).exceptionOrNull()?.let { "Couldn't stop run ${runNumber(r)}" } })
                        }
                        plan.interrupt.filter { it.key !in discardKeys }.forEach { r ->
                            add(async { repo.interrupt(r.machineId, r.entry.session.id).exceptionOrNull()?.let { "Couldn't interrupt run ${runNumber(r)}" } })
                        }
                    }
                    discarding.forEach { r ->
                        add(
                            async {
                                repo.discardWorktree(r.machineId, r.entry.session.id, deleteBranch = true).exceptionOrNull()
                                    ?.let { "Couldn't discard run ${runNumber(r)}'s worktree" }
                            },
                        )
                    }
                    request.message?.let { text ->
                        add(async { repo.send(winner.machineId, winner.entry.session.id, text).exceptionOrNull()?.let { "Couldn't send the merge request" } })
                    }
                }.awaitAll().filterNotNull()
            }
            val done = buildList {
                if (request.stopOthers && plan.stop.size + plan.interrupt.size > 0) add("stopped the others")
                if (discarding.isNotEmpty()) add("discarded ${discarding.size} worktree" + if (discarding.size == 1) "" else "s")
                if (request.message != null) add("asked it to merge")
            }
            val text = problems.firstOrNull()
                ?: ("Kept run ${runNumber(winner)}" + if (done.isEmpty()) "" else ": " + done.joinToString(", "))
            if (uiScope.isActive) uiScope.launch { snackbar.showSnackbar(text, withDismissAction = true) }
        }
    }

    /** Starts a run that didn't start, with the same settings ([plain]: in the folder itself, no worktree). */
    fun retry(run: UnstartedRun, plain: Boolean = false) {
        val launch = memory?.launches?.get(groupId) ?: return
        val current = board ?: return
        val t = run.target
        haptics.play(HapticSignature.Press)
        retrying = retrying + t.index
        requestScope.launch {
            val params = StartParams(
                agent = t.agent,
                cwd = t.cwd,
                prompt = launch.prompt,
                model = t.model,
                mode = t.mode,
                effort = t.effort,
                ultracode = if (t.ultracode) true else null,
                group = SessionGroup(id = groupId, label = launch.label, index = t.index, size = current.size),
                isolate = if (t.worktree && !plain) "worktree" else null,
            )
            val result = repo.startSession(t.machineId, params)
            store.update { it.withRetry(groupId, t.index, result.getOrNull()?.id, result.exceptionOrNull()?.let { e -> e.message ?: "Didn't start" }) }
            retrying = retrying - t.index
            if (result.isSuccess) haptics.play(HapticSignature.Spark)
            val text = if (result.isSuccess) "Run ${runNumber(run)} started" else "Run ${runNumber(run)} still didn't start"
            if (uiScope.isActive) uiScope.launch { snackbar.showSnackbar(text, withDismissAction = true) }
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            MediumFlexibleTopAppBar(
                title = { Text(board?.title ?: "Fan-out", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                subtitle = board?.let { b ->
                    {
                        Text(
                            listOf(
                                if (b.size == 1) "1 run" else "${b.size} runs",
                                runCountsText(b),
                                b.startedAt.takeIf { it > 0 }?.let { "started ${relativeTime(it, now)}".replace("started now", "started just now") },
                            ).filter { !it.isNullOrBlank() }.joinToString(" · "),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back") }
                },
                actions = {
                    board?.let { b -> FanOutOverflow(b, onDismiss = { store.dismiss(groupId) }, onReopen = { store.reopen(groupId) }) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = scheme.surface, scrolledContainerColor = scheme.surfaceContainer),
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = scheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        val b = board
        if (b == null) {
            if (missing) {
                EmptyMessage(
                    icon = Icons.Rounded.SearchOff,
                    tint = scheme.primary,
                    title = "This fan-out isn't here anymore",
                    body = "Its runs are gone from your computers, or their computers haven't connected yet.",
                    modifier = Modifier.padding(padding),
                )
            }
            return@Scaffold
        }
        val start = padding.calculateStartPadding(layoutDirection)
        val end = padding.calculateEndPadding(layoutDirection)
        Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
            ViewSwitch(
                selected = view,
                onSelect = {
                    if (it != view) haptics.play(HapticSignature.Tick)
                    view = it
                },
                modifier = Modifier.padding(start = 16.dp + start, end = 16.dp + end, top = 4.dp, bottom = 8.dp),
            )
            val canKeep = b.started.isNotEmpty()
            AnimatedContent(
                targetState = view,
                transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
                modifier = Modifier.weight(1f),
                label = "fanOutView",
            ) { shown ->
                when (shown) {
                    FanOutView.Compare -> CompareAnswers(
                        board = b,
                        now = now,
                        onOpen = ::open,
                        onKeep = if (canKeep) { run -> keepKey = run.key } else null,
                        modifier = Modifier.padding(start = start, end = end, bottom = padding.calculateBottomPadding()),
                    )
                    FanOutView.Runs -> {
                        val badges = remember(b) { runBadges(b.started) }
                        val showSteps = remember(b) { b.showsSteps() }
                        val itemFadeIn = remember(motion) { motion.defaultEffectsSpec<Float>() }
                        val itemPlacement = remember(motion) { motion.defaultSpatialSpec<IntOffset>() }
                        val itemFadeOut = remember(motion) { motion.fastEffectsSpec<Float>() }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 16.dp + start,
                                end = 16.dp + end,
                                top = 4.dp,
                                bottom = 24.dp + padding.calculateBottomPadding(),
                            ),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            item(key = "status", contentType = "status") {
                                StatusBanner(
                                    board = b,
                                    onCompare = {
                                        haptics.play(HapticSignature.Tick)
                                        view = FanOutView.Compare
                                    },
                                    onOpenWinner = { b.started.firstOrNull { it.key == b.winnerKey }?.let(::open) },
                                    onOpenWaiting = { b.started.firstOrNull { it.state == RunState.NeedsYou }?.let(::open) },
                                    onReopen = { store.reopen(groupId) },
                                    modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                                )
                            }
                            b.prompt?.takeIf { it.isNotBlank() }?.let { prompt ->
                                item(key = "task", contentType = "task") {
                                    TaskCard(prompt, Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut))
                                }
                            }
                            items(b.runs, key = { it.key }, contentType = { if (it is StartedRun) "run" else "unstarted" }) { run ->
                                val itemModifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                when (run) {
                                    is StartedRun -> {
                                        val branch = run.entry.session.worktree?.branch?.takeIf { it.isNotBlank() }
                                        val discardable = run.entry.online && run.entry.session.worktree != null &&
                                            run.entry.session.capabilities.discardWorktree
                                        val stopLabel = stopLabelFor(run)
                                        RunCard(
                                            run = run,
                                            facts = runFacts(run, now, b.frozenElapsed[run.key]),
                                            badges = badges[run.key].orEmpty(),
                                            winner = b.winnerKey == run.key,
                                            setAside = b.winnerKey != null && b.winnerKey != run.key,
                                            celebrate = celebrateKey == run.key,
                                            actions = RunActions(
                                                onOpen = { open(run) },
                                                onStop = stopLabel?.let { { stop(run) } },
                                                onDiscard = if (discardable) { { discardKey = run.key } } else null,
                                                onCopyBranch = branch?.let { { copyBranch(it) } },
                                                onKeep = if (canKeep) { { keepKey = run.key } } else null,
                                                stopLabel = stopLabel ?: "Stop",
                                                stopProminent = run.state.active,
                                            ),
                                            modifier = itemModifier,
                                            showSteps = showSteps,
                                        )
                                    }
                                    is UnstartedRun -> {
                                        val known = memory?.launches?.get(groupId) != null
                                        UnstartedCard(
                                            run = run,
                                            retrying = run.index in retrying,
                                            onRetry = if (known) { { retry(run) } } else null,
                                            onRetryWithoutWorktree = if (known && run.canStartWithoutWorktree()) {
                                                { retry(run, plain = true) }
                                            } else null,
                                            modifier = itemModifier,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        keepKey?.let { key ->
            val winner = b.started.firstOrNull { it.key == key }
            if (winner == null) {
                LaunchedEffect(key) { keepKey = null }
            } else {
                KeepSheet(
                    winner = winner,
                    plan = remember(b, key) { keepPlan(b, key) },
                    onDismiss = { keepKey = null },
                    onKeep = { request -> keep(winner, request) },
                )
            }
        }
        discardKey?.let { key ->
            val run = b.started.firstOrNull { it.key == key }
            if (run == null) {
                LaunchedEffect(key) { discardKey = null }
            } else {
                DiscardWorktreeDialog(
                    run = run,
                    onDismiss = { discardKey = null },
                    onDiscard = { deleteBranch ->
                        discardKey = null
                        discard(run, deleteBranch)
                    },
                )
            }
        }
    }
}

@Composable
private fun ViewSwitch(selected: FanOutView, onSelect: (FanOutView) -> Unit, modifier: Modifier = Modifier) {
    val entries = FanOutView.entries
    // Large text: the labels may take two lines and the icon steps aside, so "Compare answers" is never cut.
    val bigFont = LocalDensity.current.fontScale >= 1.3f
    ButtonGroup(
        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        entries.forEachIndexed { index, entry ->
            customItem(
                buttonGroupContent = {
                    val interaction = remember { MutableInteractionSource() }
                    ToggleButton(
                        checked = selected == entry,
                        onCheckedChange = { onSelect(entry) },
                        shapes = if (index == 0) ButtonGroupDefaults.connectedLeadingButtonShapes()
                        else ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        interactionSource = interaction,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .animateWidth(interaction),
                    ) {
                        if (!bigFont) {
                            Icon(if (selected == entry) Icons.Rounded.Check else entry.icon, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(
                            entry.label,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                },
                menuContent = { menuState ->
                    DropdownMenuItem(
                        text = { Text(entry.label) },
                        onClick = {
                            onSelect(entry)
                            menuState.dismiss()
                        },
                    )
                },
            )
        }
    }
}

@Composable
private fun FanOutOverflow(board: FanOutBoard, onDismiss: () -> Unit, onReopen: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "More for this fan-out") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (board.phase == FanOutPhase.Decided) {
                DropdownMenuItem(
                    text = { Text(if (board.winnerKey != null) "Choose again" else "Show on Home again") },
                    leadingIcon = { Icon(Icons.Rounded.EmojiEvents, contentDescription = null) },
                    onClick = { open = false; onReopen() },
                )
            } else {
                DropdownMenuItem(
                    text = { Text("Take off Home") },
                    leadingIcon = { Icon(Icons.Rounded.VisibilityOff, contentDescription = null) },
                    onClick = { open = false; onDismiss() },
                )
            }
        }
    }
}

/** Where the fan-out stands, and the one thing to do next. */
@Composable
private fun StatusBanner(
    board: FanOutBoard,
    onCompare: () -> Unit,
    onOpenWinner: () -> Unit,
    onOpenWaiting: () -> Unit,
    onReopen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val winner = board.started.firstOrNull { it.key == board.winnerKey }
    val working = board.runs.count { it.state == RunState.Working }
    val needsYou = board.runs.count { it.state == RunState.NeedsYou }
    data class Banner(val icon: ImageVector, val text: String, val action: String?, val onAction: (() -> Unit)?, val emphasis: Boolean)
    val banner = when (board.phase) {
        // Runs waiting on the user never finish by themselves: say so, and open the first one.
        FanOutPhase.Running -> Banner(
            if (needsYou > 0) Icons.Rounded.PriorityHigh else Icons.AutoMirrored.Rounded.CallSplit,
            runningBannerText(working, needsYou),
            if (needsYou > 0) "Open" else null,
            if (needsYou > 0) onOpenWaiting else null,
            needsYou > 0,
        )
        FanOutPhase.AwaitingChoice -> Banner(
            Icons.Rounded.EmojiEvents,
            "Every run finished. Compare their answers, then keep the best one.",
            "Compare", onCompare, true,
        )
        FanOutPhase.Decided -> if (winner != null) {
            Banner(Icons.Rounded.EmojiEvents, "You kept run ${runNumber(winner)}: ${agentProductName(winner.agent)} on ${winner.machineName}.", "Open", onOpenWinner, true)
        } else {
            Banner(Icons.Rounded.VisibilityOff, "Taken off Home. Nothing else changed.", "Undo", onReopen, false)
        }
        FanOutPhase.Unknown -> Banner(Icons.Rounded.CloudOff, "Their computers are offline · showing the last known state.", null, null, false)
    }
    Row(
        modifier
            .fillMaxWidth()
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .background(if (banner.emphasis) scheme.primaryContainer else scheme.surfaceContainerHigh, RoundedCornerShape(20.dp))
            .heightIn(min = 56.dp)
            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val content = if (banner.emphasis) scheme.onPrimaryContainer else scheme.onSurfaceVariant
        Icon(banner.icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(banner.text, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.weight(1f))
        if (banner.action != null && banner.onAction != null) {
            TextButton(onClick = banner.onAction, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                Text(banner.action, color = if (banner.emphasis) scheme.onPrimaryContainer else scheme.primary)
            }
        }
    }
}

/** The whole prompt the runs got, shortened until tapped. */
@Composable
private fun TaskCard(prompt: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(false) }
    val long = prompt.length > 180 || prompt.lines().size > 4
    Column(
        modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLow, RoundedCornerShape(20.dp))
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text("Task", style = MaterialTheme.typography.labelMedium, color = scheme.primary)
        Text(
            prompt,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = if (expanded || !long) Int.MAX_VALUE else 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (long) {
            TextButton(
                onClick = { expanded = !expanded },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(if (expanded) "Show less" else "Show all") }
        }
    }
}
