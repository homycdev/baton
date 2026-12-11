package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ModelOption

/*
 * The composer's settings row (mode, effort, Ultracode, model) and the sheets behind it. Each chip
 * shows the current value; nothing here changes the session without a tap.
 */

/** The gradient that marks Ultracode (composer border, chip, sheet icon). */
@Composable
internal fun ultracodeBrush(): Brush {
    val scheme = MaterialTheme.colorScheme
    return Brush.linearGradient(listOf(scheme.primary, scheme.tertiary))
}

/**
 * Horizontally scrolling row of setting chips; scrolls rather than squeezes at large font sizes.
 * Its edges fade while there is more to scroll to, so a cut-off chip reads as "more this way".
 */
@Composable
internal fun ChipRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val scroll = rememberScrollState()
    val fadeStart by animateFloatAsState(if (scroll.canScrollBackward) 1f else 0f, label = "chipFadeStart")
    val fadeEnd by animateFloatAsState(if (scroll.canScrollForward) 1f else 0f, label = "chipFadeEnd")
    Row(
        modifier = modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val edge = 28.dp.toPx().coerceAtMost(size.width / 3f)
                if (fadeStart > 0f) {
                    drawRect(
                        brush = Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 1f - fadeStart), Color.Black), startX = 0f, endX = edge),
                        size = Size(edge, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
                if (fadeEnd > 0f) {
                    drawRect(
                        brush = Brush.horizontalGradient(listOf(Color.Black, Color.Black.copy(alpha = 1f - fadeEnd)), startX = size.width - edge, endX = size.width),
                        topLeft = Offset(size.width - edge, 0f),
                        size = Size(edge, size.height),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
            .horizontalScroll(scroll),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) { content() }
}

@Composable
private fun SettingChip(
    label: String,
    spoken: String,
    onClickLabel: String,
    container: Color,
    content: Color,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    brush: Brush? = null,
    trailingChevron: Boolean = true,
) {
    val animatedContainer by animateColorAsState(container, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "chipContainer")
    val animatedContent by animateColorAsState(content, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "chipContent")
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .padding(horizontal = 2.dp)
            .clip(CircleShape)
            .then(if (brush != null) Modifier.background(brush) else Modifier.background(animatedContainer))
            .clickable(role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
            .semantics { contentDescription = spoken }
            .heightIn(min = 34.dp)
            .padding(start = 10.dp, end = if (trailingChevron) 6.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides animatedContent) {
            leading()
        }
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = animatedContent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // The chip's description already says it ("Mode: Ask").
            modifier = Modifier.clearAndSetSemantics { },
        )
        if (trailingChevron) {
            Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = animatedContent, modifier = Modifier.size(18.dp))
        }
    }
}

// ------------------------------------------------------------------------------------- mode

internal fun modeIcon(choice: ModeChoice?): ImageVector = when {
    choice == null -> Icons.Rounded.Tune
    choice.fullAuto -> Icons.Rounded.Bolt
    choice.id == "plan" -> Icons.Rounded.Map
    choice.id == "acceptEdits" || choice.id == "on-request" || choice.id == "on-failure" -> Icons.Rounded.EditNote
    choice.id == "default" || choice.id == "untrusted" -> Icons.Rounded.Shield
    else -> Icons.Rounded.Tune
}

@Composable
internal fun modeColors(choice: ModeChoice?): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when {
        choice == null -> scheme.secondaryContainer to scheme.onSecondaryContainer
        choice.fullAuto -> scheme.errorContainer to scheme.onErrorContainer
        choice.id == "plan" -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        choice.id == "acceptEdits" || choice.id == "on-request" || choice.id == "on-failure" -> scheme.primaryContainer to scheme.onPrimaryContainer
        else -> scheme.secondaryContainer to scheme.onSecondaryContainer
    }
}

@Composable
internal fun ModeChip(label: String, choice: ModeChoice?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val (container, content) = modeColors(choice)
    SettingChip(
        label = label,
        spoken = "Mode: $label",
        onClickLabel = "Change mode",
        container = container,
        content = content,
        onClick = onClick,
        leading = { Icon(modeIcon(choice), contentDescription = null, modifier = Modifier.size(16.dp)) },
        modifier = modifier,
    )
}

/**
 * "How should Claude work?": the permission modes, and the Ultracode switch when the session
 * supports it.
 */
@Composable
internal fun ModeSheet(
    agent: Agent,
    choices: List<ModeChoice>,
    currentId: String?,
    canSetMode: Boolean,
    ultracode: Boolean?,
    onUltracode: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onPick: (ModeChoice) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Text(
                text = "How should ${agent.displayName} work?",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 4.dp).semantics { heading() },
            )
            Text(
                text = "Applies to this session from the next step.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
            )
            if (canSetMode) {
                choices.forEach { choice ->
                    val selected = choice.id == currentId || (currentId.isNullOrBlank() && choice == choices.first())
                    val (container, content) = modeColors(choice)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.RadioButton, onClick = { onPick(choice) })
                            .semantics { this.selected = selected }
                            .heightIn(min = 64.dp)
                            .padding(horizontal = 24.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(40.dp).background(container, CircleShape), contentAlignment = Alignment.Center) {
                            Icon(modeIcon(choice), contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
                        }
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            Text(choice.label, style = MaterialTheme.typography.titleMedium, fontWeight = if (selected) FontWeight.SemiBold else null)
                            val description = choice.description
                            if (!description.isNullOrBlank()) {
                                Text(description, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                            }
                            if (choice.fullAuto) {
                                Text("Asks for your fingerprint or PIN first", style = MaterialTheme.typography.labelMedium, color = scheme.error)
                            }
                        }
                        if (selected) {
                            Spacer(Modifier.width(12.dp))
                            Icon(Icons.Rounded.Check, contentDescription = "Current mode", tint = scheme.primary)
                        }
                    }
                }
            }
            if (ultracode != null) {
                if (canSetMode) HorizontalDivider(Modifier.padding(horizontal = 24.dp, vertical = 8.dp), color = scheme.outlineVariant)
                UltracodeRow(on = ultracode, onChange = onUltracode)
            }
        }
    }
}

/** The Ultracode switch with what it does and what it costs. */
@Composable
internal fun UltracodeRow(on: Boolean, onChange: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 72.dp)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .then(if (on) Modifier.background(ultracodeBrush()) else Modifier.background(scheme.surfaceContainerHighest)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Hub, contentDescription = null, tint = if (on) scheme.onPrimary else scheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("Ultracode", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = "Claude orchestrates several agents in parallel for big tasks. Uses more tokens.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        // The row is the toggle; the switch only shows its state.
        Switch(checked = on, onCheckedChange = null)
    }
}

// ------------------------------------------------------------------------------------- effort

/** Rising bars, [level] + 1 of [count] filled: effort as a shape, not only a word. */
@Composable
internal fun EffortGlyph(level: Int, count: Int, modifier: Modifier = Modifier, color: Color = androidx.compose.material3.LocalContentColor.current) {
    val bars = count.coerceIn(1, 6)
    val filled = if (level < 0) 0 else ((level + 1) * bars + count - 1) / count.coerceAtLeast(1)
    Canvas(modifier.size(16.dp)) {
        val gap = size.width * 0.08f
        val w = (size.width - gap * (bars - 1)) / bars
        for (i in 0 until bars) {
            val h = size.height * (0.35f + 0.65f * (i + 1) / bars)
            val x = i * (w + gap)
            drawRoundRect(
                color = if (i < filled) color else color.copy(alpha = 0.28f),
                topLeft = Offset(x, size.height - h),
                size = Size(w, h),
                cornerRadius = CornerRadius(w / 2f),
            )
        }
    }
}

@Composable
internal fun EffortChip(efforts: List<String>, current: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val label = current?.takeIf { it.isNotBlank() }?.let(SessionText::effortLabel) ?: "Effort"
    SettingChip(
        label = label,
        spoken = "Effort: $label",
        onClickLabel = "Change effort",
        container = scheme.surfaceContainerHighest,
        content = scheme.onSurface,
        onClick = onClick,
        leading = { EffortGlyph(SessionText.effortIndex(efforts, current), efforts.size) },
        modifier = modifier,
    )
}

/** "How hard should Claude think?" — one row per level with what it trades. */
@Composable
internal fun EffortSheet(
    agent: Agent,
    efforts: List<String>,
    current: String?,
    defaultEffort: String?,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val currentIndex = SessionText.effortIndex(efforts, current).takeIf { it >= 0 } ?: SessionText.effortIndex(efforts, defaultEffort)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Text(
                text = "How hard should ${agent.displayName} think?",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 4.dp).semantics { heading() },
            )
            Text(
                text = "More effort reasons longer: better on hard problems, slower and more tokens. Applies from the next turn.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
            )
            // Faster ↔ deeper scale.
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).semantics(mergeDescendants = true) { },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Faster", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                Box(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 10.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Brush.horizontalGradient(listOf(scheme.primary.copy(alpha = 0.25f), scheme.primary))),
                )
                Text("Deeper", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            efforts.forEachIndexed { index, effort ->
                val selected = index == currentIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.RadioButton, onClick = { onPick(effort) })
                        .semantics { this.selected = selected }
                        .heightIn(min = 64.dp)
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .background(if (selected) scheme.primaryContainer else scheme.surfaceContainerHighest, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        EffortGlyph(index, efforts.size, Modifier.size(18.dp), color = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = SessionText.effortLabel(effort),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else null,
                            )
                            if (effort == defaultEffort) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Default",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSecondaryContainer,
                                    modifier = Modifier
                                        .background(scheme.secondaryContainer, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Text(
                            text = SessionText.effortMeaning(effort, index, efforts.size),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (selected) {
                        Spacer(Modifier.width(12.dp))
                        Icon(Icons.Rounded.Check, contentDescription = "Current effort", tint = scheme.primary)
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------- Ultracode

/**
 * Ultracode as a toggle chip: outlined while off, the iris-to-amber gradient while on (the
 * composer's border carries the same gradient, so it's unmistakable without being loud).
 */
@Composable
internal fun UltracodeChip(on: Boolean, busy: Boolean, onToggle: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val content = if (on) scheme.onPrimary else scheme.onSurfaceVariant
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .padding(horizontal = 2.dp)
            .clip(CircleShape)
            .then(
                if (on) {
                    Modifier.background(ultracodeBrush())
                } else {
                    Modifier.border(1.dp, scheme.outline, CircleShape)
                },
            )
            .toggleable(value = on, enabled = !busy, role = Role.Switch, onValueChange = onToggle)
            .semantics { contentDescription = "Ultracode" }
            .heightIn(min = 34.dp)
            .padding(start = 10.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Hub, contentDescription = null, tint = content, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = "Ultracode",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (on) FontWeight.SemiBold else null,
            color = content,
            maxLines = 1,
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

// ------------------------------------------------------------------------------------- model

@Composable
internal fun ModelChip(
    models: List<ModelOption>,
    current: String?,
    expanded: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    onPick: (ModelOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val label = modelLabel(models, current) ?: "Model"
    Box(modifier) {
        SettingChip(
            label = label,
            spoken = "Model: $label",
            onClickLabel = "Change model",
            container = scheme.surfaceContainerHighest,
            content = scheme.onSurface,
            onClick = onOpen,
            leading = { Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp)) },
        )
        DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, shape = RoundedCornerShape(16.dp)) {
            Text(
                text = "Model",
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
            )
            models.forEach { model ->
                val selected = model.id == current || (current.isNullOrBlank() && model.isDefault == true)
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(model.label.ifBlank { model.id }, style = MaterialTheme.typography.bodyLarge)
                            val description = model.description
                            if (!description.isNullOrBlank()) {
                                Text(description, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2)
                            }
                        }
                    },
                    leadingIcon = { Icon(Icons.Rounded.Memory, contentDescription = null) },
                    trailingIcon = if (selected) {
                        { Icon(Icons.Rounded.Check, contentDescription = "Current", tint = scheme.primary) }
                    } else {
                        null
                    },
                    onClick = { onPick(model) },
                    modifier = Modifier.semantics { this.selected = selected },
                )
            }
        }
    }
}
