package com.homycdev.baton.ui.screens.fanout

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.screens.machines.agentProductName
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.launch

/** What "Keep this one" should do besides recording the choice. */
internal data class KeepRequest(
    val stopOthers: Boolean,
    /** Sent to the kept run, or null. */
    val message: String?,
    val discardOthers: Boolean,
)

/**
 * "Keep this one": names the run, then offers to stop the others, to ask the kept run to merge its branch (an
 * editable message) and to discard the other runs' worktrees (off by default; confirmed separately).
 */
@Composable
internal fun KeepSheet(
    winner: StartedRun,
    plan: KeepPlan,
    onDismiss: () -> Unit,
    onKeep: (KeepRequest) -> Unit,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val stoppable = plan.stop + plan.interrupt
    var stopOthers by rememberSaveable { mutableStateOf(stoppable.isNotEmpty()) }
    val canMerge = plan.mergeMessage != null && plan.canMessageWinner
    var merge by rememberSaveable { mutableStateOf(canMerge) }
    var message by rememberSaveable { mutableStateOf(plan.mergeMessage.orEmpty()) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }

    fun submit() {
        onKeep(
            KeepRequest(
                stopOthers = stopOthers && stoppable.isNotEmpty(),
                message = message.trim().takeIf { merge && canMerge && it.isNotEmpty() },
                discardOthers = discard && plan.discardable.isNotEmpty(),
            ),
        )
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
        ) {
            KeepHeader(winner)
            Spacer(Modifier.height(16.dp))

            val rows = buildList<@Composable (androidx.compose.ui.graphics.Shape) -> Unit> {
                add { shape ->
                    KeepOption(
                        shape = shape,
                        icon = Icons.Rounded.StopCircle,
                        title = "Stop the other runs",
                        summary = stopSummary(plan),
                        checked = stopOthers && stoppable.isNotEmpty(),
                        enabled = stoppable.isNotEmpty(),
                        onChange = { stopOthers = it },
                    )
                }
                if (plan.mergeMessage != null) add { shape ->
                    KeepOption(
                        shape = shape,
                        icon = Icons.AutoMirrored.Rounded.MergeType,
                        title = "Ask it to merge its branch",
                        summary = if (plan.canMessageWinner) "It gets this message as its next task" else "${winner.machineName} can't take a message right now",
                        checked = merge && canMerge,
                        enabled = canMerge,
                        onChange = { merge = it },
                        below = if (merge && canMerge) {
                            {
                                OutlinedTextField(
                                    value = message,
                                    onValueChange = { message = it },
                                    minLines = 2,
                                    maxLines = 5,
                                    textStyle = MaterialTheme.typography.bodyMedium,
                                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                                    shape = RoundedCornerShape(16.dp),
                                    label = { Text("Message") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        } else null,
                    )
                }
                if (plan.discardable.isNotEmpty()) add { shape ->
                    KeepOption(
                        shape = shape,
                        icon = Icons.Rounded.DeleteSweep,
                        title = if (plan.discardable.size == 1) "Discard the other run's worktree" else "Discard the other runs' worktrees",
                        summary = discardSummary(plan.discardable.map { it.entry }),
                        checked = discard,
                        enabled = true,
                        danger = true,
                        onChange = { discard = it },
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                rows.forEachIndexed { index, row -> row(groupedItemShape(index, rows.size)) }
            }
            if (plan.unstoppable.isNotEmpty()) {
                Text(
                    plan.unstoppable.joinToString(" ") { "${agentProductName(it.agent)} on ${it.machineName} can't be stopped from Baton." } +
                        " Stop it where it runs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 10.dp),
                )
            }

            Row(Modifier.fillMaxWidth().padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Cancel")
                }
                Spacer(Modifier.weight(1f))
                KeepButton(
                    text = "Keep this one",
                    enabled = true,
                    busy = false,
                    onClick = {
                        haptics.play(HapticSignature.Press)
                        if (discard && plan.discardable.isNotEmpty()) confirmDiscard = true else submit()
                    },
                )
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            icon = { Icon(Icons.Rounded.DeleteSweep, contentDescription = null, tint = scheme.error) },
            title = { Text(if (plan.discardable.size == 1) "Discard 1 worktree?" else "Discard ${plan.discardable.size} worktrees?") },
            text = {
                Text(
                    "Baton stops those runs, removes their worktrees and deletes their branches. " +
                        "Uncommitted work in them is lost. This can't be undone.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDiscard = false; submit() }) {
                    Text("Discard and keep", color = scheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun KeepHeader(winner: StartedRun) {
    val scheme = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    val motion = MaterialTheme.motionScheme
    val scale = remember { Animatable(if (reduced) 1f else 0.4f) }
    val turn = remember { Animatable(if (reduced) 0f else -60f) }
    LaunchedEffect(reduced) {
        if (!reduced) {
            launch { scale.animateTo(1f, motion.slowSpatialSpec()) }
            launch { turn.animateTo(0f, motion.slowSpatialSpec()) }
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(72.dp)
                .graphicsLayer {
                    scaleX = scale.value
                    scaleY = scale.value
                    rotationZ = turn.value
                }
                .background(scheme.primaryContainer, MaterialShapes.Sunny.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.EmojiEvents, contentDescription = null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "Keep ${agentProductName(winner.agent)} on ${winner.machineName}?",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        val settings = runSettingsText(winner)
        Text(
            listOf("Run ${runNumber(winner)}", settings).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        winner.entry.session.worktree?.branch?.takeIf { it.isNotBlank() }?.let { branch ->
            Text(branch, style = BatonCode.small, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun KeepOption(
    shape: androidx.compose.ui.graphics.Shape,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    danger: Boolean = false,
    below: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val accent = if (danger) scheme.error else scheme.primary
    Column(
        Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerHigh, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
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
            Box(
                Modifier.size(40.dp).background(accent.copy(alpha = if (enabled) 0.14f else 0.06f), androidx.compose.foundation.shape.CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = if (enabled) accent else accent.copy(alpha = 0.38f), modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f))
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
        AnimatedVisibility(
            visible = below != null,
            enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { below?.invoke() }
        }
    }
}

private fun stopSummary(plan: KeepPlan): String {
    val n = plan.stop.size + plan.interrupt.size
    return when {
        n == 0 -> "No other run is live"
        plan.interrupt.isEmpty() -> if (n == 1) "Ends 1 run" else "Ends $n runs"
        plan.stop.isEmpty() -> if (n == 1) "Interrupts 1 run open in another app" else "Interrupts $n runs open in another app"
        else -> "Ends ${plan.stop.size}, interrupts ${plan.interrupt.size} open in another app"
    }
}

private fun discardSummary(entries: List<SessionEntry>): String {
    val machines = entries.map { it.machineName }.distinct()
    val where = if (machines.size == 1) " on ${machines[0]}" else ""
    return "Removes their folders$where and deletes their branches. Uncommitted work there is lost."
}

/** Confirms removing one run's worktree (and, unless unticked, its branch). */
@Composable
internal fun DiscardWorktreeDialog(
    run: StartedRun,
    onDismiss: () -> Unit,
    onDiscard: (deleteBranch: Boolean) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val worktree = run.entry.session.worktree
    var deleteBranch by rememberSaveable { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.DeleteSweep, contentDescription = null, tint = scheme.error) },
        title = { Text("Discard this run's worktree?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Baton stops ${agentProductName(run.agent)} on ${run.machineName} and removes its folder" +
                        (worktree?.path?.takeIf { it.isNotBlank() }?.let { " ${shortPath(it)}" } ?: "") +
                        ". Uncommitted work there is lost.",
                )
                worktree?.branch?.takeIf { it.isNotBlank() }?.let { branch ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(value = deleteBranch, role = Role.Checkbox, onValueChange = { deleteBranch = it })
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = deleteBranch, onCheckedChange = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("Also delete its branch")
                            Text(branch, style = BatonCode.small, color = scheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDiscard(deleteBranch && worktree?.branch?.isNotBlank() == true) }) {
                Text("Discard", color = scheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
