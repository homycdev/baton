package com.homycdev.baton.ui.screens.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Worktree
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.ui.components.CodeBlock
import com.homycdev.baton.ui.components.compactCount
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.theme.BatonCode
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * "Info" sheet: where the session runs, how (model, mode, effort, Ultracode), its fan-out run and
 * worktree, and what it has cost so far.
 */
@Composable
internal fun SessionDetailsSheet(
    entry: SessionEntry,
    machine: MachineState?,
    onCopy: (text: String, label: String) -> Unit,
    onDismiss: () -> Unit,
    onOpenFanOut: ((groupId: String) -> Unit)? = null,
    onDiscardWorktree: (() -> Unit)? = null,
) {
    val session = entry.session
    val scheme = MaterialTheme.colorScheme
    val agentInfo = machine?.info?.agents?.get(session.agent)
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = sessionTitle(session),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
            )
            Spacer(Modifier.size(8.dp))
            DetailRow("Computer", entry.machineName + if (entry.online) "" else " (offline)")
            if (session.cwd.isNotBlank()) DetailRow("Folder", shortPath(session.cwd), mono = true, onCopy = { onCopy(session.cwd, "Folder") })
            session.gitBranch?.takeIf { it.isNotBlank() && it != "HEAD" && it != session.worktree?.branch }?.let { DetailRow("Branch", it, mono = true) }
            DetailRow(
                "Agent",
                listOfNotNull(session.agent.displayName, agentInfo?.version?.takeIf { it.isNotBlank() }).joinToString(" "),
            )
            session.model?.takeIf { it.isNotBlank() }?.let { DetailRow("Model", modelLabel(agentInfo?.models.orEmpty(), it) ?: it) }
            session.mode?.takeIf { it.isNotBlank() }?.let {
                DetailRow("Mode", modeLabel(session.agent, it, modeChoices(session.agent, agentInfo)))
            }
            val effort = session.effort ?: agentInfo?.defaultEffort?.takeIf { session.capabilities.setEffort }
            if (!effort.isNullOrBlank()) {
                val efforts = agentInfo?.efforts.orEmpty()
                val index = SessionText.effortIndex(efforts, effort)
                DetailRow(
                    "Effort",
                    SessionText.effortLabel(effort) + " · " + SessionText.effortMeaning(effort, index, efforts.size).replaceFirstChar { it.lowercase() },
                )
            }
            if (session.ultracode == true) {
                DetailRow("Ultracode", "On · Claude splits big tasks across agents in parallel")
            } else if (session.capabilities.ultracode) {
                DetailRow("Ultracode", "Off")
            }
            DetailRow(
                "Started from",
                originLabel(session.origin) + when (session.control) {
                    Control.Managed -> " · controlled by Baton"
                    Control.Observed -> if (session.capabilities.nudge) " · observed, accepts nudges" else " · observed, view only"
                    Control.History -> " · history"
                },
            )
            if (session.createdAt > 0) {
                // The composition's locale, so the date follows a language change while the sheet is open.
                val locale = LocalConfiguration.current.locales[0]
                DetailRow("Created", DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(session.createdAt)))
            }
            session.usage?.let { usage ->
                val tokens = listOfNotNull(
                    usage.inputTokens?.let { "${compactCount(it)} in" },
                    usage.outputTokens?.let { "${compactCount(it)} out" },
                ).joinToString(" · ")
                if (tokens.isNotEmpty()) DetailRow("Tokens", tokens)
                usage.contextPercent?.let { DetailRow("Context used", "${it.toInt().coerceIn(0, 100)}%") }
                usage.costUsd?.let { DetailRow("Cost", "$" + String.format(Locale.US, "%.2f", it)) }
            }
            // The agent's own id (what `--resume` takes), not Baton's "claude:" key (audit p2).
            val nativeId = session.nativeId.ifBlank { session.id.substringAfter(':') }
            DetailRow("Session ID", nativeId, mono = true, onCopy = { onCopy(nativeId, "Session ID") })

            val group = session.group
            if (group != null) {
                SectionTitle("Fan-out")
                DetailRow("Run", SessionText.fanOutSpoken(group).removeSuffix(" in a fan-out"))
                group.label?.takeIf { it.isNotBlank() }?.let { DetailRow("Task", it) }
                if (onOpenFanOut != null) {
                    FilledTonalButton(
                        onClick = { onOpenFanOut(group.id) },
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp).heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.AltRoute, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Compare the runs")
                    }
                }
            }
            val worktree = session.worktree
            if (worktree != null) {
                SectionTitle("Worktree")
                Text(
                    text = "This run works in its own checkout, so it doesn't touch your files or the other runs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                )
                if (worktree.branch.isNotBlank()) DetailRow("Branch", worktree.branch, mono = true, onCopy = { onCopy(worktree.branch, "Branch") })
                worktree.baseBranch?.takeIf { it.isNotBlank() }?.let { DetailRow("Based on", it, mono = true) }
                if (worktree.path.isNotBlank()) DetailRow("Checkout", shortPath(worktree.path), mono = true, onCopy = { onCopy(worktree.path, "Worktree path") })
                if (worktree.repoPath.isNotBlank()) DetailRow("Repository", shortPath(worktree.repoPath), mono = true)
                if (onDiscardWorktree != null) {
                    OutlinedButton(
                        onClick = onDiscardWorktree,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Discard worktree…")
                    }
                }
            }

            val resume = session.resumeCommand?.takeIf { it.isNotBlank() }
            if (resume != null) {
                SectionTitle("Continue on the computer")
                CodeBlock(
                    code = SessionText.resumeWithCd(session.cwd, resume),
                    showTail = false,
                    language = "bash",
                    label = "Resume command",
                    textStyle = BatonCode.small,
                    modifier = Modifier.padding(horizontal = 24.dp).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 4.dp).semantics { heading() },
    )
}

@Composable
private fun DetailRow(label: String, value: String, mono: Boolean = false, onCopy: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onCopy != null) {
                    Modifier.clickable(role = Role.Button, onClickLabel = "Copy $label", onClick = onCopy)
                } else {
                    Modifier.semantics(mergeDescendants = true) { }
                },
            )
            .heightIn(min = 48.dp)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.width(112.dp),
        )
        Text(
            text = value,
            style = if (mono) BatonCode.small else MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (onCopy != null) {
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * Confirms discarding a fan-out run's worktree: says that uncommitted work is lost, and offers to
 * delete the branch (and its commits) too.
 */
@Composable
internal fun DiscardWorktreeDialog(
    worktree: Worktree,
    machineName: String,
    running: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (deleteBranch: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var deleteBranch by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.DeleteForever, contentDescription = null) },
        title = { Text("Discard this worktree?") },
        text = {
            Column {
                Text(
                    buildString {
                        if (running) append("The run stops, and ") else append("")
                        append(if (running) "its checkout " else "The checkout ")
                        append("at ${shortPath(worktree.path)} on $machineName is deleted. ")
                        append("Uncommitted work in it is lost; it can't be undone.")
                    },
                )
                if (worktree.branch.isNotBlank()) {
                    Spacer(Modifier.size(12.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(value = deleteBranch, role = Role.Checkbox, onValueChange = { deleteBranch = it })
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = deleteBranch, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Also delete branch", style = MaterialTheme.typography.bodyMedium)
                            Text(worktree.branch, style = BatonCode.small, color = scheme.onSurfaceVariant)
                        }
                    }
                    Text(
                        text = if (deleteBranch) "Its commits are deleted too." else "The branch and its commits stay in the repository.",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (deleteBranch) scheme.error else scheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(deleteBranch) }) { Text("Discard", color = scheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
