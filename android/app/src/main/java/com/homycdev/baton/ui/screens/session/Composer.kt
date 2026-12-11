package com.homycdev.baton.ui.screens.session

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.ModelOption
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.relativeTimeLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* The composer (DESIGN §7) and the bars that replace it when the session can't take messages. */

private data class QuickReply(val label: String, val message: String)

private val idleReplies = listOf(
    QuickReply("Continue", "Continue"),
    QuickReply("Run the tests", "Run the tests"),
    QuickReply("Commit this", "Commit this"),
    QuickReply("Explain", "Explain the changes you just made"),
)

private val failedReplies = listOf(
    QuickReply("Try again", "Try again"),
    QuickReply("What went wrong?", "What went wrong?"),
)

/**
 * Pill composer on a floating toolbar: text field (up to 6 lines, IME send), mode chip, model
 * menu, mic, and a Send button that morphs into Stop while the agent works. While running,
 * sending steers the current turn. [nudge] = observed session that accepts notes from Baton.
 */
@Composable
internal fun SessionComposer(
    entry: SessionEntry,
    agentInfo: AgentInfo?,
    nudge: Boolean,
    draftState: MutableState<TextFieldValue>,
    actions: SessionActions,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    val caps = session.capabilities
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val agentName = session.agent.displayName
    var draft by draftState
    var showModes by remember { mutableStateOf(false) }
    var showModels by remember { mutableStateOf(false) }

    val running = session.status == SessionStatus.Running
    val hasText = draft.text.isNotBlank()
    val canInterrupt = caps.interrupt && running
    val showStop = canInterrupt && !hasText
    val modeChoices = remember(session.agent, agentInfo) { modeChoices(session.agent, agentInfo) }
    val models = agentInfo?.models.orEmpty()
    val canSetMode = caps.setMode && !nudge
    val canSetModel = caps.setModel && !nudge && models.isNotEmpty()

    fun submit(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || actions.sending) return
        haptics.play(HapticSignature.Press)
        draft = TextFieldValue("")
        actions.send(trimmed) { failed ->
            if (draft.text.isEmpty()) draft = TextFieldValue(failed, TextRange(failed.length))
        }
    }

    // Voice input through the system recognizer (hidden when the device has none).
    val context = LocalContext.current
    val speechAvailable by produceState(initialValue = false, context) {
        value = withContext(Dispatchers.Default) { isSpeechRecognizerAvailable(context) }
    }
    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()
            if (!spoken.isNullOrEmpty()) draft = draft.insertText(spoken)
        }
    }

    Column(modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp)) {
        if (nudge) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = scheme.surfaceContainerHigh,
                contentColor = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
            ) {
                Row(
                    modifier = Modifier
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .semantics(mergeDescendants = true) { },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Running in ${originLabel(session.origin)} on ${entry.machineName} \u00B7 nudges arrive as a note from Baton",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
        val replies = when (session.status) {
            SessionStatus.Idle -> idleReplies
            SessionStatus.Error -> failedReplies
            else -> emptyList()
        }
        AnimatedVisibility(
            visible = !nudge && caps.send && !hasText && replies.isNotEmpty(),
            enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(replies, key = { it.label }) { reply ->
                    SuggestionChip(
                        onClick = { submit(reply.message) },
                        label = { Text(reply.label) },
                        shape = RoundedCornerShape(10.dp),
                        colors = SuggestionChipDefaults.suggestionChipColors(containerColor = scheme.surfaceContainerLow),
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = scheme.surfaceContainerHigh,
            shadowElevation = 3.dp,
            border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)) {
                val placeholder = when {
                    nudge -> "Nudge (arrives as a note from Baton)…"
                    running -> "Steer $agentName…"
                    else -> "Message $agentName…"
                }
                val textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface)
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    textStyle = textStyle,
                    cursorBrush = SolidColor(scheme.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit(draft.text) }),
                    minLines = 1,
                    maxLines = 6,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp)
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp)
                        .semantics { if (draft.text.isEmpty()) contentDescription = placeholder },
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (draft.text.isEmpty()) {
                                Text(
                                    text = placeholder,
                                    style = textStyle,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Left group takes the free space; the mode chip shrinks first (large fonts).
                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                        if (canSetMode) {
                            val current = modeChoices.firstOrNull { it.id == session.mode }
                            ModeChip(
                                label = modeLabel(session.agent, session.mode, modeChoices),
                                choice = current,
                                onClick = {
                                    haptics.play(HapticSignature.Tick)
                                    showModes = true
                                },
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        if (canSetModel) {
                            Box {
                                IconButton(onClick = {
                                    haptics.play(HapticSignature.Tick)
                                    showModels = true
                                }) {
                                    Icon(Icons.Rounded.Tune, contentDescription = "Model", tint = scheme.onSurfaceVariant)
                                }
                                ModelMenu(
                                    expanded = showModels,
                                    models = models,
                                    current = session.model,
                                    onDismiss = { showModels = false },
                                    onPick = { model ->
                                        showModels = false
                                        if (model.id != session.model) actions.setModel(model)
                                    },
                                )
                            }
                        }
                    }
                    if (speechAvailable) {
                        IconButton(onClick = {
                            haptics.play(HapticSignature.Tick)
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Talk to $agentName")
                            try {
                                speechLauncher.launch(intent)
                            } catch (e: ActivityNotFoundException) {
                                actions.message("Voice input isn't available on this phone.")
                            }
                        }) {
                            Icon(Icons.Rounded.Mic, contentDescription = "Dictate", tint = scheme.onSurfaceVariant)
                        }
                    }
                    AnimatedVisibility(
                        visible = running && hasText && !nudge,
                        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + expandHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + shrinkHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()),
                    ) {
                        Text(
                            text = "Steer",
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.primary,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                    }
                    SendStopButton(
                        stop = showStop,
                        enabled = if (showStop) true else hasText && !actions.sending,
                        sendLabel = when {
                            nudge -> "Send nudge"
                            running -> "Steer"
                            else -> "Send"
                        },
                        onClick = {
                            if (showStop) actions.interrupt() else submit(draft.text)
                        },
                    )
                }
            }
        }
    }

    if (showModes) {
        ModeSheet(
            agent = session.agent,
            choices = modeChoices,
            currentId = session.mode,
            onDismiss = { showModes = false },
            onPick = { choice ->
                showModes = false
                if (choice.id != session.mode) actions.setMode(choice, agentName)
            },
        )
    }
}

private fun TextFieldValue.insertText(insert: String): TextFieldValue {
    val start = selection.min.coerceIn(0, text.length)
    val end = selection.max.coerceIn(0, text.length)
    val before = text.substring(0, start)
    val after = text.substring(end)
    val separator = if (before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
    val newText = before + separator + insert + after
    return TextFieldValue(newText, TextRange(before.length + separator.length + insert.length))
}

private fun isSpeechRecognizerAvailable(context: Context): Boolean {
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    val pm = context.packageManager
    val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
    } else {
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(intent, 0)
    }
    return matches.isNotEmpty()
}

private fun modeIcon(choice: ModeChoice?): ImageVector = when {
    choice == null -> Icons.Rounded.Tune
    choice.fullAuto -> Icons.Rounded.Bolt
    choice.id == "plan" -> Icons.Rounded.Map
    choice.id == "acceptEdits" || choice.id == "on-request" || choice.id == "on-failure" -> Icons.Rounded.EditNote
    choice.id == "default" || choice.id == "untrusted" -> Icons.Rounded.Shield
    else -> Icons.Rounded.Tune
}

@Composable
private fun modeColors(choice: ModeChoice?): Pair<Color, Color> {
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
private fun ModeChip(label: String, choice: ModeChoice?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val (container, content) = modeColors(choice)
    val animatedContainer by animateColorAsState(container, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "modeChip")
    val animatedContent by animateColorAsState(content, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "modeChipContent")
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .padding(horizontal = 4.dp)
            .clip(CircleShape)
            .background(animatedContainer)
            .clickable(role = Role.Button, onClickLabel = "Change mode", onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = "Mode: $label" }
            .heightIn(min = 34.dp)
            .padding(start = 10.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(modeIcon(choice), contentDescription = null, tint = animatedContent, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = animatedContent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = animatedContent, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun ModelMenu(
    expanded: Boolean,
    models: List<ModelOption>,
    current: String?,
    onDismiss: () -> Unit,
    onPick: (ModelOption) -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, shape = RoundedCornerShape(16.dp)) {
        Text(
            text = "Model",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                        }
                    }
                },
                leadingIcon = { Icon(Icons.Rounded.Memory, contentDescription = null) },
                trailingIcon = if (selected) {
                    { Icon(Icons.Rounded.Check, contentDescription = "Current", tint = MaterialTheme.colorScheme.primary) }
                } else {
                    null
                },
                onClick = { onPick(model) },
                modifier = Modifier.semantics { this.selected = selected },
            )
        }
    }
}

@Composable
private fun ModeSheet(
    agent: Agent,
    choices: List<ModeChoice>,
    currentId: String?,
    onDismiss: () -> Unit,
    onPick: (ModeChoice) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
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
    }
}

/** Send ↔ Stop: Circle ↔ MaterialShapes.Square morph with an icon crossfade (DESIGN §5). */
@Composable
private fun SendStopButton(stop: Boolean, enabled: Boolean, sendLabel: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val morph = remember { Morph(MaterialShapes.Circle, MaterialShapes.Square) }
    val progress = animateFloatAsState(if (stop) 1f else 0f, motion.fastSpatialSpec(), label = "sendStopMorph")
    val container = animateColorAsState(
        targetValue = when {
            stop -> scheme.inverseSurface
            enabled -> scheme.primary
            else -> scheme.onSurface.copy(alpha = 0.1f)
        },
        animationSpec = motion.fastEffectsSpec(),
        label = "sendStopContainer",
    )
    val content by animateColorAsState(
        targetValue = when {
            stop -> scheme.inverseOnSurface
            enabled -> scheme.onPrimary
            else -> scheme.onSurface.copy(alpha = 0.38f)
        },
        animationSpec = motion.fastEffectsSpec(),
        label = "sendStopContent",
    )
    Box(
        modifier = Modifier
            .padding(start = 2.dp)
            .size(48.dp)
            .graphicsLayer {
                shape = MorphShape(morph, progress.value)
                clip = true
            }
            .drawBehind { drawRect(container.value) }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = if (stop) "Stop" else sendLabel },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = stop,
            transitionSpec = {
                (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.6f)) togetherWith
                    (fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.6f))
            },
            label = "sendStopIcon",
        ) { isStop ->
            Icon(
                imageVector = if (isStop) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.Send,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(22.dp),
            )
        }
    }
}

private class MorphShape(private val morph: Morph, private val progress: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = morph.toPath(progress = progress)
        path.transform(Matrix().apply { scale(size.width, size.height) })
        return Outline.Generic(path)
    }
}

// ------------------------------------------------------------------------------ info bars

@Composable
private fun InfoBar(
    icon: ImageVector,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = if (actions != null) 8.dp else 14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(icon, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(
                    Modifier
                        .weight(1f)
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                ) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(body, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                if (trailing != null) {
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.align(Alignment.CenterVertically)) { trailing() }
                    Spacer(Modifier.width(4.dp))
                }
            }
            if (actions != null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}

@Composable
private fun BusyLabel(busy: Boolean, label: String) {
    if (busy) {
        LoadingIndicator(modifier = Modifier.size(20.dp), color = LocalContentColor.current)
        Spacer(Modifier.width(8.dp))
    }
    Text(label)
}

/** The machine is unreachable: composer disabled, with an explanation and a retry. */
@Composable
internal fun OfflineComposerBar(
    machineName: String,
    machine: MachineState?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val link = machine?.link ?: LinkState.Offline
    val lastSeen = machine?.lastSeen?.takeIf { it > 0 }?.let { relativeTimeLong(it) }
    when (link) {
        LinkState.Connecting -> InfoBar(
            icon = Icons.Rounded.CloudSync,
            title = "Reconnecting to $machineName\u2026",
            body = "Showing the last known state. Messages and approvals resume once it's back.",
            modifier = modifier,
            trailing = { LoadingIndicator(modifier = Modifier.size(28.dp)) },
        )
        LinkState.Unauthorized -> InfoBar(
            icon = Icons.Rounded.LinkOff,
            title = "$machineName no longer trusts this phone",
            body = "Pair it again from Computers to control its sessions.",
            modifier = modifier,
        )
        else -> InfoBar(
            icon = Icons.Rounded.CloudOff,
            title = "$machineName is offline",
            body = buildString {
                append("Showing the last known state")
                if (lastSeen != null) append(" from ").append(lastSeen)
                append(". Messages and approvals need the computer to be reachable.")
            },
            modifier = modifier,
        ) {
            TextButton(onClick = onRetry) { Text("Retry now") }
        }
    }
}

/** Observed session without nudge support: view only, with Take over. */
@Composable
internal fun ObservedComposerBar(
    entry: SessionEntry,
    canTakeOver: Boolean,
    takingOver: Boolean,
    onTakeOver: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    val where = originLabel(session.origin)
    InfoBar(
        icon = if (session.origin == Origin.Cli) Icons.Rounded.Terminal else Icons.Rounded.Visibility,
        title = "Running in $where on ${entry.machineName}",
        body = if (canTakeOver) {
            "You're watching. Take over to send messages and answer approvals from your phone."
        } else {
            "You're watching. Reply from $where on the computer."
        },
        modifier = modifier,
        actions = if (canTakeOver) {
            { FilledTonalButton(onClick = onTakeOver, enabled = !takingOver) { BusyLabel(takingOver, "Take over") } }
        } else {
            null
        },
    )
}

/** History (or ended) session: Resume here when the bridge can. */
@Composable
internal fun ResumeComposerBar(
    entry: SessionEntry,
    canResume: Boolean,
    resuming: Boolean,
    onResume: () -> Unit,
    onCopyResumeCommand: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    InfoBar(
        icon = Icons.Rounded.History,
        title = when {
            session.control == Control.History -> "From your history"
            session.status == SessionStatus.Ended -> "This session has ended"
            else -> "This session can't take messages here"
        },
        body = when {
            canResume -> "Resume it on ${entry.machineName} to keep going from here."
            onCopyResumeCommand != null -> "Continue it on ${entry.machineName} with the resume command."
            else -> "It can't be continued from Baton."
        },
        modifier = modifier,
        actions = if (onCopyResumeCommand != null || canResume) {
            {
                if (onCopyResumeCommand != null) {
                    TextButton(onClick = onCopyResumeCommand) { Text("Copy command") }
                    Spacer(Modifier.width(4.dp))
                }
                if (canResume) {
                    Button(onClick = onResume, enabled = !resuming) { BusyLabel(resuming, "Resume here") }
                }
            }
        } else {
            null
        },
    )
}
