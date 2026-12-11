package com.homycdev.baton.ui.screens.newsession

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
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
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenu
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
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
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.plural
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.screens.machines.CommandChip
import com.homycdev.baton.ui.screens.machines.SegmentedRow
import com.homycdev.baton.ui.screens.machines.ShapeCluster
import com.homycdev.baton.ui.screens.machines.agentProductName
import com.homycdev.baton.ui.screens.machines.osIcon
import com.homycdev.baton.ui.theme.LocalBatonColors
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private sealed interface ProjectsLoad {
    data object Loading : ProjectsLoad
    data object Offline : ProjectsLoad
    data class Loaded(val projects: List<Project>) : ProjectsLoad
    data class Failed(val message: String) : ProjectsLoad
}

private enum class StartPhase { Idle, Starting, Started }

/** One entry of a model / mode / effort menu. [id] null = the agent's default. */
private data class Choice(val id: String?, val label: String, val description: String? = null)

private const val ProjectsShown = 5
private const val SearchThreshold = 6

/**
 * Start a new Claude Code or Codex session: computer, agent, project folder (recent projects or a
 * folder browser), model / mode / effort, and the first prompt (typed or dictated).
 *
 * [preselectCwd] (with [preselectMachineId]) opens the sheet on that project folder, e.g. from a
 * project's "+" on the computer screen.
 */
@Composable
fun NewSessionSheet(
    preselectMachineId: String?,
    onDismiss: () -> Unit,
    onStarted: (machineId: String, sessionId: String) -> Unit,
    preselectCwd: String? = null,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val machines by repo.machines.collectAsStateWithLifecycle()

    // ---------------------------------------------------------------- computer + agent
    var machineId by rememberSaveable { mutableStateOf(defaultMachineId(machines, preselectMachineId)) }
    val machineIds = machines.map { it.id }
    LaunchedEffect(machineIds) {
        if (machineId == null || machineId !in machineIds) machineId = defaultMachineId(machines, preselectMachineId)
    }
    val machine = machines.firstOrNull { it.id == machineId }
    val online = machine?.online == true
    val agents = machine?.info?.agents

    var agent by rememberSaveable { mutableStateOf(NewSessionMemory.agent ?: Agent.Claude) }
    LaunchedEffect(machineId, agents) {
        val known = agents ?: return@LaunchedEffect
        if (!known[agent].available) Agent.entries.firstOrNull { known[it].available }?.let { agent = it }
    }

    // ---------------------------------------------------------------- options (validated on read)
    val remembered = remember(machineId, agent) { machineId?.let { NewSessionMemory.options(it, agent) } }
    var model by rememberSaveable(machineId, agent) { mutableStateOf(remembered?.model) }
    var mode by rememberSaveable(machineId, agent) { mutableStateOf(remembered?.mode) }
    var effort by rememberSaveable(machineId, agent) { mutableStateOf(remembered?.effort) }
    val agentInfo = agents?.get(agent)
    val models = agentInfo?.models.orEmpty()
    val modes = agentInfo?.modes.orEmpty()
    val efforts = agentInfo?.efforts.orEmpty()
    val chosenModel = model?.takeIf { id -> models.any { it.id == id } }
    val chosenMode = mode?.takeIf { id -> modes.any { it.id == id } }
    val chosenEffort = effort?.takeIf { it in efforts }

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
                preselectCwd?.takeIf { it.isNotBlank() && id == preselectMachineId } ?: NewSessionMemory.folders[id]
            },
        )
    }
    val projects = (projectsLoad as? ProjectsLoad.Loaded)?.projects
    LaunchedEffect(projects) {
        if (cwd == null) projects?.maxByOrNull { it.lastUsed }?.let { cwd = it.path }
    }

    // ---------------------------------------------------------------- sheet state
    var browsing by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var showAllProjects by rememberSaveable { mutableStateOf(false) }
    var prompt by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    var phase by remember { mutableStateOf(StartPhase.Idle) }
    var problem by remember { mutableStateOf<StartProblem?>(null) }
    val listState = rememberLazyListState()
    LaunchedEffect(machineId, agent, cwd) { problem = null }

    val starting = phase == StartPhase.Starting
    val startingState = rememberUpdatedState(starting)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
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
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "What should ${agent.displayName} do?")
        try {
            speech.launch(intent)
        } catch (e: ActivityNotFoundException) {
            problem = StartProblem("Voice typing isn't available on this phone. Type the task instead.")
        }
    }

    val promptText = prompt.text.trim()
    val agentAvailable = agentInfo?.available ?: online
    val blocker: String? = when {
        machine == null -> null
        !online -> "${machine.displayName} is offline"
        !agentAvailable -> "${agentProductName(agent)} isn't available on ${machine.displayName}"
        cwd == null -> "Choose a project folder"
        else -> null
    }
    val canStart = machine != null && blocker == null && promptText.isNotEmpty() && phase == StartPhase.Idle

    fun start() {
        val target = machine ?: return
        val dir = cwd ?: return
        if (!canStart) return
        haptics.play(HapticSignature.Press)
        phase = StartPhase.Starting
        problem = null
        val chosenAgent = agent
        val params = StartParams(
            agent = chosenAgent,
            cwd = dir,
            prompt = promptText,
            model = chosenModel,
            mode = chosenMode,
            effort = chosenEffort,
        )
        scope.launch {
            repo.startSession(target.id, params).fold(
                onSuccess = { session ->
                    NewSessionMemory.remember(target.id, chosenAgent, dir, chosenModel, chosenMode, chosenEffort)
                    phase = StartPhase.Started
                    try {
                        sheetState.hide()
                    } catch (e: CancellationException) {
                        // Interrupted while sliding away: the session exists, open it anyway.
                    }
                    onStarted(target.id, session.id)
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    phase = StartPhase.Idle
                    problem = describeStartError(error, chosenAgent, target.displayName)
                    haptics.play(HapticSignature.Alarm)
                },
            )
        }
    }

    fun pickMode(choice: Choice) {
        val id = choice.id
        if (isFullAuto(id, choice.label) && !isFullAuto(chosenMode)) {
            scope.launch {
                val confirmed = SecureConfirm.confirm(
                    context,
                    "Turn on Full auto?",
                    "${agent.displayName} will edit files and run commands without asking you first",
                )
                if (confirmed) {
                    mode = id
                    haptics.play(HapticSignature.Armed)
                }
            }
        } else {
            haptics.play(HapticSignature.Tick)
            mode = id
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetGesturesEnabled = !starting,
        properties = ModalBottomSheetProperties(
            shouldDismissOnBackPress = !browsing && !starting,
            shouldDismissOnClickOutside = true,
        ),
    ) {
        AnimatedContent(
            targetState = browsing && machine != null,
            transitionSpec = {
                val forward = targetState
                (slideInHorizontally { w -> if (forward) w / 5 else -w / 5 } + fadeIn()) togetherWith
                    (slideOutHorizontally { w -> if (forward) -w / 5 else w / 5 } + fadeOut()) using
                    SizeTransform(clip = true)
            },
            label = "new session page",
        ) { showBrowser ->
            if (showBrowser && machine != null) {
                FolderBrowser(
                    machineId = machine.id,
                    machineName = machine.displayName,
                    startPath = cwd?.let(::parentPath),
                    onPick = { path ->
                        cwd = path
                        browsing = false
                    },
                    onClose = { browsing = false },
                )
            } else if (machines.isEmpty()) {
                NoComputers(onClose = onDismiss)
            } else {
                Column(Modifier.fillMaxWidth()) {
                    Text(
                        "New session",
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier
                            .padding(horizontal = 24.dp)
                            .padding(bottom = 4.dp)
                            .semantics { heading() },
                    )
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        contentPadding = PaddingValues(bottom = 12.dp),
                    ) {
                        item(key = "computer-label") { FieldLabel("Computer") }
                        item(key = "computers") {
                            MachineChips(
                                machines = machines,
                                selectedId = machineId,
                                enabled = !starting,
                                onSelect = { id ->
                                    if (id != machineId) {
                                        haptics.play(HapticSignature.Tick)
                                        machineId = id
                                        query = ""
                                        showAllProjects = false
                                    }
                                },
                            )
                        }
                        item(key = "agent-label") { FieldLabel("Agent") }
                        item(key = "agent") {
                            AgentPicker(
                                selected = agent,
                                agents = agents,
                                machineName = machine?.displayName ?: "this computer",
                                enabled = !starting,
                                onSelect = { picked ->
                                    haptics.play(HapticSignature.Tick)
                                    agent = picked
                                },
                            )
                        }
                        item(key = "project-label") { FieldLabel("Project") }
                        projectItems(
                            load = projectsLoad,
                            machineName = machine?.displayName ?: "this computer",
                            cwd = cwd,
                            query = query,
                            onQuery = { query = it },
                            showAll = showAllProjects,
                            onShowAll = {
                                haptics.play(HapticSignature.Tick)
                                showAllProjects = true
                            },
                            onSelect = { path ->
                                if (path != cwd) haptics.play(HapticSignature.Tick)
                                cwd = path
                            },
                            onBrowse = {
                                haptics.play(HapticSignature.Tick)
                                browsing = true
                            },
                            onRetry = { projectsReload++ },
                            canBrowse = online,
                        )
                        if (models.isNotEmpty() || modes.isNotEmpty() || efforts.isNotEmpty()) {
                            item(key = "options-label") { FieldLabel("Options") }
                            item(key = "options") {
                                OptionsGroup(
                                    models = withDefault(models.map { Choice(if (it.isDefault == true) null else it.id, it.label.ifBlank { it.id }, it.description) }),
                                    modes = withDefault(modes.map { Choice(if (it.isDefault == true) null else it.id, it.label.ifBlank { it.id }, it.description) }),
                                    efforts = if (efforts.isEmpty()) emptyList() else withDefault(efforts.map { Choice(it, effortLabel(it)) }),
                                    model = chosenModel,
                                    mode = chosenMode,
                                    effort = chosenEffort,
                                    enabled = !starting,
                                    onModel = { choice ->
                                        haptics.play(HapticSignature.Tick)
                                        model = choice.id
                                    },
                                    onMode = ::pickMode,
                                    onEffort = { choice ->
                                        haptics.play(HapticSignature.Tick)
                                        effort = choice.id
                                    },
                                )
                            }
                        }
                    }
                    Composer(
                        prompt = prompt,
                        onPromptChange = { value ->
                            if (problem != null && value.text != prompt.text) problem = null
                            prompt = value
                        },
                        agent = agent,
                        summary = listOfNotNull(
                            agentProductName(agent),
                            cwd?.let(::folderName),
                            machine?.displayName,
                        ).joinToString(" · "),
                        blocker = blocker,
                        problem = problem,
                        canStart = canStart,
                        busy = phase != StartPhase.Idle,
                        onMic = ::dictate,
                        onStart = ::start,
                    )
                }
            }
        }
    }
}

/** Adds a "Default" entry (send nothing, the agent decides) unless one of the choices is the default. */
private fun withDefault(choices: List<Choice>): List<Choice> =
    if (choices.isEmpty() || choices.any { it.id == null }) choices
    else listOf(Choice(null, "Default", "The agent's own setting")) + choices

private fun defaultMachineId(machines: List<MachineState>, preselect: String?): String? {
    machines.firstOrNull { it.id == preselect }?.let { return it.id }
    machines.firstOrNull { it.id == NewSessionMemory.machineId && it.online }?.let { return it.id }
    return (machines.firstOrNull { it.online } ?: machines.firstOrNull())?.id
}

// ------------------------------------------------------------------------------- sections

@Composable
private fun FieldLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp)
            .semantics { heading() },
    )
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
                            Text(agentProductName(a), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (selected == a) {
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
private fun OptionsGroup(
    models: List<Choice>,
    modes: List<Choice>,
    efforts: List<Choice>,
    model: String?,
    mode: String?,
    effort: String?,
    enabled: Boolean,
    onModel: (Choice) -> Unit,
    onMode: (Choice) -> Unit,
    onEffort: (Choice) -> Unit,
) {
    val rows = buildList<@Composable (Shape) -> Unit> {
        if (models.isNotEmpty()) add { shape ->
            OptionRow(shape, "Model", Icons.Rounded.Memory, models, model, enabled, onModel)
        }
        if (modes.isNotEmpty()) add { shape ->
            OptionRow(shape, "Permissions", Icons.Rounded.Shield, modes, mode, enabled, onMode, warn = isFullAuto(mode))
        }
        if (efforts.isNotEmpty()) add { shape ->
            OptionRow(shape, "Reasoning effort", Icons.Rounded.Psychology, efforts, effort, enabled, onEffort)
        }
    }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        rows.forEachIndexed { index, row -> row(groupedItemShape(index, rows.size)) }
    }
}

@Composable
private fun OptionRow(
    shape: Shape,
    title: String,
    icon: ImageVector,
    choices: List<Choice>,
    selectedId: String?,
    enabled: Boolean,
    onPick: (Choice) -> Unit,
    warn: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    val current = choices.firstOrNull { it.id == selectedId } ?: choices.firstOrNull { it.id == null }
    val currentLabel = current?.label ?: "Default"
    Box {
        SegmentedRow(
            shape = shape,
            title = title,
            summary = if (warn) "$currentLabel · runs everything without asking" else currentLabel,
            icon = if (warn) Icons.Rounded.Warning else icon,
            accent = if (warn) cs.error else null,
            enabled = enabled,
            containerColor = if (warn) cs.errorContainer.copy(alpha = 0.45f) else cs.surfaceContainerHigh,
            interaction = Modifier.clickable(enabled = enabled, role = Role.DropdownList, onClick = { expanded = true }),
            trailing = { Icon(Icons.Rounded.UnfoldMore, contentDescription = null, tint = cs.onSurfaceVariant) },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            choices.forEach { choice ->
                val isCurrent = choice == current
                val danger = isFullAuto(choice.id, choice.label)
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(choice.label, color = if (danger) cs.error else Color.Unspecified)
                            choice.description?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                        }
                    },
                    leadingIcon = when {
                        isCurrent -> { { Icon(Icons.Rounded.Check, contentDescription = "Selected") } }
                        danger -> { { Icon(Icons.Rounded.Bolt, contentDescription = null, tint = cs.error) } }
                        else -> { { Spacer(Modifier.size(24.dp)) } }
                    },
                    onClick = {
                        expanded = false
                        if (!isCurrent) onPick(choice)
                    },
                )
            }
        }
    }
}

@Composable
private fun Composer(
    prompt: TextFieldValue,
    onPromptChange: (TextFieldValue) -> Unit,
    agent: Agent,
    summary: String,
    blocker: String?,
    problem: StartProblem?,
    canStart: Boolean,
    busy: Boolean,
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
            placeholder = { Text("What should ${agent.displayName} do?") },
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
                    Text("Start", style = ButtonDefaults.textStyleFor(height))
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
