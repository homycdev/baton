package com.homycdev.baton.ui.screens.newsession

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.MachineAgents
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.InFlightRequests
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.plural
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.screens.fanout.rememberFanOutStore
import com.homycdev.baton.ui.screens.fanout.savedLaunch
import com.homycdev.baton.ui.screens.home.requestScope
import com.homycdev.baton.ui.screens.machines.CommandChip
import com.homycdev.baton.ui.screens.machines.SegmentedRow
import com.homycdev.baton.ui.screens.machines.ShapeCluster
import com.homycdev.baton.ui.screens.machines.agentProductName
import com.homycdev.baton.ui.screens.machines.osIcon
import com.homycdev.baton.ui.theme.LocalBatonColors
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.util.UUID

internal sealed interface ProjectsLoad {
    data object Loading : ProjectsLoad
    data object Offline : ProjectsLoad
    data class Loaded(val projects: List<Project>) : ProjectsLoad
    data class Failed(val message: String) : ProjectsLoad
}

private enum class StartPhase { Idle, Starting, Started }

/** How a start from the sheet ended; kept in [NewSessionStarts] so a recreated sheet still opens it. */
internal sealed interface StartOutcome {
    data class Session(val machineId: String, val sessionId: String) : StartOutcome
    data class FanOut(val groupId: String, val firstMachineId: String, val firstSessionId: String) : StartOutcome
    data class Failed(val problem: StartProblem) : StartOutcome
}

/**
 * Starts in flight, per sheet. A start runs in [requestScope], not the sheet's composition: rotating the phone (or a
 * theme, font or display-size change) recreates the sheet while computers are already starting the sessions, and the
 * recreated sheet must show "Starting…", then open them, instead of offering Start again (a second set of runs).
 */
internal val NewSessionStarts = InFlightRequests<StartOutcome>()

private const val ProjectsShown = 5
private const val SearchThreshold = 6

private val SheetJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/** Saves a nullable @Serializable value as JSON (rotation, process death). */
private fun <T : Any> jsonSaver(serializer: KSerializer<T>): Saver<T?, String> = Saver(
    save = { value -> value?.let { SheetJson.encodeToString(serializer, it) } },
    restore = { saved -> runCatching { SheetJson.decodeFromString(serializer, saved) }.getOrNull() },
)

private val OptionsSaver = jsonSaver(RunOptions.serializer())
private val DraftSaver = jsonSaver(FanOutDraft.serializer())

/**
 * Start work on your computers: one agent (computer, agent, its model / effort / permissions / Ultracode, project
 * folder and the first prompt), or a fan-out ("Fan out": the same prompt on several agents and computers at once,
 * each run in its own git worktree, then compared side by side).
 *
 * The last computer, agent, folders and settings are remembered across restarts ("Full auto" never is). An
 * untrusted folder gets a warning: Claude Code won't load its settings and hooks.
 *
 * [preselectCwd] (with [preselectMachineId]) opens the sheet on that project folder, e.g. from a
 * project's "+" on the computer screen. [onStartedFanOut] opens the fan-out once at least one run started.
 */
@Composable
fun NewSessionSheet(
    preselectMachineId: String?,
    onDismiss: () -> Unit,
    onStarted: (machineId: String, sessionId: String) -> Unit,
    preselectCwd: String? = null,
    onStartedFanOut: ((groupId: String) -> Unit)? = null,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val startKey = rememberSaveable { UUID.randomUUID().toString() }
    DisposableEffect(startKey) {
        onDispose { if (activity?.isChangingConfigurations != true) NewSessionStarts.clear(startKey) }
    }
    val machines by repo.machines.collectAsStateWithLifecycle()
    val prefsStore = rememberNewSessionPrefsStore()
    val prefs by prefsStore.prefs.collectAsStateWithLifecycle()
    val fanOutStore = rememberFanOutStore()

    var fanOut by rememberSaveable { mutableStateOf(false) }

    // ---------------------------------------------------------------- computer + agent
    var machineId by rememberSaveable { mutableStateOf(defaultMachineId(machines, preselectMachineId, prefs?.machineId)) }
    var agent by rememberSaveable { mutableStateOf(prefs?.agent ?: Agent.Claude) }
    // The remembered choices arrive from disk; apply them once, unless the sheet already had them.
    var rememberedApplied by rememberSaveable { mutableStateOf(prefs != null) }
    LaunchedEffect(prefs) {
        val p = prefs ?: return@LaunchedEffect
        if (rememberedApplied) return@LaunchedEffect
        rememberedApplied = true
        if (preselectMachineId == null) defaultMachineId(machines, null, p.machineId)?.let { machineId = it }
        p.agent?.let { agent = it }
    }
    val machineIds = machines.map { it.id }
    LaunchedEffect(machineIds) {
        if (machineId == null || machineId !in machineIds) machineId = defaultMachineId(machines, preselectMachineId, prefs?.machineId)
    }
    val machine = machines.firstOrNull { it.id == machineId }
    val online = machine?.online == true
    val agents = machine?.info?.agents
    LaunchedEffect(machineId, agents) {
        val known = agents ?: return@LaunchedEffect
        if (!known[agent].available) Agent.entries.firstOrNull { known[it].available }?.let { agent = it }
    }
    val agentInfo = agents?.get(agent)

    // ---------------------------------------------------------------- projects + folder
    var projectsReload by remember { mutableIntStateOf(0) }
    val projectsLoad by produceState<ProjectsLoad>(ProjectsLoad.Loading, machineId, online, projectsReload) {
        val id = machineId
        value = when {
            id == null -> ProjectsLoad.Loaded(emptyList())
            !online -> ProjectsLoad.Offline
            else -> {
                value = ProjectsLoad.Loading
                repo.projects(id).fold(
                    onSuccess = { ProjectsLoad.Loaded(it) },
                    onFailure = { ProjectsLoad.Failed(it.message?.takeIf(String::isNotBlank) ?: "Couldn't load the projects") },
                )
            }
        }
    }
    var cwd by rememberSaveable(machineId) {
        mutableStateOf(
            machineId?.let { id ->
                preselectCwd?.takeIf { it.isNotBlank() && id == preselectMachineId } ?: prefs?.folders?.get(id)
            },
        )
    }
    // Trust of a folder picked in the folder browser (listed projects carry their own).
    var browsedTrust by rememberSaveable(machineId) { mutableStateOf<Boolean?>(null) }
    val projects = (projectsLoad as? ProjectsLoad.Loaded)?.projects
    LaunchedEffect(projects) {
        if (cwd == null) projects?.maxByOrNull { it.lastUsed }?.let { cwd = it.path }
    }
    val cwdTrusted = projects?.firstOrNull { samePath(it.path, cwd) }?.trusted ?: browsedTrust

    // ---------------------------------------------------------------- settings (one agent)
    // Null until the user changes a setting here: until then the remembered ones for this project apply.
    var chosenOptions by rememberSaveable(machineId, agent, stateSaver = OptionsSaver) { mutableStateOf<RunOptions?>(null) }
    val options = (chosenOptions ?: machineId?.let { prefs?.optionsFor(it, agent, cwd) } ?: RunOptions()).validFor(agentInfo)

    // ---------------------------------------------------------------- fan-out
    val hosts = machines.map { m ->
        FanOutHost(
            machineId = m.id,
            name = m.displayName,
            online = m.online,
            agents = Agent.entries.filter { a -> m.info?.agents?.get(a)?.available == true }.toSet(),
        )
    }
    var draft by rememberSaveable(stateSaver = DraftSaver) { mutableStateOf<FanOutDraft?>(null) }
    var fanProjects by remember { mutableStateOf<Map<String, ProjectsLoad>>(emptyMap()) }
    var fanReload by remember { mutableIntStateOf(0) }
    val onlineIds = machines.filter { it.online }.map { it.id }
    // Online computers join the list; computers that went offline stay while they have runs (the start is blocked).
    LaunchedEffect(onlineIds) {
        val d = draft ?: return@LaunchedEffect
        val keep = d.computers.filter { it.machineId in onlineIds || it.total > 0 }.map { it.machineId }
        val ids = keep + onlineIds.filter { it !in keep }
        if (ids != d.computers.map { it.machineId }) draft = d.withComputers(ids)
    }
    val fanIds = draft?.computers?.map { it.machineId }.orEmpty()
    LaunchedEffect(fanOut, fanIds, onlineIds, fanReload) {
        if (!fanOut) return@LaunchedEffect
        fanIds.filter { it in onlineIds && fanProjects[it] !is ProjectsLoad.Loaded }.forEach { id ->
            launch {
                fanProjects = fanProjects + (id to ProjectsLoad.Loading)
                val load = repo.projects(id).fold(
                    onSuccess = { ProjectsLoad.Loaded(it) },
                    onFailure = { ProjectsLoad.Failed(it.message?.takeIf(String::isNotBlank) ?: "Couldn't load the projects") },
                )
                fanProjects = fanProjects + (id to load)
            }
        }
    }
    // Computers whose folder the user didn't pick follow the first one's project; trust comes from the lists.
    val primaryCwd = draft?.computers?.firstOrNull { it.folderChosen && it.cwd != null }?.cwd ?: cwd
    LaunchedEffect(fanProjects, primaryCwd) {
        val d = draft ?: return@LaunchedEffect
        var next: FanOutDraft = d
        for (c in d.computers) {
            val loaded = (fanProjects[c.machineId] as? ProjectsLoad.Loaded)?.projects ?: continue
            if (!c.folderChosen) {
                val match = matchingFolder(primaryCwd, loaded, prefs?.folders?.get(c.machineId))
                if (match != null && (!samePath(match.path, c.cwd) || match.trusted != c.trusted)) {
                    next = next.withFolder(c.machineId, match.path, match.trusted, chosen = false)
                }
            } else {
                val listed = loaded.firstOrNull { samePath(it.path, c.cwd) }
                if (listed != null && listed.trusted != c.trusted) next = next.withFolder(c.machineId, c.cwd, listed.trusted, chosen = true)
            }
        }
        if (next != d) draft = next
    }

    fun enterFanOut(on: Boolean) {
        if (on == fanOut) return
        haptics.play(HapticSignature.Tick)
        if (on && draft == null) {
            val saved = prefs?.fanOut?.let { restoredFanOut(it, hosts, prefs?.folders.orEmpty()) }
            draft = saved ?: defaultFanOut(hosts, machineId, agent, cwd).copy(
                shared = machineId?.let { id ->
                    mapOf(agent.wire to (chosenOptions ?: prefs?.optionsFor(id, agent, cwd) ?: RunOptions()))
                }.orEmpty(),
            )
        }
        fanOut = on
    }

    // ---------------------------------------------------------------- sheet state
    var browseFor by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var showAllProjects by rememberSaveable { mutableStateOf(false) }
    var prompt by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    val outcome = NewSessionStarts.outcome(startKey)
    val phase = when {
        NewSessionStarts.isRunning(startKey) -> StartPhase.Starting
        outcome is StartOutcome.Session || outcome is StartOutcome.FanOut -> StartPhase.Started
        else -> StartPhase.Idle
    }
    var problem by remember { mutableStateOf<StartProblem?>(null) }
    val listState = rememberLazyListState()
    LaunchedEffect(machineId, agent, cwd, fanOut) { problem = null }
    // Each mode starts at its top.
    var shownMode by rememberSaveable { mutableStateOf(fanOut) }
    LaunchedEffect(fanOut) {
        if (shownMode != fanOut) {
            shownMode = fanOut
            listState.scrollToItem(0)
        }
    }

    val starting = phase == StartPhase.Starting
    val startingState = rememberUpdatedState(starting)
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { value -> value != SheetValue.Hidden || !startingState.value },
    )

    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val heard = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode == Activity.RESULT_OK && !heard.isNullOrBlank()) {
            val current = prompt.text.trimEnd()
            val joined = if (current.isEmpty()) heard.replaceFirstChar { it.uppercase() } else "$current $heard"
            prompt = TextFieldValue(joined, TextRange(joined.length))
        }
    }

    fun dictate() {
        haptics.play(HapticSignature.Tick)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, if (fanOut) "What should the agents do?" else "What should ${agent.displayName} do?")
        try {
            speech.launch(intent)
        } catch (e: ActivityNotFoundException) {
            problem = StartProblem("Voice typing isn't available on this phone. Type the task instead.")
        }
    }

    /** "Full auto" asks for the device credential first. */
    fun confirmFullAuto(forAgent: Agent, apply: () -> Unit) {
        scope.launch {
            val confirmed = SecureConfirm.confirm(
                context,
                "Turn on Full auto?",
                "${forAgent.displayName} will edit files and run commands without asking you first",
            )
            if (confirmed) {
                apply()
                haptics.play(HapticSignature.Armed)
            }
        }
    }

    fun changeOptions(next: RunOptions) {
        haptics.play(HapticSignature.Tick)
        chosenOptions = next
    }

    val promptText = prompt.text.trim()
    val agentAvailable = agentInfo?.available ?: online
    val singleBlocker: String? = when {
        machine == null -> null
        !online -> "${machine.displayName} is offline"
        !agentAvailable -> "${agentProductName(agent)} isn't available on ${machine.displayName}"
        cwd == null -> "Choose a project folder"
        else -> null
    }
    val currentDraft = draft
    val fanBlocker = if (currentDraft == null) "Add at least two runs" else fanOutBlocker(currentDraft, hosts)
    val blocker = if (fanOut) fanBlocker else singleBlocker
    val canStart = (if (fanOut) currentDraft != null else machine != null) && blocker == null &&
        promptText.isNotEmpty() && phase == StartPhase.Idle

    fun startOne() {
        val target = machine ?: return
        val dir = cwd ?: return
        if (!canStart || !NewSessionStarts.begin(startKey)) return
        haptics.play(HapticSignature.Press)
        problem = null
        val key = startKey
        val chosenAgent = agent
        val chosen = options
        val params = StartParams(
            agent = chosenAgent,
            cwd = dir,
            prompt = promptText,
            model = chosen.model,
            mode = chosen.mode,
            effort = chosen.effort,
            ultracode = if (chosen.ultracode) true else null,
        )
        val targetName = target.displayName
        requestScope.launch {
            var result: StartOutcome = StartOutcome.Failed(StartProblem("Couldn't start the session."))
            try {
                result = repo.startSession(target.id, params).fold(
                    onSuccess = { session ->
                        prefsStore.update { it.withSingleStart(target.id, chosenAgent, dir, chosen) }
                        StartOutcome.Session(target.id, session.id)
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        StartOutcome.Failed(describeStartError(error, chosenAgent, targetName))
                    },
                )
            } finally {
                NewSessionStarts.finish(key, result)
            }
        }
    }

    fun startFanOut() {
        val d = draft ?: return
        if (!canStart || !NewSessionStarts.begin(startKey)) return
        haptics.play(HapticSignature.Press)
        problem = null
        val key = startKey
        val text = promptText
        val targets = d.targets { id, a -> machines.firstOrNull { it.id == id }?.info?.agents?.get(a) }
        val names = machines.associate { it.id to it.displayName }
        requestScope.launch {
            var result: StartOutcome = StartOutcome.Failed(StartProblem("Couldn't start the fan-out."))
            try {
                result = repo.startFanOut(text, targets, d.isolate).fold(
                    onSuccess = { started ->
                        // Recorded whatever happens to the sheet: the fan-out screen needs the prompt and the runs
                        // that didn't start (to retry them).
                        val sharing = targets.groupingBy { it.machineId to it.cwd.trim().trimEnd('/') }.eachCount()
                        fanOutStore.recordLaunch(
                            savedLaunch(
                                prompt = text,
                                result = started,
                                machineName = { names[it] ?: "Computer" },
                                worktree = { i ->
                                    val t = targets.getOrNull(i)
                                    t != null && d.isolate && (sharing[t.machineId to t.cwd.trim().trimEnd('/')] ?: 0) > 1
                                },
                                now = System.currentTimeMillis(),
                            ),
                        )
                        prefsStore.update {
                            it.withFanOutStart(
                                runs = d.computers.flatMap { c -> Agent.entries.map { a -> SavedRunCount(c.machineId, a, c.count(a)) } },
                                folders = d.computers.mapNotNull { c -> c.cwd?.let { c.machineId to it } }.toMap(),
                                isolate = d.isolate,
                                sameSettings = d.sameSettings,
                                shared = d.shared,
                            )
                        }
                        val first = started.started.firstOrNull()
                        val firstSession = first?.session
                        if (first == null || firstSession == null) {
                            StartOutcome.Failed(
                                StartProblem(
                                    noneStartedMessage(
                                        started.runs.map { r -> RunFailure(r.target.agent, names[r.target.machineId] ?: "Computer", r.error) },
                                    ),
                                ),
                            )
                        } else {
                            StartOutcome.FanOut(started.groupId, first.target.machineId, firstSession.id)
                        }
                    },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        StartOutcome.Failed(StartProblem(error.message?.takeIf { it.isNotBlank() } ?: "Couldn't start the fan-out."))
                    },
                )
            } finally {
                NewSessionStarts.finish(key, result)
            }
        }
    }

    // The outcome of this sheet's start, also when it arrives after the sheet was recreated: open what started, or
    // say why nothing did. Claimed once, so a recreated sheet never opens it twice.
    val latestOnStarted by rememberUpdatedState(onStarted)
    val latestOnStartedFanOut by rememberUpdatedState(onStartedFanOut)
    LaunchedEffect(outcome) {
        when (val claimed = NewSessionStarts.claim(startKey) ?: return@LaunchedEffect) {
            is StartOutcome.Failed -> {
                NewSessionStarts.clear(startKey)
                problem = claimed.problem
                haptics.play(HapticSignature.Alarm)
            }
            is StartOutcome.Session, is StartOutcome.FanOut -> {
                try {
                    sheetState.hide()
                } catch (e: CancellationException) {
                    // The sheet is being recreated: the new one opens it. Otherwise only the slide was interrupted.
                    if (!currentCoroutineContext().isActive) {
                        NewSessionStarts.unclaim(startKey)
                        throw e
                    }
                }
                when (claimed) {
                    is StartOutcome.Session -> latestOnStarted(claimed.machineId, claimed.sessionId)
                    is StartOutcome.FanOut -> latestOnStartedFanOut?.invoke(claimed.groupId)
                        ?: latestOnStarted(claimed.firstMachineId, claimed.firstSessionId)
                    is StartOutcome.Failed -> Unit
                }
            }
        }
    }

    val browsing = browseFor?.let { id -> machines.firstOrNull { it.id == id } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = !starting,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = browsing == null && !starting,
            shouldDismissOnClickOutside = true,
        ),
    ) {
        AnimatedContent(
            targetState = browsing != null,
            transitionSpec = {
                val forward = targetState
                (slideInHorizontally { w -> if (forward) w / 5 else -w / 5 } + fadeIn()) togetherWith
                    (slideOutHorizontally { w -> if (forward) -w / 5 else w / 5 } + fadeOut()) using
                    SizeTransform(clip = true)
            },
            label = "new session page",
        ) { showBrowser ->
            val browsed = browsing
            if (showBrowser && browsed != null) {
                val start = if (fanOut) draft?.computer(browsed.id)?.cwd else cwd
                FolderBrowser(
                    machineId = browsed.id,
                    machineName = browsed.displayName,
                    startPath = start?.let(::parentPath),
                    onPick = { path, trusted ->
                        if (fanOut) {
                            draft = draft?.withFolder(browsed.id, path, trusted, chosen = true)
                        } else {
                            cwd = path
                            browsedTrust = trusted
                        }
                        browseFor = null
                    },
                    onClose = { browseFor = null },
                )
            } else if (machines.isEmpty()) {
                NoComputers(onClose = onDismiss)
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        if (fanOut) "Fan out" else "New session",
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier
                            .padding(horizontal = 24.dp)
                            .padding(bottom = 8.dp)
                            .semantics { heading() },
                    )
                    ModeSwitch(
                        fanOut = fanOut,
                        enabled = !starting,
                        onSelect = ::enterFanOut,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        contentPadding = PaddingValues(bottom = 12.dp),
                    ) {
                        val d = draft
                        if (fanOut && d != null) {
                            fanOutItems(
                                draft = d,
                                machines = machines,
                                projects = fanProjects,
                                enabled = !starting,
                                actions = FanOutSetupActions(
                                    onDraft = { draft = it },
                                    onBrowse = { id ->
                                        haptics.play(HapticSignature.Tick)
                                        browseFor = id
                                    },
                                    onReloadProjects = { id ->
                                        fanProjects = fanProjects - id
                                        fanReload++
                                    },
                                    confirmFullAuto = ::confirmFullAuto,
                                ),
                            )
                        } else {
                            singleItems(
                                machines = machines,
                                machineId = machineId,
                                machine = machine,
                                agent = agent,
                                agents = agents,
                                options = options,
                                starting = starting,
                                projectsLoad = projectsLoad,
                                cwd = cwd,
                                cwdTrusted = cwdTrusted,
                                query = query,
                                showAllProjects = showAllProjects,
                                onMachine = { id ->
                                    if (id != machineId) {
                                        haptics.play(HapticSignature.Tick)
                                        machineId = id
                                        query = ""
                                        showAllProjects = false
                                    }
                                },
                                onAgent = { picked ->
                                    haptics.play(HapticSignature.Tick)
                                    agent = picked
                                },
                                onOptions = ::changeOptions,
                                onMode = { choice ->
                                    if (isFullAuto(choice.id, choice.label) && !isFullAuto(options.mode)) {
                                        confirmFullAuto(agent) { chosenOptions = options.copy(mode = choice.id) }
                                    } else {
                                        changeOptions(options.copy(mode = choice.id))
                                    }
                                },
                                onQuery = { query = it },
                                onShowAll = {
                                    haptics.play(HapticSignature.Tick)
                                    showAllProjects = true
                                },
                                onFolder = { path ->
                                    if (path != cwd) haptics.play(HapticSignature.Tick)
                                    cwd = path
                                    browsedTrust = null
                                },
                                onBrowse = {
                                    haptics.play(HapticSignature.Tick)
                                    browseFor = machineId
                                },
                                onRetryProjects = { projectsReload++ },
                            )
                        }
                    }
                    Composer(
                        prompt = prompt,
                        onPromptChange = { value ->
                            if (problem != null && value.text != prompt.text) problem = null
                            prompt = value
                        },
                        placeholder = if (fanOut) "What should the agents do?" else "What should ${agent.displayName} do?",
                        summary = if (fanOut) {
                            currentDraft?.let { d -> fanOutSummary(d) { id -> machines.firstOrNull { it.id == id }?.displayName ?: "a computer" } }.orEmpty()
                        } else {
                            listOfNotNull(
                                agentProductName(agent),
                                options.effort?.let(::effortPhrase) ?: effectiveEffort(null, agentInfo)?.let(::effortPhrase),
                                if (options.ultracode) "Ultracode" else null,
                                cwd?.let(::folderName),
                                machine?.displayName,
                            ).joinToString(" · ")
                        },
                        blocker = blocker,
                        problem = problem,
                        canStart = canStart,
                        busy = phase != StartPhase.Idle,
                        startLabel = if (fanOut) currentDraft?.totalRuns?.takeIf { it >= 2 }?.let { "Start $it runs" } ?: "Start runs" else "Start",
                        onMic = ::dictate,
                        onStart = { if (fanOut) startFanOut() else startOne() },
                    )
                }
            }
        }
    }
}

private fun defaultMachineId(machines: List<MachineState>, preselect: String?, remembered: String?): String? {
    machines.firstOrNull { it.id == preselect }?.let { return it.id }
    machines.firstOrNull { it.id == remembered && it.online }?.let { return it.id }
    return (machines.firstOrNull { it.online } ?: machines.firstOrNull())?.id
}

// ------------------------------------------------------------------------------- one agent

private fun LazyListScope.singleItems(
    machines: List<MachineState>,
    machineId: String?,
    machine: MachineState?,
    agent: Agent,
    agents: MachineAgents?,
    options: RunOptions,
    starting: Boolean,
    projectsLoad: ProjectsLoad,
    cwd: String?,
    cwdTrusted: Boolean?,
    query: String,
    showAllProjects: Boolean,
    onMachine: (String) -> Unit,
    onAgent: (Agent) -> Unit,
    onOptions: (RunOptions) -> Unit,
    onMode: (MenuChoice) -> Unit,
    onQuery: (String) -> Unit,
    onShowAll: () -> Unit,
    onFolder: (String) -> Unit,
    onBrowse: () -> Unit,
    onRetryProjects: () -> Unit,
) {
    val machineName = machine?.displayName ?: "this computer"
    item(key = "computer-label") { FieldLabel("Computer") }
    item(key = "computers") {
        MachineChips(machines = machines, selectedId = machineId, enabled = !starting, onSelect = onMachine)
    }
    item(key = "agent-label") { FieldLabel("Agent") }
    item(key = "agent") {
        AgentPicker(
            selected = agent,
            agents = agents,
            machineName = machineName,
            enabled = !starting,
            onSelect = onAgent,
        )
    }
    val info = agents?.get(agent)
    if (info != null && info.available) {
        item(key = "agent-options:${agent.wire}") {
            AgentOptions(
                agent = agent,
                info = info,
                options = options,
                enabled = !starting,
                onModel = { onOptions(options.copy(model = it)) },
                onEffort = { onOptions(options.copy(effort = it)) },
                onMode = onMode,
                onUltracode = { onOptions(options.copy(ultracode = it)) },
                ultracodeShape = RoundedCornerShape(20.dp),
                // Chips line up with the agent buttons above; the Ultracode card with the project cards below.
                chipsPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier.padding(horizontal = 16.dp).padding(top = 12.dp).animateItem(),
            )
        }
    }
    item(key = "project-label") { FieldLabel("Project") }
    projectItems(
        load = projectsLoad,
        machineName = machineName,
        cwd = cwd,
        query = query,
        onQuery = onQuery,
        showAll = showAllProjects,
        onShowAll = onShowAll,
        onSelect = onFolder,
        onBrowse = onBrowse,
        onRetry = onRetryProjects,
        canBrowse = machine?.online == true,
    )
    if (agent == Agent.Claude && cwdTrusted == false && cwd != null) {
        item(key = "trust:$cwd") {
            TrustWarning(cwd, Modifier.padding(horizontal = 16.dp).padding(top = 10.dp).animateItem())
        }
    }
}

/** One agent or a fan-out, as a connected pair of toggle buttons. */
@Composable
private fun ModeSwitch(fanOut: Boolean, enabled: Boolean, onSelect: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    data class Mode(val fanOut: Boolean, val label: String, val icon: ImageVector)
    val modes = listOf(Mode(false, "One agent", Icons.Rounded.Person), Mode(true, "Fan out", Icons.AutoMirrored.Rounded.CallSplit))
    ButtonGroup(
        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
    ) {
        modes.forEachIndexed { index, mode ->
            customItem(
                buttonGroupContent = {
                    val interaction = remember { MutableInteractionSource() }
                    ToggleButton(
                        checked = fanOut == mode.fanOut,
                        onCheckedChange = { onSelect(mode.fanOut) },
                        enabled = enabled,
                        shapes = if (index == 0) ButtonGroupDefaults.connectedLeadingButtonShapes()
                        else ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        interactionSource = interaction,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .animateWidth(interaction),
                    ) {
                        Icon(if (fanOut == mode.fanOut) Icons.Rounded.Check else mode.icon, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(mode.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                menuContent = { menuState ->
                    DropdownMenuItem(
                        text = { Text(mode.label) },
                        onClick = {
                            onSelect(mode.fanOut)
                            menuState.dismiss()
                        },
                    )
                },
            )
        }
    }
}

@Composable
private fun MachineChips(
    machines: List<MachineState>,
    selectedId: String?,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(machines, key = { it.id }) { m ->
            val selected = m.id == selectedId
            FilterChip(
                selected = selected,
                onClick = { onSelect(m.id) },
                enabled = enabled && m.online,
                label = {
                    Text(
                        if (m.online) m.displayName else "${m.displayName} · offline",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                leadingIcon = {
                    Icon(
                        if (selected) Icons.Rounded.Check else osIcon(m.info?.os ?: m.machine.os),
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                },
                modifier = Modifier.heightIn(min = 40.dp).animateItem(),
            )
        }
    }
}

@Composable
private fun AgentPicker(
    selected: Agent,
    agents: MachineAgents?,
    machineName: String,
    enabled: Boolean,
    onSelect: (Agent) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val entries = Agent.entries
    // Large text: names may take two lines and the check steps aside (the colour and TalkBack say which is chosen).
    val bigFont = LocalDensity.current.fontScale >= 1.3f
    Column(Modifier.padding(horizontal = 24.dp)) {
        ButtonGroup(
            overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
        ) {
            entries.forEachIndexed { index, a ->
                val available = agents?.get(a)?.available ?: true
                customItem(
                    buttonGroupContent = {
                        val interaction = remember { MutableInteractionSource() }
                        ToggleButton(
                            checked = selected == a,
                            onCheckedChange = { if (selected != a) onSelect(a) },
                            enabled = enabled && available,
                            shapes = if (index == 0) ButtonGroupDefaults.connectedLeadingButtonShapes()
                            else ButtonGroupDefaults.connectedTrailingButtonShapes(),
                            colors = ToggleButtonColors(
                                containerColor = cs.surfaceContainerHighest,
                                contentColor = cs.onSurface,
                                disabledContainerColor = cs.onSurface.copy(alpha = 0.08f),
                                disabledContentColor = cs.onSurface.copy(alpha = 0.38f),
                                // The agent's own colour when selected; its avatar keeps its container tint on top.
                                checkedContainerColor = baton.agent(a),
                                checkedContentColor = if (baton.agent(a).luminance() > 0.179f) Color.Black else Color.White,
                            ),
                            interactionSource = interaction,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 56.dp)
                                .animateWidth(interaction),
                        ) {
                            AgentAvatar(a, size = 24.dp)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                agentProductName(a),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (selected == a && !bigFont) {
                                Spacer(Modifier.width(6.dp))
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                    },
                    menuContent = { menuState ->
                        DropdownMenuItem(
                            text = { Text(agentProductName(a)) },
                            enabled = enabled && available,
                            trailingIcon = if (selected == a) {
                                { Icon(Icons.Rounded.Check, contentDescription = "Selected") }
                            } else null,
                            onClick = {
                                if (selected != a) onSelect(a)
                                menuState.dismiss()
                            },
                        )
                    },
                )
            }
        }
        entries.forEach { a ->
            val info = agents?.get(a)
            if (info != null && !info.available) {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Rounded.Info, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${agentProductName(a)}: " + (info.error?.takeIf { it.isNotBlank() } ?: "not installed on $machineName"),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun LazyListScope.projectItems(
    load: ProjectsLoad,
    machineName: String,
    cwd: String?,
    query: String,
    onQuery: (String) -> Unit,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onSelect: (String) -> Unit,
    onBrowse: () -> Unit,
    onRetry: () -> Unit,
    canBrowse: Boolean,
) {
    when (load) {
        ProjectsLoad.Loading -> item(key = "projects-loading") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp).animateItem(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LoadingIndicator(Modifier.size(32.dp))
                Spacer(Modifier.width(12.dp))
                Text("Loading projects…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        ProjectsLoad.Offline -> item(key = "projects-offline") {
            Text(
                "Projects show up here when $machineName is online.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).animateItem(),
            )
        }
        is ProjectsLoad.Failed -> item(key = "projects-failed") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp).animateItem()) {
                Text(load.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Try again")
                }
            }
        }
        is ProjectsLoad.Loaded -> Unit
    }

    val projects = (load as? ProjectsLoad.Loaded)?.projects.orEmpty()
    if (projects.size > SearchThreshold) {
        item(key = "projects-search") {
            OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                placeholder = { Text("Search projects") },
                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    { IconButton(onClick = { onQuery("") }) { Icon(Icons.Rounded.Close, contentDescription = "Clear search") } }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, bottom = 8.dp)
                    .animateItem(),
            )
        }
    }
    val filtered = filterProjects(projects, query)
    val visible = if (query.isNotBlank()) filtered else visibleProjects(filtered, cwd, showAll, ProjectsShown)
    val custom = cwd?.takeIf { path -> projects.none { samePath(it.path, path) } }
    val count = (if (custom != null) 1 else 0) + visible.size + 1
    var index = 0

    if (custom != null) {
        val shapeIndex = index++
        item(key = "folder:$custom") {
            ProjectRow(
                name = folderName(custom),
                path = custom,
                meta = "Chosen folder",
                selected = true,
                shape = groupedItemShape(shapeIndex, count),
                onSelect = { onSelect(custom) },
                modifier = Modifier.padding(horizontal = 16.dp).animateItem(),
            )
        }
    }
    val offset = index
    itemsIndexed(visible, key = { _, p -> "project:${p.path}" }) { i, p ->
        ProjectRow(
            name = p.name.ifBlank { folderName(p.path) },
            path = p.path,
            meta = listOfNotNull(
                p.sessionCount.takeIf { it > 0 }?.let { plural(it, "chat") },
                relativeTime(p.lastUsed).takeIf { it.isNotEmpty() },
                if (p.trusted == false) "not trusted" else null,
            ).joinToString(" · ").ifEmpty { null },
            selected = samePath(p.path, cwd),
            shape = groupedItemShape(offset + i, count),
            onSelect = { onSelect(p.path) },
            modifier = Modifier.padding(horizontal = 16.dp).animateItem(),
        )
    }
    item(key = "browse") {
        SegmentedRow(
            shape = groupedItemShape(count - 1, count),
            title = "Browse folders…",
            summary = if (canBrowse) "Pick any folder on $machineName" else "Available when $machineName is online",
            icon = Icons.Rounded.CreateNewFolder,
            enabled = canBrowse,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            interaction = Modifier.clickable(enabled = canBrowse, role = Role.Button, onClick = onBrowse),
            modifier = Modifier.padding(horizontal = 16.dp).animateItem(),
        )
    }
    if (load is ProjectsLoad.Loaded && projects.isEmpty()) {
        item(key = "projects-empty") {
            Text(
                "No recent projects on $machineName yet. Browse to the folder you want to work in.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).animateItem(),
            )
        }
    } else if (query.isNotBlank() && filtered.isEmpty()) {
        item(key = "projects-no-match") {
            Text(
                "No projects match “$query”.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).animateItem(),
            )
        }
    } else if (!showAll && query.isBlank() && filtered.size > ProjectsShown) {
        item(key = "projects-more") {
            TextButton(
                onClick = onShowAll,
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.padding(horizontal = 16.dp).heightIn(min = 48.dp).animateItem(),
            ) {
                Text("Show all ${filtered.size} projects")
            }
        }
    }
}

@Composable
private fun ProjectRow(
    name: String,
    path: String,
    meta: String?,
    selected: Boolean,
    shape: Shape,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    SegmentedRow(
        shape = shape,
        title = name,
        summary = listOfNotNull(shortPath(path), meta).joinToString(" · "),
        icon = if (selected) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
        accent = if (selected) cs.primary else null,
        containerColor = if (selected) cs.secondaryContainer else cs.surfaceContainerHigh,
        interaction = Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        trailing = if (selected) {
            { Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = cs.primary) }
        } else null,
        modifier = modifier,
    )
}

@Composable
private fun Composer(
    prompt: TextFieldValue,
    onPromptChange: (TextFieldValue) -> Unit,
    placeholder: String,
    summary: String,
    blocker: String?,
    problem: StartProblem?,
    canStart: Boolean,
    busy: Boolean,
    startLabel: String,
    onMic: () -> Unit,
    onStart: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 4.dp, bottom = 12.dp),
    ) {
        OutlinedTextField(
            value = prompt,
            onValueChange = onPromptChange,
            placeholder = { Text(placeholder) },
            trailingIcon = {
                IconButton(onClick = onMic, enabled = !busy) {
                    Icon(Icons.Rounded.Mic, contentDescription = "Dictate the task")
                }
            },
            minLines = 2,
            maxLines = 6,
            enabled = !busy,
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth(),
        )
        AnimatedVisibility(
            visible = problem != null,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            val shown = problem
            if (shown != null) {
                Column(Modifier.padding(top = 10.dp).semantics { liveRegion = LiveRegionMode.Assertive }) {
                    Row(verticalAlignment = Alignment.Top) {
                        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = cs.error, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(shown.message, style = MaterialTheme.typography.bodyMedium, color = cs.error)
                    }
                    shown.command?.let { command ->
                        Spacer(Modifier.height(8.dp))
                        CommandChip(command)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                blocker ?: summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (blocker != null) cs.tertiary else cs.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            val height = ButtonDefaults.MediumContainerHeight
            Button(
                onClick = { if (!busy) onStart() },
                enabled = canStart || busy,
                shapes = ButtonDefaults.shapesFor(height),
                contentPadding = ButtonDefaults.contentPaddingFor(height),
                modifier = Modifier.heightIn(min = height),
            ) {
                if (busy) {
                    LoadingIndicator(Modifier.size(24.dp), color = cs.onPrimary)
                    Spacer(Modifier.width(10.dp))
                    Text("Starting…", style = ButtonDefaults.textStyleFor(height))
                } else {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
                    Spacer(Modifier.width(10.dp))
                    Text(startLabel, style = ButtonDefaults.textStyleFor(height), maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun NoComputers(onClose: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ShapeCluster(extent = 150.dp)
        Spacer(Modifier.height(16.dp))
        Text("No computers yet", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            "Pair a computer on the Computers tab, then start Claude Code and Codex sessions on it from here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        FilledTonalButton(onClick = onClose, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Close")
        }
    }
}
