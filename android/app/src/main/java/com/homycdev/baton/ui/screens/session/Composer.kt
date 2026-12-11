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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.SuggestionChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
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
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.screens.offline.rememberPhoneOnline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/* The composer (DESIGN §7) and the bars that replace it when the session can't take messages. */

/**
 * Pill composer: a multi-line field (Enter makes a new line; the button sends), the settings row
 * (mode · effort · Ultracode · model), mic, and Send. While the agent works the button morphs into
 * Stop; with a draft typed, Stop stays next to Send (audit M1) and Send queues (Claude) or steers
 * (Codex) the message. [nudge] = observed session that accepts notes from Baton.
 *
 * [lastAssistantText] picks contextual quick replies; [onFocusChange] tells the approval dock
 * whether the keyboard belongs to this field.
 */
@Composable
internal fun SessionComposer(
    entry: SessionEntry,
    agentInfo: AgentInfo?,
    nudge: Boolean,
    draftState: MutableState<TextFieldValue>,
    actions: SessionActions,
    modifier: Modifier = Modifier,
    lastAssistantText: String? = null,
    onFocusChange: (Boolean) -> Unit = {},
    onTakeOver: (() -> Unit)? = null,
) {
    val session = entry.session
    val caps = session.capabilities
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val agent = session.agent
    var draft by draftState
    var showModes by remember { mutableStateOf(false) }
    var showEffort by remember { mutableStateOf(false) }
    var showModels by remember { mutableStateOf(false) }

    val running = session.status == SessionStatus.Running
    val hasText = draft.text.isNotBlank()
    val canInterrupt = caps.interrupt && running
    val emptyStop = canInterrupt && !hasText
    val modeChoices = remember(agent, agentInfo) { modeChoices(agent, agentInfo) }
    val models = agentInfo?.models.orEmpty()
    val efforts = agentInfo?.efforts.orEmpty()
    val canSetMode = caps.setMode && !nudge
    val canSetModel = caps.setModel && !nudge && models.isNotEmpty()
    val canSetEffort = caps.setEffort && !nudge && efforts.isNotEmpty()
    val canUltracode = caps.ultracode && !nudge
    val ultracodeOn = session.ultracode == true
    val bigFont = LocalDensity.current.fontScale >= 1.5f

    fun submit(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        haptics.play(HapticSignature.Press)
        draft = TextFieldValue("")
        actions.send(trimmed, nudge = nudge)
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
        if (nudge) NudgeBanner(entry, onTakeOver = onTakeOver?.takeIf { caps.takeover }, takingOver = actions.takingOver)

        // Quick replies go into the field; a second tap on the same chip sends it (audit m8).
        val replies = remember(session.status, lastAssistantText) { SessionText.quickReplies(session.status, lastAssistantText) }
        val picked = replies.firstOrNull { it.message == draft.text }
        AnimatedVisibility(
            visible = !nudge && caps.send && replies.isNotEmpty() && (!hasText || picked != null),
            enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                contentPadding = PaddingValues(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(replies, key = { it.label }) { reply ->
                    val isPicked = reply == picked
                    SuggestionChip(
                        onClick = {
                            haptics.play(HapticSignature.Tick)
                            if (isPicked) submit(reply.message) else draft = TextFieldValue(reply.message, TextRange(reply.message.length))
                        },
                        label = {
                            Text(if (isPicked) "${reply.label} · tap to send" else reply.label)
                        },
                        icon = if (isPicked) {
                            { Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                        shape = RoundedCornerShape(10.dp),
                        colors = if (isPicked) {
                            SuggestionChipDefaults.suggestionChipColors(
                                containerColor = scheme.primaryContainer,
                                labelColor = scheme.onPrimaryContainer,
                                iconContentColor = scheme.onPrimaryContainer,
                            )
                        } else {
                            SuggestionChipDefaults.suggestionChipColors(containerColor = scheme.surfaceContainerLow)
                        },
                        modifier = Modifier
                            .animateItem()
                            .semantics {
                                selected = isPicked
                                if (isPicked) contentDescription = "${reply.label}, in the message field. Tap again to send"
                            },
                    )
                }
            }
        }

        val borderWidth by animateFloatAsState(if (ultracodeOn) 1.5f else 1f, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "composerBorder")
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = scheme.surfaceContainerHigh,
            shadowElevation = 3.dp,
            border = if (ultracodeOn) BorderStroke(borderWidth.dp, ultracodeBrush()) else BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 6.dp)) {
                val placeholder = SessionText.placeholder(agent, nudge, running)
                val textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface)
                // The field with its buttons (mic, Stop, Send) on one line; the settings get a full line of their own
                // below, so no setting hides behind Send or ends the row cut in half (ux-02).
                Row(verticalAlignment = Alignment.Bottom) {
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        textStyle = textStyle,
                        cursorBrush = SolidColor(scheme.primary),
                        // Enter makes a new line; only the button sends (audit m7).
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Default),
                        minLines = 1,
                        maxLines = 6,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .padding(start = 12.dp, end = 4.dp, top = 12.dp, bottom = 12.dp)
                            .onFocusChanged { onFocusChange(it.isFocused) }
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
                    if (speechAvailable && !(running && hasText)) {
                        IconButton(onClick = {
                            haptics.play(HapticSignature.Tick)
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Talk to ${agent.displayName}")
                            try {
                                speechLauncher.launch(intent)
                            } catch (e: ActivityNotFoundException) {
                                actions.message("Voice input isn't available on this phone.")
                            }
                        }) {
                            Icon(Icons.Rounded.Mic, contentDescription = "Dictate", tint = scheme.onSurfaceVariant)
                        }
                    }
                    // Stop stays one tap away while a draft is typed (audit M1).
                    AnimatedVisibility(
                        visible = canInterrupt && hasText,
                        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + expandHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + shrinkHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()),
                    ) {
                        FilledTonalIconButton(
                            onClick = actions::interrupt,
                            enabled = !actions.stopping,
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = scheme.inverseSurface.copy(alpha = 0.12f),
                                contentColor = scheme.onSurface,
                            ),
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = "Stop ${agent.displayName}")
                        }
                    }
                    // What Send does now: "Queue" (Claude takes it when the turn ends) or "Steer" (Codex).
                    AnimatedVisibility(
                        visible = running && hasText && !nudge && !bigFont,
                        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + expandHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()),
                        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + shrinkHorizontally(MaterialTheme.motionScheme.fastSpatialSpec()),
                    ) {
                        Text(
                            text = SessionText.busyVerb(agent),
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.primary,
                            modifier = Modifier.padding(start = 4.dp, end = 6.dp, bottom = 14.dp),
                        )
                    }
                    SendStopButton(
                        stop = emptyStop,
                        enabled = if (emptyStop) !actions.stopping else hasText,
                        sendLabel = SessionText.sendLabel(agent, nudge, running),
                        stopLabel = "Stop ${agent.displayName}",
                        onClick = {
                            if (emptyStop) actions.interrupt() else submit(draft.text)
                        },
                    )
                }
                val hasSettings = canSetMode || canSetEffort || canUltracode || canSetModel
                if (hasSettings) {
                    // Every setting whole: they wrap onto a second line rather than scroll out of sight.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (canSetMode) {
                            ModeChip(
                                label = modeLabel(agent, session.mode, modeChoices),
                                choice = modeChoices.firstOrNull { it.id == session.mode },
                                onClick = {
                                    haptics.play(HapticSignature.Tick)
                                    showModes = true
                                },
                            )
                        }
                        if (canSetEffort) {
                            EffortChip(
                                efforts = efforts,
                                current = session.effort ?: agentInfo?.defaultEffort,
                                onClick = {
                                    haptics.play(HapticSignature.Tick)
                                    showEffort = true
                                },
                            )
                        }
                        if (canUltracode) {
                            UltracodeChip(
                                on = ultracodeOn,
                                busy = actions.ultracodeBusy,
                                onToggle = { on ->
                                    haptics.play(HapticSignature.Tick)
                                    actions.setUltracode(on)
                                },
                            )
                        }
                        if (canSetModel) {
                            ModelChip(
                                models = models,
                                current = session.model,
                                expanded = showModels,
                                onOpen = {
                                    haptics.play(HapticSignature.Tick)
                                    showModels = true
                                },
                                onDismiss = { showModels = false },
                                onPick = { model ->
                                    showModels = false
                                    if (model.id != session.model) actions.setModel(model)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showModes) {
        ModeSheet(
            agent = agent,
            choices = modeChoices,
            currentId = session.mode,
            canSetMode = canSetMode,
            ultracode = if (canUltracode) ultracodeOn else null,
            onUltracode = { on ->
                haptics.play(HapticSignature.Tick)
                actions.setUltracode(on)
            },
            onDismiss = { showModes = false },
            onPick = { choice ->
                showModes = false
                if (choice.id != session.mode) actions.setMode(choice, agent.displayName)
            },
        )
    }
    if (showEffort) {
        EffortSheet(
            agent = agent,
            efforts = efforts,
            current = session.effort,
            defaultEffort = agentInfo?.defaultEffort,
            onDismiss = { showEffort = false },
            onPick = { effort ->
                showEffort = false
                if (effort != session.effort) actions.setEffort(effort)
            },
        )
    }
}

/** Observed session that takes nudges: where it runs, its real status, and Take over (audit m11). */
@Composable
private fun NudgeBanner(entry: SessionEntry, onTakeOver: (() -> Unit)?, takingOver: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val session = entry.session
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 6.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (session.origin == Origin.Cli) Icons.Rounded.Terminal else Icons.Rounded.Campaign,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(
                Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(
                    text = SessionText.observedTitle(session.origin, session.agent, entry.machineName),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.onSurface,
                )
                Text(
                    text = SessionText.observedStatus(session.agent, session.status, session.origin) + ". Messages arrive as a note from Baton.",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            if (onTakeOver != null) {
                TextButton(onClick = onTakeOver, enabled = !takingOver) { BusyLabel(takingOver, "Take over") }
            }
        }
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

/** Send ↔ Stop: Circle ↔ MaterialShapes.Square morph with an icon crossfade (DESIGN §5). */
@Composable
private fun SendStopButton(stop: Boolean, enabled: Boolean, sendLabel: String, stopLabel: String, onClick: () -> Unit) {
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
            .semantics { contentDescription = if (stop) stopLabel else sendLabel },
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
        BusyGlyph(modifier = Modifier.size(20.dp), color = LocalContentColor.current)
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
    val phoneOnline = rememberPhoneOnline()
    when {
        // The phone has no network at all: say so instead of blaming the computer (audit m12).
        !phoneOnline && link != LinkState.Unauthorized -> InfoBar(
            icon = Icons.Rounded.CloudOff,
            title = "This phone is offline",
            body = buildString {
                append("Showing the last known state of $machineName")
                if (lastSeen != null) append(" from ").append(lastSeen)
                append(". Messages and approvals resume when the phone is back online.")
            },
            modifier = modifier,
        )
        link == LinkState.Connecting -> InfoBar(
            icon = Icons.Rounded.CloudSync,
            title = "Reconnecting to $machineName…",
            body = "Showing the last known state. Messages and approvals resume once it's back.",
            modifier = modifier,
            trailing = { BusyGlyph(modifier = Modifier.size(28.dp)) },
        )
        link == LinkState.Unauthorized -> InfoBar(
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

/** Observed session without nudge support: view only, with Take over (audit m11 wording). */
@Composable
internal fun ObservedComposerBar(
    entry: SessionEntry,
    canTakeOver: Boolean,
    takingOver: Boolean,
    onTakeOver: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val session = entry.session
    val where = SessionText.originName(session.origin, session.agent)
    InfoBar(
        icon = if (session.origin == Origin.Cli) Icons.Rounded.Terminal else Icons.Rounded.Visibility,
        title = SessionText.observedTitle(session.origin, session.agent, entry.machineName),
        body = SessionText.observedStatus(session.agent, session.status, session.origin) + ". " + if (canTakeOver) {
            "Take over to send messages and answer approvals from your phone."
        } else {
            "You're watching; reply in $where on the computer."
        },
        modifier = modifier,
        actions = if (canTakeOver) {
            {
                FilledTonalButton(onClick = onTakeOver, enabled = !takingOver) {
                    if (!takingOver) {
                        Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    BusyLabel(takingOver, "Take over")
                }
            }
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
