package com.homycdev.baton.ui.screens.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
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
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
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
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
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

    val follower = remember(machineId, sessionId) { TailFollower() }
    val latestOpenSession by rememberUpdatedState(onOpenSession)
    val actions = remember(machineId, sessionId) {
        SessionActions(container, context, clipboard, scope, snackbar, machineId, sessionId).apply {
            openSession = { m, s -> latestOpenSession(m, s) }
            onUserMessage = { follower.forceNext = true }
        }
    }
    val draft = rememberSaveable(machineId, sessionId, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    val entry = (load as? SessionLoad.Loaded)?.entry

    // What's on screen (notifications for it are suppressed) + "seen" bookkeeping.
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

    var showRename by rememberSaveable { mutableStateOf(false) }
    var showStop by rememberSaveable { mutableStateOf(false) }
    var showTakeover by rememberSaveable { mutableStateOf(false) }
    var showDetails by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        topBar = {
            SessionTopBar(
                entry = entry,
                fallbackTitle = machine?.displayName ?: "Session",
                onBack = onBack,
                onDetails = { showDetails = true },
                onRename = { showRename = true },
                onCopyResumeCommand = {
                    entry?.session?.resumeCommand?.let { actions.copy(it, "Resume command", "Resume command copied") }
                },
                onTakeOver = { showTakeover = true },
                onResume = actions::takeover,
                onStop = { showStop = true },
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
                            approvals = approvals,
                            follower = follower,
                            actions = actions,
                            draft = draft,
                            snackbar = snackbar,
                            onRetryTranscript = { transcriptAttempt++ },
                            onTakeOver = { showTakeover = true },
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
        if (showRename) {
            RenameSessionDialog(
                currentTitle = sessionTitle(entry.session),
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
            )
        }
    }
}

@Composable
private fun SessionContent(
    entry: SessionEntry,
    machine: MachineState?,
    transcript: TranscriptState,
    approvals: List<ApprovalEntry>,
    follower: TailFollower,
    actions: SessionActions,
    draft: MutableState<TextFieldValue>,
    snackbar: SnackbarHostState,
    onRetryTranscript: () -> Unit,
    onTakeOver: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    // Unchanged rows keep their instances across streaming updates, so only changed rows recompose.
    val rowCache = remember { RowCache() }
    val rows = remember(transcript.items) { rowCache.update(transcript.items) }
    val toolsInTurn = remember(transcript.items, session.turnStartedAt) {
        TranscriptRows.toolsInTurn(transcript.items, session.turnStartedAt)
    }
    val farFromBottom by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 1 } }

    Column(modifier.fillMaxWidth()) {
        SessionStatusStrip(
            entry = entry,
            toolsInTurn = toolsInTurn,
            pendingApprovals = approvals.size,
            stopping = actions.stopping,
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            TranscriptList(
                state = transcript,
                rows = rows,
                listState = listState,
                follower = follower,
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
            )
            ComposerArea(
                entry = entry,
                machine = machine,
                actions = actions,
                draft = draft,
                onTakeOver = onTakeOver,
            )
        }
    }
}

private class RowCache {
    private var last: List<TranscriptRow> = emptyList()

    fun update(items: List<TranscriptItem>): List<TranscriptRow> =
        TranscriptRows.reuse(last, TranscriptRows.build(items)).also { last = it }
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
    onTakeOver: () -> Unit,
) {
    val session = entry.session
    val caps = session.capabilities
    val agentInfo = machine?.info?.agents?.get(session.agent)
    val resume = session.resumeCommand?.takeIf { it.isNotBlank() }
    val copyResume: (() -> Unit)? = resume?.let { command -> { actions.copy(command, "Resume command", "Resume command copied") } }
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
        session.control == Control.Observed -> SessionComposer(entry, agentInfo, nudge = true, draftState = draft, actions = actions)
        caps.send -> SessionComposer(entry, agentInfo, nudge = false, draftState = draft, actions = actions)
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
        LoadingIndicator(modifier = Modifier.size(56.dp))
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
                    LoadingIndicator(modifier = Modifier.size(56.dp))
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
