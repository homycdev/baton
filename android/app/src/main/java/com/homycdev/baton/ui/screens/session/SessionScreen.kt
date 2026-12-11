package com.homycdev.baton.ui.screens.session

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.DiffStat
import com.homycdev.baton.data.repo.DiffStats
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.data.repo.TranscriptState
import com.homycdev.baton.system.ForegroundState
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private sealed interface SessionLoad {
    data object Pending : SessionLoad
    data class Loaded(val entry: SessionEntry?) : SessionLoad
}

// Contract (owner: ui-session): signature shared with navigation.
@Composable
fun SessionScreen(
    machineId: String,
    sessionId: String,
    onBack: () -> Unit,
    /** Navigate to another session (e.g. the fork created by "Take over"). */
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    /** Open the comparison of a fan-out group's runs (PROTOCOL §6); null hides the way there. */
    onOpenFanOut: ((groupId: String) -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val repository = container.repository
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    val load by remember(repository, machineId, sessionId) {
        repository.session(machineId, sessionId).map<SessionEntry?, SessionLoad> { SessionLoad.Loaded(it) }
    }.collectAsStateWithLifecycle(initialValue = SessionLoad.Pending)
    var transcriptAttempt by rememberSaveable { mutableIntStateOf(0) }
    val transcript by remember(repository, machineId, sessionId, transcriptAttempt) {
        repository.transcript(machineId, sessionId)
    }.collectAsStateWithLifecycle(initialValue = TranscriptState())
    val machines by repository.machines.collectAsStateWithLifecycle()
    val machine = machines.firstOrNull { it.id == machineId }
    val allApprovals by repository.approvals.collectAsStateWithLifecycle()
    val approvals = remember(allApprovals, machineId, sessionId) {
        allApprovals.filter { it.machineId == machineId && it.approval.sessionId == sessionId }
    }

    // Drafts survive leaving the session and closing the app (audit m1).
    val draft = rememberSaveable(machineId, sessionId, stateSaver = TextFieldValue.Saver) {
        val saved = SessionDrafts.peek(machineId, sessionId).orEmpty()
        mutableStateOf(TextFieldValue(saved, TextRange(saved.length)))
    }
    LaunchedEffect(machineId, sessionId) {
        if (draft.value.text.isEmpty()) {
            SessionDrafts.load(context, machineId, sessionId)?.let { saved ->
                if (draft.value.text.isEmpty()) draft.value = TextFieldValue(saved, TextRange(saved.length))
            }
        }
        snapshotFlow { draft.value.text }.collect { SessionDrafts.save(context, machineId, sessionId, it) }
    }

    val follower = remember(machineId, sessionId) { TailFollower() }
    val latestOpenSession by rememberUpdatedState(onOpenSession)
    val latestItems by rememberUpdatedState(transcript.items)
    val actions = remember(machineId, sessionId) {
        SessionActions(container, context, clipboard, scope, snackbar, machineId, sessionId).apply {
            openSession = { m, s -> latestOpenSession(m, s) }
            onUserMessage = { follower.forceNext = true }
            currentItems = { latestItems }
            restoreDraft = { text ->
                val current = draft.value.text
                val merged = if (current.isBlank()) text else "$text\n$current"
                draft.value = TextFieldValue(merged, TextRange(merged.length))
            }
        }
    }
    val entry = (load as? SessionLoad.Loaded)?.entry

    // What's on screen (notifications for it are suppressed) + "seen" bookkeeping.
    // Take over / Resume outcomes, also one that arrived while this screen was recreated (rotation).
    val activity = LocalActivity.current
    LaunchedEffect(actions) { actions.deliverTakeovers() }
    DisposableEffect(actions) {
        onDispose { if (activity?.isChangingConfigurations != true) actions.forgetTakeover() }
    }

    DisposableEffect(machineId, sessionId) {
        ForegroundState.setOpenSession(machineId, sessionId)
        onDispose {
            if (ForegroundState.openSession.value == (machineId to sessionId)) ForegroundState.setOpenSession(null, null)
        }
    }
    LifecycleResumeEffect(machineId, sessionId) {
        repository.markSeen(machineId, sessionId)
        onPauseOrDispose { }
    }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val unread = entry?.unread == true
    LaunchedEffect(unread, lifecycleState) {
        if (unread && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) repository.markSeen(machineId, sessionId)
    }
    val status = entry?.session?.status
    LaunchedEffect(status) {
        if (status != SessionStatus.Running) actions.clearStopping()
    }
    LaunchedEffect(approvals) {
        actions.retainBusy(approvals.mapTo(HashSet()) { it.key })
    }
    LaunchedEffect(transcript.items) {
        actions.reconcile(transcript.items)
    }

    // A small note in the transcript when one of this session's requests is answered (audit m14).
    val seenApprovals = remember(machineId, sessionId) { HashMap<String, String>() }
    LaunchedEffect(approvals) { approvals.forEach { seenApprovals[it.approval.id] = it.approval.title.ifBlank { it.approval.summary.take(60) } } }
    val resolvedNotes = remember(machineId, sessionId) { mutableStateListOf<Pair<String?, TranscriptItem>>() }
    val latestMachineName by rememberUpdatedState(entry?.machineName ?: machine?.displayName.orEmpty())
    LaunchedEffect(repository, machineId, sessionId) {
        repository.events.collect { event ->
            if (event !is RepoEvent.ApprovalResolved || event.machineId != machineId) return@collect
            val title = seenApprovals[event.approvalId] ?: return@collect
            val note = TranscriptItem(
                id = "resolved:${event.approvalId}",
                kind = ItemKind.System,
                ts = System.currentTimeMillis(),
                text = SessionText.resolvedNote(title, event.decision, event.resolvedBy, latestMachineName),
            )
            if (resolvedNotes.none { it.second.id == note.id }) resolvedNotes += latestItems.lastOrNull()?.id to note
        }
    }

    var showRename by rememberSaveable { mutableStateOf(false) }
    var showStop by rememberSaveable { mutableStateOf(false) }
    var showTakeover by rememberSaveable { mutableStateOf(false) }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var showDiscard by rememberSaveable { mutableStateOf(false) }
    var showChanges by rememberSaveable { mutableStateOf(false) }
    var changesIds by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var openOrchestration by rememberSaveable { mutableStateOf<String?>(null) }

    val agentInfo = machine?.info?.agents?.get(entry?.session?.agent ?: com.homycdev.baton.data.protocol.Agent.Claude)
    val changedFiles = remember(transcript.items) { ChangesModel.changedFiles(transcript.items) }
    val reducedMotion = rememberReducedMotion()
    val timeFormat = rememberTimeFormat()
    val toolClock = remember(machineId, sessionId) { ToolClock() }
    val transcriptActions = remember(actions) {
        TranscriptActions(
            openOrchestration = { id -> openOrchestration = id },
            openChanges = { ids ->
                changesIds = ids?.let { ArrayList(it) }
                showChanges = true
            },
            retryPending = actions::retryPending,
            editPending = actions::editPending,
        )
    }

    CompositionLocalProvider(
        LocalReducedMotion provides reducedMotion,
        LocalTimeFormat provides timeFormat,
        LocalToolClock provides toolClock,
    ) {
        Scaffold(
            topBar = {
                SessionTopBar(
                    entry = entry,
                    fallbackTitle = machine?.displayName ?: "Session",
                    onBack = onBack,
                    onDetails = { showDetails = true },
                    onRename = { showRename = true },
                    onCopyResumeCommand = {
                        entry?.session?.let { s ->
                            s.resumeCommand?.let { actions.copy(SessionText.resumeWithCd(s.cwd, it), "Resume command", "Resume command copied") }
                        }
                    },
                    onTakeOver = { showTakeover = true },
                    onResume = actions::takeover,
                    onStop = { showStop = true },
                    modelLabel = entry?.session?.model?.let { modelLabel(agentInfo?.models.orEmpty(), it) },
                    changedFiles = changedFiles,
                    onChanges = {
                        changesIds = null
                        showChanges = true
                    },
                )
            },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = MaterialTheme.colorScheme.surface,
        ) { inner ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(top = inner.calculateTopPadding())
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
            ) {
                when (val current = load) {
                    SessionLoad.Pending -> CenteredLoading(Modifier.weight(1f))
                    is SessionLoad.Loaded -> {
                        val loaded = current.entry
                        if (loaded == null) {
                            SessionUnavailable(
                                machine = machine,
                                onRetry = actions::reconnect,
                                onBack = onBack,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            SessionContent(
                                entry = loaded,
                                machine = machine,
                                transcript = transcript,
                                notes = resolvedNotes,
                                approvals = approvals,
                                follower = follower,
                                actions = actions,
                                transcriptActions = transcriptActions,
                                draft = draft,
                                snackbar = snackbar,
                                onRetryTranscript = { transcriptAttempt++ },
                                onTakeOver = { showTakeover = true },
                                onOpenFanOut = onOpenFanOut,
                                onOpenDetails = { showDetails = true },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                if (load is SessionLoad.Pending || entry == null) {
                    Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)))
                }
            }
        }

        if (entry != null) {
            val session = entry.session
            if (showRename) {
                RenameSessionDialog(
                    currentTitle = sessionTitle(session),
                    onDismiss = { showRename = false },
                    onRename = { title ->
                        showRename = false
                        actions.rename(title)
                    },
                )
            }
            if (showStop) {
                ConfirmStopDialog(
                    machineName = entry.machineName,
                    onDismiss = { showStop = false },
                    onConfirm = {
                        showStop = false
                        actions.stop()
                    },
                )
            }
            if (showTakeover) {
                ConfirmTakeoverDialog(
                    entry = entry,
                    onDismiss = { showTakeover = false },
                    onConfirm = {
                        showTakeover = false
                        actions.takeover()
                    },
                )
            }
            if (showDetails) {
                SessionDetailsSheet(
                    entry = entry,
                    machine = machine,
                    onCopy = { text, label -> actions.copy(text, label, "$label copied") },
                    onDismiss = { showDetails = false },
                    onOpenFanOut = onOpenFanOut?.let { open ->
                        { groupId: String ->
                            showDetails = false
                            open(groupId)
                        }
                    },
                    onDiscardWorktree = if (session.capabilities.discardWorktree && session.worktree != null && entry.online) {
                        { showDiscard = true }
                    } else {
                        null
                    },
                )
            }
            val worktree = session.worktree
            if (showDiscard && worktree != null) {
                DiscardWorktreeDialog(
                    worktree = worktree,
                    machineName = entry.machineName,
                    running = session.status == SessionStatus.Running || session.status == SessionStatus.Waiting,
                    onDismiss = { showDiscard = false },
                    onConfirm = { deleteBranch ->
                        showDiscard = false
                        showDetails = false
                        actions.discardWorktree(deleteBranch, worktree.branch)
                    },
                )
            }
            if (showChanges) {
                ChangesSheet(
                    items = transcript.items,
                    onlyIds = changesIds,
                    moreHistory = transcript.hasMore,
                    onShowAll = { changesIds = null },
                    onDismiss = { showChanges = false },
                )
            }
            val orchestrationId = openOrchestration
            if (orchestrationId != null) {
                val item = remember(transcript.items, orchestrationId) { transcript.items.lastOrNull { it.id == orchestrationId } }
                OrchestrationSheet(item = item, onDismiss = { openOrchestration = null })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionContent(
    entry: SessionEntry,
    machine: MachineState?,
    transcript: TranscriptState,
    notes: List<Pair<String?, TranscriptItem>>,
    approvals: List<ApprovalEntry>,
    follower: TailFollower,
    actions: SessionActions,
    transcriptActions: TranscriptActions,
    draft: MutableState<TextFieldValue>,
    snackbar: SnackbarHostState,
    onRetryTranscript: () -> Unit,
    onTakeOver: () -> Unit,
    onOpenFanOut: ((groupId: String) -> Unit)?,
    onOpenDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val anchor = remember(listState) { TranscriptAnchor(listState, scope) }
    // While a row resizes the list doesn't jump to new activity; afterwards it follows again if still at the bottom.
    anchor.onHold = { follower.follow = false }
    anchor.onHoldEnd = { follower.follow = follower.atBottom }
    // Unchanged rows keep their instances across streaming updates, so only changed rows recompose.
    val rowCache = remember { RowCache() }
    val sessionStart = session.createdAt.takeIf { it > 0 && !transcript.hasMore }
    val turnOpen = session.status == SessionStatus.Running || session.status == SessionStatus.Waiting
    val noteList = notes.toList()
    val shownItems = remember(transcript.items, noteList) { TranscriptRows.withNotes(transcript.items, noteList) }
    val rows = remember(shownItems, sessionStart, turnOpen) { rowCache.update(shownItems, sessionStart, turnOpen) }
    val toolsInTurn = remember(transcript.items, session.turnStartedAt) {
        TranscriptRows.toolsInTurn(transcript.items, session.turnStartedAt)
    }
    val lastAssistantText = remember(transcript.items) {
        transcript.items.lastOrNull { it.kind == ItemKind.Assistant || it.kind == ItemKind.User }
            ?.takeIf { it.kind == ItemKind.Assistant }?.text
    }
    val farFromBottom by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 1 } }
    var composerFocused by remember { mutableStateOf(false) }
    var dockFocused by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    val density = LocalDensity.current
    val imeBottom = with(density) { WindowInsets.ime.getBottom(density).toDp() }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Keep about a third of the space for the transcript (a quarter at very large font sizes);
        // the dock's body scrolls inside the rest while its buttons stay in view (audit M5).
        val available = (maxHeight - imeBottom).coerceAtLeast(0.dp)
        val fontScale = density.fontScale
        val composerAndStrip = 94.dp + 80.dp * fontScale
        val dockMax = if (dockFocused && imeVisible) {
            (available - 88.dp).coerceAtLeast(220.dp)
        } else {
            maxOf(available * 0.7f - composerAndStrip, available * 0.42f).coerceAtLeast(220.dp)
        }
        Column(Modifier.fillMaxSize()) {
            SessionStatusStrip(
                entry = entry,
                toolsInTurn = toolsInTurn,
                pendingKinds = approvals.map { it.approval.kind },
                stopping = actions.stopping,
                onOpenFanOut = onOpenFanOut,
                onOpenDetails = onOpenDetails,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                TranscriptList(
                    state = transcript,
                    rows = rows,
                    pending = actions.pending,
                    listState = listState,
                    follower = follower,
                    anchor = anchor,
                    actions = transcriptActions,
                    awaitingApproval = approvals.isNotEmpty(),
                    onLoadOlder = actions::loadOlder,
                    onRetry = onRetryTranscript,
                    sessionCreatedAt = session.createdAt,
                    emptyHint = emptyHint(entry),
                )
                Column(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SnackbarHost(snackbar)
                    JumpToLatestButton(
                        visible = !follower.atBottom && (follower.newActivity || farFromBottom),
                        newActivity = follower.newActivity,
                        onClick = {
                            follower.newActivity = false
                            anchor.release()
                            scope.launch { listState.animateScrollToItem(0) }
                        },
                    )
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
            ) {
                ApprovalDock(
                    approvals = approvals,
                    busyKeys = actions.busyApprovals,
                    onDecision = actions::respond,
                    composerFocused = composerFocused,
                    maxHeight = dockMax,
                    onFocusChange = { dockFocused = it },
                )
                // While you type an answer in the dock, the message field steps aside to give it room.
                AnimatedVisibility(
                    visible = !(dockFocused && imeVisible && approvals.isNotEmpty()),
                    enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                    exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                ) {
                    ComposerArea(
                        entry = entry,
                        machine = machine,
                        actions = actions,
                        draft = draft,
                        lastAssistantText = lastAssistantText,
                        onComposerFocus = { composerFocused = it },
                        onTakeOver = onTakeOver,
                    )
                }
            }
        }
    }
}

/** Builds rows, reusing unchanged ones and caching diff line counts (diffs can be large). */
private class RowCache {
    private var last: List<TranscriptRow> = emptyList()
    private val stats = HashMap<String, DiffStat>()

    fun update(items: List<TranscriptItem>, sessionStart: Long?, lastTurnOpen: Boolean): List<TranscriptRow> {
        val rows = TranscriptRows.build(items, sessionStart, lastTurnOpen) { diff ->
            if (diff.length < 2_000) DiffStats.of(diff) else stats.getOrPut(diff) { DiffStats.of(diff) }
        }
        if (stats.size > 200) stats.clear()
        return TranscriptRows.reuse(last, rows).also { last = it }
    }
}

private fun emptyHint(entry: SessionEntry): String {
    val session = entry.session
    return when {
        session.control == Control.Observed && !session.capabilities.nudge -> "New activity from ${originLabel(session.origin)} shows up here live."
        session.capabilities.send -> "Send a message to get ${session.agent.displayName} started."
        else -> "This session has no messages."
    }
}

@Composable
private fun ComposerArea(
    entry: SessionEntry,
    machine: MachineState?,
    actions: SessionActions,
    draft: MutableState<TextFieldValue>,
    lastAssistantText: String?,
    onComposerFocus: (Boolean) -> Unit,
    onTakeOver: () -> Unit,
) {
    val session = entry.session
    val caps = session.capabilities
    val agentInfo = machine?.info?.agents?.get(session.agent)
    val resume = session.resumeCommand?.takeIf { it.isNotBlank() }
    val copyResume: (() -> Unit)? = resume?.let { command ->
        { actions.copy(SessionText.resumeWithCd(session.cwd, command), "Resume command", "Resume command copied") }
    }
    when {
        !entry.online -> OfflineComposerBar(machineName = entry.machineName, machine = machine, onRetry = actions::reconnect)
        session.control == Control.History -> ResumeComposerBar(
            entry = entry,
            canResume = caps.takeover,
            resuming = actions.takingOver,
            onResume = actions::takeover,
            onCopyResumeCommand = copyResume,
        )
        session.control == Control.Observed && !caps.nudge -> ObservedComposerBar(
            entry = entry,
            canTakeOver = caps.takeover,
            takingOver = actions.takingOver,
            onTakeOver = onTakeOver,
        )
        session.control == Control.Observed -> SessionComposer(
            entry = entry,
            agentInfo = agentInfo,
            nudge = true,
            draftState = draft,
            actions = actions,
            lastAssistantText = lastAssistantText,
            onFocusChange = onComposerFocus,
            onTakeOver = onTakeOver,
        )
        caps.send -> SessionComposer(
            entry = entry,
            agentInfo = agentInfo,
            nudge = false,
            draftState = draft,
            actions = actions,
            lastAssistantText = lastAssistantText,
            onFocusChange = onComposerFocus,
        )
        else -> ResumeComposerBar(
            entry = entry,
            canResume = caps.takeover,
            resuming = actions.takingOver,
            onResume = actions::takeover,
            onCopyResumeCommand = copyResume,
        )
    }
}

@Composable
private fun CenteredLoading(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        BusyGlyph(modifier = Modifier.size(56.dp), label = "Loading")
    }
}

@Composable
private fun SessionUnavailable(
    machine: MachineState?,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                machine == null -> {
                    Icon(Icons.Rounded.SearchOff, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(44.dp))
                    Text("This computer isn't paired anymore", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    TextButton(onClick = onBack) { Text("Go back") }
                }
                machine.link == LinkState.Connecting -> {
                    BusyGlyph(modifier = Modifier.size(56.dp))
                    Text("Connecting to ${machine.displayName}…", style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                }
                !machine.online -> {
                    Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(44.dp))
                    Text("Can't reach ${machine.displayName}", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    Text(
                        text = machine.error?.takeIf { it.isNotBlank() } ?: "Check that the computer is awake and Baton bridge is running.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    FilledTonalButton(onClick = onRetry) { Text("Try again") }
                }
                else -> {
                    Icon(Icons.Rounded.SearchOff, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(44.dp))
                    Text("Session not found", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    Text(
                        text = "It may have been removed on ${machine.displayName}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = onBack) { Text("Go back") }
                }
            }
        }
    }
}
