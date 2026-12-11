package com.homycdev.baton.ui.screens.newsession

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.screens.session.EffortGlyph
import com.homycdev.baton.ui.screens.session.EffortSheet
import com.homycdev.baton.ui.screens.session.SessionText

/**
 * An agent's run settings as chips (model, effort, permissions) that each open a menu, plus the Ultracode switch with
 * its one-line explanation when the agent supports it. [compact] (per-run settings in a fan-out) shows Ultracode as
 * a toggle chip instead of a row.
 */
@Composable
internal fun AgentOptions(
    agent: Agent,
    info: AgentInfo?,
    options: RunOptions,
    enabled: Boolean,
    onModel: (String?) -> Unit,
    onEffort: (String?) -> Unit,
    onMode: (MenuChoice) -> Unit,
    onUltracode: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    ultracodeShape: Shape = CircleShape,
    chipsPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.foundation.layout.PaddingValues(0.dp),
) {
    val models = modelChoices(info)
    val efforts = effortChoices(info)
    val modes = modeChoices(info)
    val supportsUltracode = info?.ultracode == true
    if (models.isEmpty() && efforts.isEmpty() && modes.isEmpty() && !supportsUltracode) return
    val scheme = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            modifier = Modifier.padding(chipsPadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (models.isNotEmpty()) {
                val current = currentChoice(models, options.model)
                OptionMenuChip(
                    kind = "Model",
                    icon = Icons.Rounded.Memory,
                    value = current?.label ?: "Default model",
                    choices = models,
                    current = current,
                    enabled = enabled,
                    onPick = { onModel(it.id) },
                )
            }
            if (efforts.isNotEmpty()) {
                // The same control as the composer's (DESIGN §10): rising bars, "How hard should Claude think?".
                EffortOptionChip(
                    agent = agent,
                    info = info,
                    chosen = options.effort,
                    enabled = enabled,
                    onPick = onEffort,
                )
            }
            if (modes.isNotEmpty()) {
                val current = currentChoice(modes, options.mode)
                val danger = isFullAuto(current?.id, current?.label)
                OptionMenuChip(
                    kind = "Permissions",
                    icon = if (danger) Icons.Rounded.Warning else Icons.Rounded.Shield,
                    value = current?.label ?: "Default",
                    choices = modes,
                    current = current,
                    enabled = enabled,
                    danger = danger,
                    onPick = onMode,
                )
            }
            if (supportsUltracode && compact) {
                FilterChip(
                    selected = options.ultracode,
                    onClick = { onUltracode(!options.ultracode) },
                    enabled = enabled,
                    label = { Text("Ultracode") },
                    leadingIcon = {
                        Icon(
                            if (options.ultracode) Icons.Rounded.Check else Icons.Rounded.Hub,
                            contentDescription = null,
                            modifier = Modifier.size(FilterChipDefaults.IconSize),
                        )
                    },
                    modifier = Modifier.semantics { contentDescription = "Ultracode. $UltracodeExplanation" },
                )
            }
        }
        if (supportsUltracode && !compact) {
            UltracodeRow(
                checked = options.ultracode,
                enabled = enabled,
                onChange = onUltracode,
                shape = ultracodeShape,
                container = scheme.surfaceContainerHigh,
            )
        }
    }
}

/**
 * Effort as in the session's composer: a chip with rising bars (more bars, more effort) that opens the same "How hard
 * should Claude think?" sheet, with the same words for each level. An agent without a default effort also offers
 * "Let Claude decide" (no effort sent).
 */
@Composable
private fun EffortOptionChip(agent: Agent, info: AgentInfo?, chosen: String?, enabled: Boolean, onPick: (String?) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val efforts = info?.efforts.orEmpty()
    val defaultEffort = info?.defaultEffort?.takeIf { it in efforts }
    val current = effectiveEffort(chosen, info)
    var open by remember { mutableStateOf(false) }
    val label = current?.let(SessionText::effortLabel) ?: "Default"
    AssistChip(
        onClick = {
            haptics.play(HapticSignature.Tick)
            open = true
        },
        enabled = enabled,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = {
            EffortGlyph(
                level = SessionText.effortIndex(efforts, current),
                count = efforts.size,
                modifier = Modifier.size(AssistChipDefaults.IconSize),
                color = scheme.primary,
            )
        },
        trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
        modifier = Modifier.semantics { contentDescription = "Effort: $label" },
    )
    if (open) {
        EffortSheet(
            agent = agent,
            efforts = efforts,
            current = current,
            defaultEffort = defaultEffort,
            onDismiss = { open = false },
            onPick = { effort ->
                open = false
                onPick(effort)
            },
            onPickAgentDefault = if (defaultEffort == null) {
                {
                    open = false
                    onPick(null)
                }
            } else {
                null
            },
        )
    }
}

/** The Ultracode switch: the whole row toggles; its explanation is always visible. */
@Composable
internal fun UltracodeRow(
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    shape: Shape,
    container: Color,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    Row(
        modifier
            .fillMaxWidth()
            .background(if (checked) scheme.primaryContainer.copy(alpha = 0.55f) else container, shape)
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
            .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).background(scheme.primary.copy(alpha = if (checked) 0.22f else 0.12f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Hub, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Ultracode", style = MaterialTheme.typography.titleSmall)
            Text(UltracodeExplanation, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun OptionMenuChip(
    kind: String,
    icon: ImageVector,
    value: String,
    choices: List<MenuChoice>,
    current: MenuChoice?,
    enabled: Boolean,
    onPick: (MenuChoice) -> Unit,
    danger: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = {
                haptics.play(HapticSignature.Tick)
                open = true
            },
            enabled = enabled,
            label = { Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = {
                Icon(icon, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize), tint = if (danger) scheme.error else scheme.primary)
            },
            trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize)) },
            colors = if (danger) {
                AssistChipDefaults.assistChipColors(containerColor = scheme.errorContainer.copy(alpha = 0.5f), labelColor = scheme.onErrorContainer)
            } else {
                AssistChipDefaults.assistChipColors()
            },
            modifier = Modifier.semantics {
                contentDescription = "$kind: $value"
                if (danger) stateDescription = "Runs everything without asking"
            },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Text(
                kind,
                style = MaterialTheme.typography.labelLarge,
                color = scheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            choices.forEach { choice ->
                val isCurrent = choice == current
                val risky = isFullAuto(choice.id, choice.label)
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(
                                if (choice.isDefault && choice.id != null) "${choice.label} (default)" else choice.label,
                                color = if (risky) scheme.error else Color.Unspecified,
                            )
                            choice.description?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                            }
                        }
                    },
                    leadingIcon = when {
                        isCurrent -> { { Icon(Icons.Rounded.Check, contentDescription = "Selected") } }
                        risky -> { { Icon(Icons.Rounded.Bolt, contentDescription = null, tint = scheme.error) } }
                        else -> { { Spacer(Modifier.size(24.dp)) } }
                    },
                    onClick = {
                        open = false
                        if (!isCurrent) onPick(choice)
                    },
                )
            }
        }
    }
}
