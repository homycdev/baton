package com.homycdev.baton.ui.screens.newsession

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.screens.machines.CommandChip
import com.homycdev.baton.ui.screens.machines.MachineAvatar
import com.homycdev.baton.ui.screens.machines.agentProductName
import com.homycdev.baton.ui.theme.LocalBatonColors

/** What the fan-out section needs from the sheet. */
internal class FanOutSetupActions(
    val onDraft: (FanOutDraft) -> Unit,
    val onBrowse: (machineId: String) -> Unit,
    val onReloadProjects: (machineId: String) -> Unit,
    /** Runs [apply] once the user confirmed a "Full auto" mode for [agent] (device credential). */
    val confirmFullAuto: (agent: Agent, apply: () -> Unit) -> Unit,
)

/**
 * The fan-out part of the sheet: a card per computer (its folder and how many runs of each agent), the run settings
 * (one set per agent, or per run) and "Separate worktrees".
 */
internal fun LazyListScope.fanOutItems(
    draft: FanOutDraft,
    machines: List<MachineState>,
    projects: Map<String, ProjectsLoad>,
    enabled: Boolean,
    actions: FanOutSetupActions,
) {
    val infoOf: (String, Agent) -> AgentInfo? = { id, agent -> machines.firstOrNull { it.id == id }?.info?.agents?.get(agent) }
    item(key = "fan-intro") {
        Text(
            "One task on several agents at once. Compare the runs side by side, then keep the best one.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp).padding(top = 4.dp).animateItem(),
        )
    }
    item(key = "fan-runs-label") {
        FieldLabel(
            text = "Runs",
            trailing = "${draft.totalRuns} of $MaxRuns",
            modifier = Modifier.animateItem(),
        )
    }
    val listed = draft.computers.filter { c -> machines.any { it.id == c.machineId } }
    listed.forEach { c ->
        val machine = machines.first { it.id == c.machineId }
        item(key = "fan-computer:${c.machineId}") {
            FanOutComputerCard(
                computer = c,
                machine = machine,
                draft = draft,
                projects = projects[c.machineId],
                enabled = enabled,
                actions = actions,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp).animateItem(),
            )
        }
    }
    val offline = machines.filter { m -> !m.online && listed.none { it.machineId == m.id } }
    if (offline.isNotEmpty()) {
        item(key = "fan-offline") {
            Text(
                offline.joinToString(", ") { it.displayName } + if (offline.size == 1) " is offline." else " are offline.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp).animateItem(),
            )
        }
    }

    val runs = draft.runs()
    if (runs.isNotEmpty()) {
        item(key = "fan-settings-label") { FieldLabel("Settings", modifier = Modifier.animateItem()) }
        item(key = "fan-same") {
            SwitchCard(
                icon = Icons.Rounded.Tune,
                title = "Same settings for every run",
                summary = if (draft.sameSettings) "One model, effort and permissions per agent" else "Each run has its own settings, to compare them",
                checked = draft.sameSettings,
                enabled = enabled,
                onChange = { actions.onDraft(draft.withSameSettings(it)) },
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp).animateItem(),
            )
        }
        if (draft.sameSettings) {
            draft.agentsInUse().forEach { agent ->
                val first = runs.first { it.agent == agent }
                val info = infoOf(first.machineId, agent)
                item(key = "fan-agent-options:${agent.wire}") {
                    RunOptionsCard(
                        title = agentProductName(agent),
                        subtitle = runs.count { it.agent == agent }.let { if (it == 1) "1 run" else "$it runs" },
                        agent = agent,
                        info = info,
                        options = draft.optionsFor(first).validFor(info),
                        compact = false,
                        enabled = enabled,
                        onOptions = { actions.onDraft(draft.withOptions(first, it)) },
                        confirmFullAuto = actions.confirmFullAuto,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp).animateItem(),
                    )
                }
            }
        } else {
            runs.forEachIndexed { i, run ->
                val info = infoOf(run.machineId, run.agent)
                val name = machines.firstOrNull { it.id == run.machineId }?.displayName ?: "computer"
                item(key = "fan-run-options:${run.key}") {
                    RunOptionsCard(
                        title = "Run ${i + 1} · ${agentProductName(run.agent)}",
                        subtitle = "on $name",
                        agent = run.agent,
                        info = info,
                        options = draft.optionsFor(run).validFor(info),
                        compact = true,
                        enabled = enabled,
                        onOptions = { actions.onDraft(draft.withOptions(run, it)) },
                        confirmFullAuto = actions.confirmFullAuto,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp).animateItem(),
                    )
                }
            }
        }
        item(key = "fan-worktrees") {
            val needed = draft.sharesAFolder()
            SwitchCard(
                icon = Icons.Rounded.AccountTree,
                title = "Separate worktrees",
                summary = when {
                    !needed -> "Every run is on its own computer, so none can overwrite another's files."
                    draft.isolate -> "Runs on the same computer each get their own git worktree and branch, so they can't overwrite each other's files. Git projects only."
                    else -> "Runs on the same computer will share one folder and can overwrite each other's files."
                },
                checked = draft.isolate,
                enabled = enabled && needed,
                warn = needed && !draft.isolate,
                onChange = { actions.onDraft(draft.copy(isolate = it)) },
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.padding(horizontal = 16.dp).animateItem(),
            )
        }
    }
}

@Composable
internal fun FieldLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
        if (trailing != null) {
            Text(trailing, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun FanOutComputerCard(
    computer: DraftComputer,
    machine: MachineState,
    draft: FanOutDraft,
    projects: ProjectsLoad?,
    enabled: Boolean,
    actions: FanOutSetupActions,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val online = machine.online
    val name = machine.displayName
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = if (computer.total > 0) scheme.surfaceContainerHigh else scheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { heading() }) {
                MachineAvatar(machineId = machine.id, os = machine.info?.os ?: machine.machine.os, link = machine.link, size = 32.dp)
                Spacer(Modifier.width(12.dp))
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!online) {
                    Text("Offline", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp))
                } else if (computer.total > 0) {
                    Text(
                        if (computer.total == 1) "1 run" else "${computer.total} runs",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                }
            }
            if (online) {
                FolderPicker(
                    computer = computer,
                    projects = projects,
                    enabled = enabled,
                    onPick = { path, trusted ->
                        haptics.play(HapticSignature.Tick)
                        actions.onDraft(draft.withFolder(computer.machineId, path, trusted, chosen = true))
                    },
                    onBrowse = { actions.onBrowse(computer.machineId) },
                    onReload = { actions.onReloadProjects(computer.machineId) },
                    modifier = Modifier.padding(top = 8.dp, end = 8.dp),
                )
                Agent.entries.forEach { agent ->
                    val info = machine.info?.agents?.get(agent)
                    val available = info?.available == true
                    val count = computer.count(agent)
                    val canAdd = available && count < MaxRunsPerAgent && draft.totalRuns < MaxRuns
                    AgentCountRow(
                        agent = agent,
                        machineName = name,
                        count = count,
                        available = available,
                        note = if (!available) (info?.error?.takeIf { it.isNotBlank() } ?: "Not installed") else null,
                        canAdd = enabled && canAdd,
                        canRemove = enabled && count > 0,
                        onChange = { n ->
                            haptics.play(HapticSignature.Tick)
                            actions.onDraft(draft.withCount(computer.machineId, agent, n))
                        },
                    )
                }
                if (computer.claude > 0 && computer.trusted == false && computer.cwd != null) {
                    TrustWarning(computer.cwd, Modifier.padding(top = 4.dp, end = 8.dp, bottom = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun FolderPicker(
    computer: DraftComputer,
    projects: ProjectsLoad?,
    enabled: Boolean,
    onPick: (String, Boolean?) -> Unit,
    onBrowse: () -> Unit,
    onReload: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val cwd = computer.cwd
    Box(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainerHighest.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
                .clickable(enabled = enabled, role = Role.DropdownList, onClickLabel = "Choose a folder") { open = true }
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Folder, contentDescription = null, tint = if (cwd != null) scheme.primary else scheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    cwd?.let(::folderName) ?: if (projects is ProjectsLoad.Loading) "Loading projects…" else "Choose a folder",
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (cwd != null) {
                    Text(
                        shortPath(cwd),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
            if (projects is ProjectsLoad.Loading) LoadingIndicator(Modifier.size(24.dp))
            else Icon(Icons.Rounded.UnfoldMore, contentDescription = null, tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.widthIn(min = 260.dp)) {
            when (projects) {
                is ProjectsLoad.Loaded -> filterProjects(projects.projects, "").take(10).forEach { p ->
                    val current = samePath(p.path, cwd)
                    DropdownMenuItem(
                        text = {
                            Column(Modifier.padding(vertical = 4.dp)) {
                                Text(p.name.ifBlank { folderName(p.path) }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(shortPath(p.path), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                            }
                        },
                        leadingIcon = if (current) {
                            { Icon(Icons.Rounded.Check, contentDescription = "Selected") }
                        } else {
                            { Icon(Icons.Rounded.Folder, contentDescription = null) }
                        },
                        onClick = {
                            open = false
                            onPick(p.path, p.trusted)
                        },
                    )
                }
                is ProjectsLoad.Failed -> DropdownMenuItem(
                    text = { Text(projects.message) },
                    leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                    onClick = { open = false; onReload() },
                )
                else -> DropdownMenuItem(text = { Text("Loading projects…") }, onClick = { }, enabled = false)
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("Browse folders…") },
                leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null) },
                onClick = { open = false; onBrowse() },
            )
        }
    }
}

@Composable
private fun AgentCountRow(
    agent: Agent,
    machineName: String,
    count: Int,
    available: Boolean,
    note: String?,
    canAdd: Boolean,
    canRemove: Boolean,
    onChange: (Int) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val product = agentProductName(agent)
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        AgentAvatar(agent, size = 28.dp, modifier = Modifier.clearAndSetSemantics { })
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(product, style = MaterialTheme.typography.bodyLarge, color = if (available) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f))
            if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2)
        }
        if (available) {
            StepButton(Icons.Rounded.Remove, "Remove a $product run on $machineName", canRemove) { onChange(count - 1) }
            Text(
                count.toString(),
                style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                color = if (count > 0) scheme.onSurface else scheme.onSurfaceVariant,
                modifier = Modifier
                    .widthIn(min = 28.dp)
                    .padding(horizontal = 4.dp)
                    .semantics {
                        contentDescription = if (count == 1) "1 $product run" else "$count $product runs"
                        liveRegion = LiveRegionMode.Polite
                    },
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            StepButton(Icons.Rounded.Add, "Add a $product run on $machineName", canAdd) { onChange(count + 1) }
        }
    }
}

@Composable
private fun StepButton(icon: ImageVector, description: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp).padding(4.dp)) {
        Icon(icon, contentDescription = description, modifier = Modifier.size(20.dp))
    }
}

/** Settings of an agent (fan-out: shared) or of one run. */
@Composable
private fun RunOptionsCard(
    title: String,
    subtitle: String,
    agent: Agent,
    info: AgentInfo?,
    options: RunOptions,
    compact: Boolean,
    enabled: Boolean,
    onOptions: (RunOptions) -> Unit,
    confirmFullAuto: (Agent, () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = scheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { heading() }) {
                AgentAvatar(agent, size = 28.dp)
                Spacer(Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (info == null) {
                Text(
                    "Settings show up when the computer is online.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            } else {
                AgentOptions(
                    agent = agent,
                    info = info,
                    options = options,
                    enabled = enabled,
                    onModel = { onOptions(options.copy(model = it)) },
                    onEffort = { onOptions(options.copy(effort = it)) },
                    onMode = { choice ->
                        if (isFullAuto(choice.id, choice.label) && !isFullAuto(options.mode)) {
                            confirmFullAuto(agent) { onOptions(options.copy(mode = choice.id)) }
                        } else {
                            onOptions(options.copy(mode = choice.id))
                        }
                    },
                    onUltracode = { onOptions(options.copy(ultracode = it)) },
                    compact = compact,
                    ultracodeShape = RoundedCornerShape(16.dp),
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
    }
}

/** A card-sized switch row: the whole row toggles (one accessibility node). */
@Composable
private fun SwitchCard(
    icon: ImageVector,
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    warn: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    val haptics = LocalHaptics.current
    val accent = if (warn) colors.waiting else scheme.primary
    Row(
        modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerHigh, shape)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = {
                    haptics.play(HapticSignature.Tick)
                    onChange(it)
                },
            )
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).background(accent.copy(alpha = 0.14f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.6f))
            Text(summary, style = MaterialTheme.typography.bodySmall, color = if (warn) colors.waiting else scheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** Claude Code won't load an untrusted folder's settings and hooks: say so, with the command that trusts it. */
@Composable
internal fun TrustWarning(path: String, modifier: Modifier = Modifier) {
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxWidth()
            .background(colors.waitingContainer, RoundedCornerShape(16.dp))
            .padding(12.dp)
            .semantics(mergeDescendants = false) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.GppMaybe, contentDescription = null, tint = colors.waiting, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(UntrustedFolderWarning, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
        }
        CommandChip(trustCommand(path))
    }
}
