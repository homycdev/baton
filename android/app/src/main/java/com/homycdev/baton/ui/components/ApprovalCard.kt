package com.homycdev.baton.ui.components

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Policy
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.ApprovalQuestion
import com.homycdev.baton.data.protocol.ApprovalSource
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.tanh

/**
 * Approval request card (command / edit / tool / question / plan). Shows risk, summary, reason,
 * diff preview and a ButtonGroup of the allowed decisions; questions render selectable options.
 * When [swipeable], swipe right = allow, left = deny with Detent/Armed haptics.
 * [onDecision] receives a Decision constant, an optional message and optional question answers;
 * callers normally pass it to respondToApproval(...).
 *
 * Details:
 * - High-risk requests can't be swiped to allow; their Allow button must be held (with a ring that
 *   fills), or confirmed in a dialog when TalkBack is on.
 * - "Always" (and a plan's "Approve + auto-edit") asks for device unlock first, as PROTOCOL §5.2
 *   requires, unless respondToApproval will already ask (high risk with the setting on).
 * - [onOpen] makes the card body open the session.
 * - [inFlight]: when the caller tracks requests, pass true while this approval's decision is being
 *   sent (and after it succeeded), false otherwise; when it drops back to false the card comes back
 *   (the request failed or was cancelled). When null, the card restores itself after a timeout if
 *   it is still shown.
 */
@Composable
fun ApprovalCard(
    entry: ApprovalEntry,
    onDecision: (decision: String, message: String?, answers: Map<String, String>?) -> Unit,
    modifier: Modifier = Modifier,
    swipeable: Boolean = true,
    onOpen: (() -> Unit)? = null,
    inFlight: Boolean? = null,
) {
    val approval = entry.approval
    val container = LocalAppContainer.current
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val currentOnDecision by rememberUpdatedState(onDecision)
    val now = approvalClock()

    val kind = approval.kind
    val asksInput = kind == ApprovalKind.Question || kind == ApprovalKind.Plan
    val canAllow = Decision.ALLOW in approval.decisions
    val canAlways = Decision.ALLOW_ALWAYS in approval.decisions
    val canDeny = Decision.DENY in approval.decisions
    val highRisk = approval.risk == Risk.High && !asksInput
    val swipeEnabled = swipeable && !asksInput
    val allowBySwipe = swipeEnabled && canAllow && !highRisk
    val denyBySwipe = swipeEnabled && canDeny

    var sending by remember(entry.key) { mutableStateOf<String?>(null) }
    var collapsed by remember(entry.key) { mutableStateOf(false) }
    var sawInFlight by remember(entry.key) { mutableStateOf(false) }
    var offset by remember(entry.key) { mutableFloatStateOf(0f) }
    var showHighRiskConfirm by remember(entry.key) { mutableStateOf(false) }
    var settleJob by remember(entry.key) { mutableStateOf<Job?>(null) }
    val shownAt = remember(entry.key) { SystemClock.uptimeMillis() }
    val busy = sending != null || inFlight == true

    val form = rememberSaveable(entry.key, saver = QuestionFormState.Saver) { QuestionFormState(emptyMap()) }
    var planFeedbackOpen by rememberSaveable(entry.key) { mutableStateOf(false) }
    var planFeedback by rememberSaveable(entry.key) { mutableStateOf("") }

    fun commit(decision: String, message: String? = null, answers: Map<String, String>? = null) {
        if (sending != null || inFlight == true) return
        sending = decision
        sawInFlight = false
        currentOnDecision(decision, message, answers)
    }

    fun tap(decision: String, message: String? = null, answers: Map<String, String>? = null) {
        if (SystemClock.uptimeMillis() - shownAt < ApprovalInputGuardMs) return
        haptics.play(HapticSignature.Press)
        commit(decision, message, answers)
    }

    fun requestAlways() {
        if (sending != null || inFlight == true || SystemClock.uptimeMillis() - shownAt < ApprovalInputGuardMs) return
        haptics.play(HapticSignature.Press)
        scope.launch {
            // respondToApproval already asks for high-risk allows when the setting is on.
            val askedLater = approval.risk == Risk.High && container.settings.settings.value.confirmHighRisk
            if (!askedLater) {
                val ok = SecureConfirm.confirm(
                    context,
                    title = alwaysConfirmTitle(approval),
                    subtitle = (approval.alwaysLabel ?: approval.summary).take(140),
                )
                if (!ok) return@launch
            }
            commit(Decision.ALLOW_ALWAYS)
        }
    }

    fun restore() {
        collapsed = false
        sending = null
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(offset, 0f, animationSpec = motion.defaultSpatialSpec()) { v, _ -> offset = v }
        }
    }

    // Bring the card back if the decision didn't go through (see [inFlight]).
    LaunchedEffect(sending, inFlight) {
        if (sending == null) return@LaunchedEffect
        when (inFlight) {
            true -> {
                sawInFlight = true
                return@LaunchedEffect
            }
            false -> if (!sawInFlight) delay(ApprovalUnackedRestoreMs)
            null -> delay(ApprovalSelfRestoreMs)
        }
        restore()
    }

    // ---------------------------------------------------------------------------------- swipe
    var widthPx by remember { mutableIntStateOf(0) }
    var rawDrag by remember { mutableFloatStateOf(0f) }
    var armed by remember { mutableIntStateOf(0) }
    var notched by remember { mutableIntStateOf(0) }
    val lockLimitPx = with(density) { 28.dp.toPx() }
    val direction by remember { derivedStateOf { sign(offset) } }

    val dragState = rememberDraggableState { delta ->
        val w = widthPx.toFloat()
        if (w <= 0f) return@rememberDraggableState
        rawDrag += delta
        val dir = when {
            rawDrag > 0f -> 1
            rawDrag < 0f -> -1
            else -> 0
        }
        val open = (dir > 0 && allowBySwipe) || (dir < 0 && denyBySwipe)
        offset = if (open) swipeOffset(rawDrag, w) else lockLimitPx * tanh(rawDrag / (lockLimitPx * 4f))
        if (!open) {
            notched = 0
            armed = 0
            return@rememberDraggableState
        }
        val fraction = abs(rawDrag) / w
        if (notched != dir && fraction >= SwipeDetentFraction) {
            notched = dir
            haptics.play(HapticSignature.Detent)
        } else if (notched != 0 && fraction < SwipeDetentFraction - 0.05f) {
            notched = 0
        }
        if (armed != dir && fraction >= SwipeArmFraction) {
            armed = dir
            haptics.play(HapticSignature.Armed)
        } else if (armed != 0 && fraction < SwipeArmFraction - 0.07f) {
            armed = 0
            haptics.play(HapticSignature.Tick)
        }
    }

    fun settle() {
        val dir = armed
        armed = 0
        notched = 0
        rawDrag = 0f
        val w = widthPx.toFloat()
        settleJob?.cancel()
        settleJob = scope.launch {
            if (dir != 0 && sending == null && inFlight != true) {
                // Position commits, never velocity (no fling-to-approve).
                commit(if (dir > 0) Decision.ALLOW else Decision.DENY)
                animate(offset, dir * w * 1.15f, animationSpec = motion.defaultSpatialSpec()) { v, _ -> offset = v }
                if (sending != null) collapsed = true
            } else {
                animate(offset, 0f, animationSpec = motion.fastSpatialSpec()) { v, _ -> offset = v }
            }
        }
    }

    // ---------------------------------------------------------------------------------- look
    val tint = if (asksInput) scheme.primary else colors.risk(approval.risk)
    val tintAmount = when {
        asksInput -> 0.08f
        approval.risk == Risk.High -> 0.15f
        approval.risk == Risk.Medium -> 0.10f
        else -> 0.06f
    }
    val containerColor = lerp(scheme.surfaceContainerHigh, tint, tintAmount)
    val shape = MaterialTheme.shapes.large

    val a11yActions = if (busy || asksInput) {
        emptyList()
    } else {
        buildList {
            if (canAllow) {
                add(
                    CustomAccessibilityAction(if (highRisk) "Allow (asks to confirm)" else "Allow") {
                        if (highRisk) showHighRiskConfirm = true else commit(Decision.ALLOW)
                        true
                    },
                )
            }
            if (canAlways) add(CustomAccessibilityAction("Always allow") { requestAlways(); true })
            if (canDeny) add(CustomAccessibilityAction("Deny") { commit(Decision.DENY); true })
        }
    }

    AnimatedVisibility(
        visible = !collapsed,
        modifier = modifier,
        enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
        exit = shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
        label = "approvalCollapse",
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .onSizeChanged { widthPx = it.width }
                .draggable(
                    state = dragState,
                    orientation = Orientation.Horizontal,
                    enabled = swipeEnabled && !busy,
                    onDragStarted = {
                        settleJob?.cancel()
                        rawDrag = offset
                    },
                    onDragStopped = { settle() },
                ),
        ) {
            if (swipeEnabled && direction != 0f) {
                SwipeBackdrop(
                    allowing = direction > 0f,
                    armed = armed != 0,
                    open = if (direction > 0f) allowBySwipe else denyBySwipe,
                    highRisk = highRisk,
                    shape = shape,
                    modifier = Modifier.matchParentSize(),
                )
            }
            CardSurface(
                onClick = onOpen,
                shape = shape,
                color = containerColor,
                border = if (highRisk) BorderStroke(1.dp, colors.riskHigh.copy(alpha = 0.5f)) else null,
                modifier = Modifier
                    .fillMaxWidth()
                    // Absolute: drag deltas are screen-space, so the card follows the finger in RTL too.
                    .absoluteOffset { IntOffset(offset.roundToInt(), 0) }
                    .graphicsLayer {
                        rotationZ = if (widthPx > 0) offset / widthPx * 2.5f else 0f
                    }
                    .semantics { customActions = a11yActions },
            ) {
                Column(
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ApprovalHeader(entry, now, asksInput)
                    when (kind) {
                        ApprovalKind.Command -> CommandBody(approval)
                        ApprovalKind.Edit -> EditBody(approval)
                        ApprovalKind.Tool, ApprovalKind.Permissions -> ToolBody(approval)
                        ApprovalKind.Question -> QuestionBody(approval, form, enabled = !busy)
                        ApprovalKind.Plan -> PlanBody(approval, containerColor)
                    }
                    approval.reason?.takeIf { it.isNotBlank() }?.let { ReasonLine(it) }
                    if (canAlways && !asksInput) {
                        approval.alwaysLabel?.takeIf { it.isNotBlank() }?.let { AlwaysLine(it) }
                    }
                    if (approval.source == ApprovalSource.Hook) HookNote()

                    val pending = sending ?: if (inFlight == true) "" else null
                    AnimatedContent(
                        targetState = pending,
                        contentKey = { it != null },
                        transitionSpec = {
                            fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
                        },
                        label = "approvalActions",
                    ) { decision ->
                        if (decision != null) {
                            SendingRow(sendingLabel(decision, kind))
                        } else {
                            when (kind) {
                                ApprovalKind.Question -> QuestionActions(
                                    canDismiss = canDeny,
                                    ready = form.answers(approval.questions.orEmpty()) != null,
                                    onDismiss = { tap(Decision.DENY) },
                                    onSend = {
                                        val questions = approval.questions.orEmpty()
                                        if (questions.isEmpty()) {
                                            tap(Decision.ALLOW, message = form.text(FreeTextQuestionId).trim())
                                        } else {
                                            form.answers(questions)?.let { tap(Decision.ALLOW, answers = it) }
                                        }
                                    },
                                )
                                ApprovalKind.Plan -> PlanActions(
                                    canApprove = canAllow,
                                    canAutoEdit = canAlways,
                                    canKeepPlanning = canDeny,
                                    feedbackOpen = planFeedbackOpen,
                                    feedback = planFeedback,
                                    onFeedbackChange = { planFeedback = it },
                                    onOpenFeedback = {
                                        haptics.play(HapticSignature.Tick)
                                        planFeedbackOpen = true
                                    },
                                    onCloseFeedback = { planFeedbackOpen = false },
                                    onSendFeedback = { tap(Decision.DENY, message = planFeedback.trim().ifEmpty { null }) },
                                    onApprove = { tap(Decision.ALLOW) },
                                    onAutoEdit = { requestAlways() },
                                )
                                else -> DecisionActions(
                                    canDeny = canDeny,
                                    canAlways = canAlways,
                                    canAllow = canAllow,
                                    highRisk = highRisk,
                                    onDeny = { tap(Decision.DENY) },
                                    onAlways = { requestAlways() },
                                    onAllow = { tap(Decision.ALLOW) },
                                    onHoldComplete = { commit(Decision.ALLOW) },
                                    onRequestConfirm = { showHighRiskConfirm = true },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showHighRiskConfirm) {
        AlertDialog(
            onDismissRequest = { showHighRiskConfirm = false },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null) },
            title = { Text("Allow a high-risk action?") },
            text = {
                Text(
                    text = approval.summary.take(400),
                    style = BatonCode.small,
                    maxLines = 10,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showHighRiskConfirm = false
                    commit(Decision.ALLOW)
                }) { Text("Allow") }
            },
            dismissButton = {
                TextButton(onClick = { showHighRiskConfirm = false }) { Text("Cancel") }
            },
        )
    }
}

// ------------------------------------------------------------------------------------ surface

@Composable
private fun CardSurface(
    onClick: (() -> Unit)?,
    shape: Shape,
    color: Color,
    border: BorderStroke?,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            color = color,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = border,
            content = content,
        )
    } else {
        Surface(
            modifier = modifier,
            shape = shape,
            color = color,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = border,
            content = content,
        )
    }
}

@Composable
private fun SwipeBackdrop(
    allowing: Boolean,
    armed: Boolean,
    open: Boolean,
    highRisk: Boolean,
    shape: Shape,
    modifier: Modifier,
) {
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val accent = when {
        !open -> scheme.onSurfaceVariant
        allowing -> colors.idle
        else -> colors.error
    }
    val background by animateColorAsState(
        targetValue = when {
            !open -> scheme.surfaceContainerHighest
            armed -> accent
            else -> lerp(scheme.surfaceContainerHighest, accent, 0.28f)
        },
        animationSpec = motion.fastEffectsSpec(),
        label = "swipeBackground",
    )
    val foreground by animateColorAsState(
        targetValue = if (open && armed) scheme.surface else accent,
        animationSpec = motion.fastEffectsSpec(),
        label = "swipeForeground",
    )
    val iconScale by animateFloatAsState(
        targetValue = if (armed) 1.2f else 1f,
        animationSpec = motion.fastSpatialSpec(),
        label = "swipeIconScale",
    )
    val icon = when {
        !open -> Icons.Rounded.Lock
        allowing -> Icons.Rounded.Check
        else -> Icons.Rounded.Close
    }
    val label = when {
        !open && allowing && highRisk -> "Hold Allow to approve"
        !open -> "Use the buttons below"
        allowing -> if (armed) "Release to allow" else "Allow"
        else -> if (armed) "Release to deny" else "Deny"
    }
    Box(
        modifier
            .clip(shape)
            .background(background)
            .padding(horizontal = 24.dp),
        contentAlignment = if (allowing) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight,
    ) {
        Row(horizontalArrangement = Arrangement.Absolute.Left, verticalAlignment = Alignment.CenterVertically) {
            val iconNode: @Composable () -> Unit = {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = foreground,
                    modifier = Modifier
                        .size(24.dp)
                        .graphicsLayer {
                            scaleX = iconScale
                            scaleY = iconScale
                        },
                )
            }
            if (allowing) iconNode()
            if (allowing) Spacer(Modifier.width(10.dp))
            Text(label, style = MaterialTheme.typography.labelLarge, color = foreground, maxLines = 1)
            if (!allowing) Spacer(Modifier.width(10.dp))
            if (!allowing) iconNode()
        }
    }
}

// ------------------------------------------------------------------------------------- header

@Composable
private fun ApprovalHeader(entry: ApprovalEntry, now: Long, asksInput: Boolean) {
    val approval = entry.approval
    val scheme = MaterialTheme.colorScheme
    val project = entry.session?.projectName?.takeIf { it.isNotBlank() }
        ?: approval.cwd?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
    val where = if (project != null) "${entry.machineName} › $project" else entry.machineName
    val age = relativeTime(approval.createdAt, now).takeIf { it.isNotEmpty() }
    val expiry = approval.expiresAt?.let { expiryText(it, now) }
    val line = listOfNotNull(where, age, expiry).joinToString(" · ")
    val sessionTitle = entry.session?.title?.takeIf { it.isNotBlank() }

    Row(verticalAlignment = Alignment.Top) {
        AgentAvatar(approval.agent, status = SessionStatus.Waiting, size = 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = approvalTitle(approval),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (sessionTitle != null) {
                Text(
                    text = sessionTitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        if (asksInput) KindBadge(approval.kind) else RiskBadge(approval.risk)
    }
}

@Composable
private fun RiskBadge(risk: Risk) {
    val color = LocalBatonColors.current.risk(risk)
    val glyph = when (risk) {
        Risk.Low -> MaterialShapes.Circle
        Risk.Medium -> MaterialShapes.Diamond
        Risk.High -> MaterialShapes.Burst
    }.toShape()
    Row(
        Modifier
            .background(color.copy(alpha = 0.16f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(color, glyph))
        Spacer(Modifier.width(5.dp))
        Text(
            text = when (risk) {
                Risk.Low -> "Low risk"
                Risk.Medium -> "Medium risk"
                Risk.High -> "High risk"
            },
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
        )
    }
}

@Composable
private fun KindBadge(kind: ApprovalKind) {
    val color = MaterialTheme.colorScheme.primary
    Row(
        Modifier
            .background(color.copy(alpha = 0.14f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (kind == ApprovalKind.Plan) Icons.Rounded.Checklist else Icons.Rounded.QuestionAnswer,
            contentDescription = null,
            modifier = Modifier.size(12.dp),
            tint = color,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = if (kind == ApprovalKind.Plan) "Plan" else "Question",
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1,
        )
    }
}

// --------------------------------------------------------------------------------------- body

@Composable
private fun CommandBody(approval: Approval) {
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    var expanded by rememberSaveable(approval.id, "command") { mutableStateOf(false) }
    var overflows by remember(approval.id) { mutableStateOf(false) }
    val prompt = scheme.primary
    val text = remember(approval.summary, prompt) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = prompt, fontWeight = FontWeight.Bold)) { append("$ ") }
            append(approval.summary)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(colors.codeBg)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = text,
                style = BatonCode.body,
                color = scheme.onSurface,
                maxLines = if (expanded) Int.MAX_VALUE else CommandPreviewLines,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
            )
            approval.cwd?.takeIf { it.isNotBlank() }?.let { cwd ->
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = "In folder",
                        modifier = Modifier.size(12.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = shortPath(cwd),
                        style = BatonCode.tiny,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (overflows || expanded) {
            ExpandToggle(expanded, onToggle = { expanded = !expanded }, more = "Show full command", less = "Show less")
        }
        DetailBlock(
            detail = approval.detail?.takeIf { it.isNotBlank() && it.trim() != approval.summary.trim() },
            key = approval.id,
        )
    }
}

@Composable
private fun EditBody(approval: Approval) {
    val colors = LocalBatonColors.current
    val scheme = MaterialTheme.colorScheme
    val diff = approval.diff?.takeIf { it.isNotBlank() }
    val stats = remember(diff) { diff?.let(::diffStats) }
    val lineCount = remember(diff) { diff?.lineSequence()?.count() ?: 0 }
    var full by rememberSaveable(approval.id, "diff") { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = shortPath(approval.summary),
                style = BatonCode.small,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (stats != null) {
                Spacer(Modifier.width(8.dp))
                DiffStat(stats.first, stats.second)
            }
        }
        if (diff != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.codeBg),
            ) {
                DiffView(
                    diff = diff,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = if (full) Int.MAX_VALUE else DiffPreviewLines,
                )
            }
            if (lineCount > DiffPreviewLines) {
                ExpandToggle(full, onToggle = { full = !full }, more = "Show full diff ($lineCount lines)", less = "Show less")
            }
        } else {
            DetailBlock(detail = approval.detail, key = approval.id)
        }
    }
}

@Composable
private fun DiffStat(added: Int, removed: Int) {
    val colors = LocalBatonColors.current
    Row(
        Modifier.semantics(mergeDescendants = true) {
            contentDescription = "$added ${if (added == 1) "line" else "lines"} added, $removed removed"
        },
    ) {
        Text("+$added", style = BatonCode.small.copy(fontWeight = FontWeight.Bold), color = colors.diffAddFg)
        Spacer(Modifier.width(6.dp))
        Text("−$removed", style = BatonCode.small.copy(fontWeight = FontWeight.Bold), color = colors.diffDelFg)
    }
}

@Composable
private fun ToolBody(approval: Approval) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                imageVector = if (approval.kind == ApprovalKind.Permissions) Icons.Rounded.Policy else Icons.Rounded.Extension,
                contentDescription = null,
                modifier = Modifier.padding(top = 1.dp).size(18.dp),
                tint = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = approval.summary,
                style = BatonCode.small,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DetailBlock(detail = approval.detail, key = approval.id)
    }
}

@Composable
private fun DetailBlock(detail: String?, key: String) {
    if (detail.isNullOrBlank()) return
    val colors = LocalBatonColors.current
    var open by rememberSaveable(key, "detail") { mutableStateOf(false) }
    Column {
        ExpandToggle(open, onToggle = { open = !open }, more = "Show details", less = "Hide details")
        AnimatedVisibility(visible = open, label = "approvalDetail") {
            Text(
                text = headAndTail(detail),
                style = BatonCode.small,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .background(colors.codeBg)
                    .padding(12.dp),
            )
        }
    }
}

@Composable
private fun PlanBody(approval: Approval, containerColor: Color) {
    val plan = approval.detail?.takeIf { it.isNotBlank() } ?: approval.summary
    var expanded by rememberSaveable(approval.id, "plan") { mutableStateOf(false) }
    var overflows by remember(approval.id) { mutableStateOf(false) }
    val maxPx = with(LocalDensity.current) { PlanPreviewHeight.roundToPx() }
    Column {
        Box(
            Modifier
                .fillMaxWidth()
                .then(if (expanded) Modifier else Modifier.heightIn(max = PlanPreviewHeight))
                .clipToBounds(),
        ) {
            MarkdownText(
                text = plan,
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(align = Alignment.Top, unbounded = true)
                    .onSizeChanged { overflows = it.height > maxPx },
            )
            if (!expanded && overflows) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(56.dp)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, containerColor))),
                )
            }
        }
        if (overflows) {
            ExpandToggle(expanded, onToggle = { expanded = !expanded }, more = "Show full plan", less = "Show less")
        }
    }
}

@Composable
private fun QuestionBody(approval: Approval, form: QuestionFormState, enabled: Boolean) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val questions = approval.questions.orEmpty()
    if (questions.isEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (approval.summary.isNotBlank()) {
                Text(approval.summary, style = MaterialTheme.typography.bodyLarge)
            }
            OutlinedTextField(
                value = form.text(FreeTextQuestionId),
                onValueChange = { form.setText(FreeTextQuestionId, it) },
                enabled = enabled,
                placeholder = { Text("Type your answer") },
                minLines = 1,
                maxLines = 5,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        questions.forEach { q ->
            val selected = form.selected(q.id)
            val otherOn = form.otherOn(q.id)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!q.header.isNullOrBlank() || q.multiSelect) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        q.header?.takeIf { it.isNotBlank() }?.let { header ->
                            Text(
                                text = header,
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSecondaryContainer,
                                maxLines = 1,
                                modifier = Modifier
                                    .background(scheme.secondaryContainer, CircleShape)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                        }
                        if (q.multiSelect) {
                            Text("Choose any", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                        }
                    }
                }
                Text(q.question, style = MaterialTheme.typography.bodyLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    q.options.forEach { option ->
                        val isOn = option.label in selected
                        FilterChip(
                            selected = isOn,
                            onClick = {
                                haptics.play(HapticSignature.Tick)
                                form.toggle(q, option.label)
                            },
                            enabled = enabled,
                            label = { Text(option.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = if (isOn) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
                            } else {
                                null
                            },
                        )
                    }
                    FilterChip(
                        selected = otherOn,
                        onClick = {
                            haptics.play(HapticSignature.Tick)
                            form.toggleOther(q)
                        },
                        enabled = enabled,
                        label = { Text("Other…") },
                        leadingIcon = {
                            Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize))
                        },
                    )
                }
                q.options.filter { it.label in selected && !it.description.isNullOrBlank() }.forEach { option ->
                    Text(
                        text = "${option.label} — ${option.description}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                AnimatedVisibility(visible = otherOn, label = "otherAnswer") {
                    OutlinedTextField(
                        value = form.text(q.id),
                        onValueChange = { form.setText(q.id, it) },
                        enabled = enabled,
                        placeholder = { Text("Type your answer") },
                        minLines = 1,
                        maxLines = 5,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReasonLine(reason: String) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.height(IntrinsicSize.Min)) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(scheme.outlineVariant, CircleShape),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = reason,
            style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
            color = scheme.onSurfaceVariant,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AlwaysLine(label: String) {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Autorenew, contentDescription = null, modifier = Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(
            text = "Always: $label",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HookNote() {
    val scheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(14.dp), tint = scheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Text(
            text = "Also waiting in the terminal · first answer wins",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ExpandToggle(expanded: Boolean, onToggle: () -> Unit, more: String, less: String) {
    TextButton(
        onClick = onToggle,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(if (expanded) less else more, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
    }
}

// ------------------------------------------------------------------------------------ actions

@Composable
private fun SendingRow(label: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = ApprovalButtonHeight)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LoadingIndicator(modifier = Modifier.size(32.dp))
        Spacer(Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ButtonContent(icon: ImageVector, text: String) {
    Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun DecisionActions(
    canDeny: Boolean,
    canAlways: Boolean,
    canAllow: Boolean,
    highRisk: Boolean,
    onDeny: () -> Unit,
    onAlways: () -> Unit,
    onAllow: () -> Unit,
    onHoldComplete: () -> Unit,
    onRequestConfirm: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val denySource = remember { MutableInteractionSource() }
    val alwaysSource = remember { MutableInteractionSource() }
    val allowSource = remember { MutableInteractionSource() }
    ButtonGroup(
        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState = menuState) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (canDeny) {
            customItem(
                buttonGroupContent = {
                    OutlinedButton(
                        onClick = onDeny,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .weight(1f)
                            .animateWidth(denySource)
                            .heightIn(min = ApprovalButtonHeight),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.onSurface),
                        interactionSource = denySource,
                    ) { ButtonContent(Icons.Rounded.Close, "Deny") }
                },
                menuContent = { state ->
                    DropdownMenuItem(
                        text = { Text("Deny") },
                        onClick = {
                            state.dismiss()
                            onDeny()
                        },
                        leadingIcon = { Icon(Icons.Rounded.Close, contentDescription = null) },
                    )
                },
            )
        }
        if (canAlways) {
            customItem(
                buttonGroupContent = {
                    FilledTonalButton(
                        onClick = onAlways,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .weight(1f)
                            .animateWidth(alwaysSource)
                            .heightIn(min = ApprovalButtonHeight),
                        interactionSource = alwaysSource,
                    ) { ButtonContent(Icons.Rounded.Autorenew, "Always") }
                },
                menuContent = { state ->
                    DropdownMenuItem(
                        text = { Text("Always allow") },
                        onClick = {
                            state.dismiss()
                            onAlways()
                        },
                        leadingIcon = { Icon(Icons.Rounded.Autorenew, contentDescription = null) },
                    )
                },
            )
        }
        if (canAllow) {
            customItem(
                buttonGroupContent = {
                    if (highRisk) {
                        HoldToAllowButton(
                            onConfirmed = onHoldComplete,
                            onRequestConfirm = onRequestConfirm,
                            interactionSource = allowSource,
                            modifier = Modifier
                                .weight(1.5f)
                                .animateWidth(allowSource)
                                .heightIn(min = ApprovalButtonHeight),
                        )
                    } else {
                        Button(
                            onClick = onAllow,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .weight(1f)
                                .animateWidth(allowSource)
                                .heightIn(min = ApprovalButtonHeight),
                            interactionSource = allowSource,
                        ) { ButtonContent(Icons.Rounded.Check, "Allow") }
                    }
                },
                menuContent = { state ->
                    DropdownMenuItem(
                        text = { Text(if (highRisk) "Allow…" else "Allow") },
                        onClick = {
                            state.dismiss()
                            if (highRisk) onRequestConfirm() else onAllow()
                        },
                        leadingIcon = { Icon(Icons.Rounded.Check, contentDescription = null) },
                    )
                },
            )
        }
    }
}

@Composable
private fun QuestionActions(
    canDismiss: Boolean,
    ready: Boolean,
    onDismiss: () -> Unit,
    onSend: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val dismissSource = remember { MutableInteractionSource() }
    val sendSource = remember { MutableInteractionSource() }
    ButtonGroup(
        overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState = menuState) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (canDismiss) {
            customItem(
                buttonGroupContent = {
                    OutlinedButton(
                        onClick = onDismiss,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier
                            .weight(1f)
                            .animateWidth(dismissSource)
                            .heightIn(min = ApprovalButtonHeight),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.onSurface),
                        interactionSource = dismissSource,
                    ) { ButtonContent(Icons.Rounded.Close, "Dismiss") }
                },
                menuContent = { state ->
                    DropdownMenuItem(
                        text = { Text("Dismiss") },
                        onClick = {
                            state.dismiss()
                            onDismiss()
                        },
                    )
                },
            )
        }
        customItem(
            buttonGroupContent = {
                Button(
                    onClick = onSend,
                    enabled = ready,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .weight(1.4f)
                        .animateWidth(sendSource)
                        .heightIn(min = ApprovalButtonHeight),
                    interactionSource = sendSource,
                ) { ButtonContent(Icons.AutoMirrored.Rounded.Send, "Send answer") }
            },
            menuContent = { state ->
                DropdownMenuItem(
                    text = { Text("Send answer") },
                    enabled = ready,
                    onClick = {
                        state.dismiss()
                        onSend()
                    },
                )
            },
        )
    }
}

@Composable
private fun PlanActions(
    canApprove: Boolean,
    canAutoEdit: Boolean,
    canKeepPlanning: Boolean,
    feedbackOpen: Boolean,
    feedback: String,
    onFeedbackChange: (String) -> Unit,
    onOpenFeedback: () -> Unit,
    onCloseFeedback: () -> Unit,
    onSendFeedback: () -> Unit,
    onApprove: () -> Unit,
    onAutoEdit: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val leftSource = remember { MutableInteractionSource() }
    val rightSource = remember { MutableInteractionSource() }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (feedbackOpen) {
            OutlinedTextField(
                value = feedback,
                onValueChange = onFeedbackChange,
                label = { Text("What should change?") },
                minLines = 2,
                maxLines = 6,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            ButtonGroup(
                overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState = menuState) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                customItem(
                    buttonGroupContent = {
                        OutlinedButton(
                            onClick = onCloseFeedback,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .weight(1f)
                                .animateWidth(leftSource)
                                .heightIn(min = ApprovalButtonHeight),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.onSurface),
                            interactionSource = leftSource,
                        ) { Text("Cancel", maxLines = 1) }
                    },
                    menuContent = { state ->
                        DropdownMenuItem(text = { Text("Cancel") }, onClick = { state.dismiss(); onCloseFeedback() })
                    },
                )
                customItem(
                    buttonGroupContent = {
                        Button(
                            onClick = onSendFeedback,
                            shapes = ButtonDefaults.shapes(),
                            modifier = Modifier
                                .weight(1.4f)
                                .animateWidth(rightSource)
                                .heightIn(min = ApprovalButtonHeight),
                            interactionSource = rightSource,
                        ) { ButtonContent(Icons.AutoMirrored.Rounded.Send, "Send feedback") }
                    },
                    menuContent = { state ->
                        DropdownMenuItem(text = { Text("Send feedback") }, onClick = { state.dismiss(); onSendFeedback() })
                    },
                )
            }
        } else {
            if (canApprove && canAutoEdit) {
                FilledTonalButton(
                    onClick = onAutoEdit,
                    shapes = ButtonDefaults.shapes(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ApprovalButtonHeight),
                ) { ButtonContent(Icons.Rounded.AutoAwesome, "Approve + auto-edit") }
            }
            ButtonGroup(
                overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState = menuState) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (canKeepPlanning) {
                    customItem(
                        buttonGroupContent = {
                            OutlinedButton(
                                onClick = onOpenFeedback,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .animateWidth(leftSource)
                                    .heightIn(min = ApprovalButtonHeight),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.onSurface),
                                interactionSource = leftSource,
                            ) { ButtonContent(Icons.Rounded.EditNote, "Keep planning") }
                        },
                        menuContent = { state ->
                            DropdownMenuItem(text = { Text("Keep planning") }, onClick = { state.dismiss(); onOpenFeedback() })
                        },
                    )
                }
                if (canApprove) {
                    customItem(
                        buttonGroupContent = {
                            Button(
                                onClick = onApprove,
                                shapes = ButtonDefaults.shapes(),
                                modifier = Modifier
                                    .weight(1f)
                                    .animateWidth(rightSource)
                                    .heightIn(min = ApprovalButtonHeight),
                                interactionSource = rightSource,
                            ) { ButtonContent(Icons.Rounded.Check, "Approve") }
                        },
                        menuContent = { state ->
                            DropdownMenuItem(text = { Text("Approve") }, onClick = { state.dismiss(); onApprove() })
                        },
                    )
                }
            }
        }
    }
}

/**
 * Allow for high-risk requests: press and hold until the wavy ring fills. A plain tap only hints;
 * with TalkBack (no press-and-hold) a tap asks for confirmation in a dialog instead.
 */
@Composable
private fun HoldToAllowButton(
    onConfirmed: () -> Unit,
    onRequestConfirm: () -> Unit,
    interactionSource: MutableInteractionSource,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val springBack = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val pressed by interactionSource.collectIsPressedAsState()
    val progress = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf(false) }
    val confirmed by rememberUpdatedState(onConfirmed)

    LaunchedEffect(pressed) {
        if (done) return@LaunchedEffect
        if (pressed) {
            haptics.play(HapticSignature.Press)
            progress.animateTo(1f, tween(HoldToAllowMillis, easing = LinearEasing))
            done = true
            haptics.play(HapticSignature.Armed)
            confirmed()
        } else if (progress.value > 0f) {
            progress.animateTo(0f, springBack)
        }
    }
    LaunchedEffect(hint) {
        if (hint) {
            delay(2_000)
            hint = false
        }
    }

    val strokePx = with(density) { 3.dp.toPx() }
    Button(
        onClick = {
            if (done) return@Button
            if (touchExplorationOn(context)) {
                onRequestConfirm()
            } else {
                hint = true
                haptics.play(HapticSignature.Tick)
            }
        },
        shapes = ButtonDefaults.shapes(),
        modifier = modifier,
        colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError),
        contentPadding = PaddingValues(start = 10.dp, end = 16.dp),
        interactionSource = interactionSource,
    ) {
        Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
            val ink = LocalContentColor.current
            CircularWavyProgressIndicator(
                progress = { progress.value },
                modifier = Modifier.size(26.dp),
                color = ink,
                trackColor = ink.copy(alpha = 0.28f),
                stroke = Stroke(width = strokePx, cap = StrokeCap.Round),
                trackStroke = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            Icon(Icons.Rounded.Fingerprint, contentDescription = null, modifier = Modifier.size(14.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(if (hint) "Keep holding" else "Hold to allow", maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ----------------------------------------------------------------------------------- question

/** Selections, "Other" toggles and free text per question; survives configuration changes. */
@Stable
private class QuestionFormState(initial: Map<String, String>) {
    private val values = mutableStateMapOf<String, String>().apply { putAll(initial) }

    fun selected(id: String): Set<String> =
        values["s:$id"]?.split(Sep)?.filterTo(LinkedHashSet()) { it.isNotEmpty() } ?: emptySet()

    fun otherOn(id: String): Boolean = values["o:$id"] == "1"

    fun text(id: String): String = values["t:$id"].orEmpty()

    fun setText(id: String, text: String) {
        values["t:$id"] = text
    }

    fun toggle(q: ApprovalQuestion, label: String) {
        val current = selected(q.id)
        val next = when {
            q.multiSelect -> if (label in current) current - label else current + label
            label in current -> emptySet()
            else -> setOf(label)
        }
        values["s:${q.id}"] = next.joinToString(Sep)
        if (!q.multiSelect && next.isNotEmpty()) values["o:${q.id}"] = "0"
    }

    fun toggleOther(q: ApprovalQuestion) {
        val on = !otherOn(q.id)
        values["o:${q.id}"] = if (on) "1" else "0"
        if (on && !q.multiSelect) values["s:${q.id}"] = ""
    }

    /** `{questionId: label | "a, b" | free text}`, or null while any question is unanswered. */
    fun answers(questions: List<ApprovalQuestion>): Map<String, String>? {
        if (questions.isEmpty()) return if (text(FreeTextQuestionId).isBlank()) null else emptyMap()
        val out = LinkedHashMap<String, String>()
        for (q in questions) {
            val chosen = selected(q.id)
            val parts = q.options.map { it.label }.filter { it in chosen }.toMutableList()
            if (otherOn(q.id)) text(q.id).trim().takeIf { it.isNotEmpty() }?.let { parts += it }
            if (parts.isEmpty()) return null
            out[q.id] = if (q.multiSelect) parts.joinToString(", ") else parts.first()
        }
        return out
    }

    fun snapshot(): HashMap<String, String> = HashMap(values)

    companion object {
        const val Sep = "\u001F"
        val Saver: Saver<QuestionFormState, HashMap<String, String>> = Saver(
            save = { it.snapshot() },
            restore = { QuestionFormState(it) },
        )
    }
}

// ------------------------------------------------------------------------------------ helpers

/** Ticks every 30 s while visible, for "2m" ages and expiry countdowns. */
@Composable
private fun approvalClock(): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(System.currentTimeMillis(), lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(30_000L)
            }
        }
    }
    return now
}

private fun touchExplorationOn(context: Context): Boolean =
    context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

/** 1:1 until the detent, then half speed (resistance). */
private fun swipeOffset(raw: Float, width: Float): Float {
    val t = width * SwipeDetentFraction
    val a = abs(raw)
    val v = if (a <= t) a else t + (a - t) * 0.5f
    return sign(raw) * v
}

private fun diffStats(diff: String): Pair<Int, Int> {
    var added = 0
    var removed = 0
    diff.lineSequence().forEach { line ->
        when {
            line.startsWith("+++") || line.startsWith("---") -> Unit
            line.startsWith("+") -> added++
            line.startsWith("-") -> removed++
        }
    }
    return added to removed
}

private fun approvalTitle(approval: Approval): String = approval.title.ifBlank {
    when (approval.kind) {
        ApprovalKind.Command -> "Run command"
        ApprovalKind.Edit -> "Edit file"
        ApprovalKind.Tool -> "Use a tool"
        ApprovalKind.Question -> "${approval.agent.displayName} has a question"
        ApprovalKind.Plan -> "Approve plan"
        ApprovalKind.Permissions -> "Permission request"
    }
}

private fun alwaysConfirmTitle(approval: Approval): String =
    if (approval.kind == ApprovalKind.Plan) "Approve and switch to Auto-edit?" else "Always allow this?"

private fun sendingLabel(decision: String, kind: ApprovalKind): String = when (kind) {
    ApprovalKind.Question -> if (decision == Decision.DENY) "Dismissing…" else "Sending answer…"
    ApprovalKind.Plan -> when (decision) {
        Decision.DENY -> "Sending feedback…"
        Decision.ALLOW_ALWAYS -> "Approving with auto-edit…"
        "" -> "Sending…"
        else -> "Approving plan…"
    }
    else -> when (decision) {
        Decision.DENY -> "Denying…"
        Decision.ALLOW_ALWAYS -> "Allowing and saving the rule…"
        "" -> "Sending…"
        else -> "Allowing…"
    }
}

private fun expiryText(expiresAt: Long, now: Long): String {
    val left = expiresAt - now
    val minutes = left / 60_000L
    return when {
        left <= 0L -> "expired"
        minutes < 1L -> "expires in <1m"
        minutes < 60L -> "expires in ${minutes}m"
        else -> "expires in ${minutes / 60}h"
    }
}

private const val ApprovalInputGuardMs = 400L
private const val ApprovalUnackedRestoreMs = 1_500L
private const val ApprovalSelfRestoreMs = 12_000L
private const val SwipeDetentFraction = 0.35f
private const val SwipeArmFraction = 0.55f
private const val HoldToAllowMillis = 700
private const val CommandPreviewLines = 6
private const val DiffPreviewLines = 10
private const val DetailMaxChars = 4_000

/** Never hide the end of a long command or input: keep both ends and say how much was left out. */
private fun headAndTail(text: String): String {
    if (text.length <= DetailMaxChars) return text
    val half = DetailMaxChars / 2
    return text.take(half) + "\n… [${text.length - 2 * half} more characters] …\n" + text.takeLast(half)
}
private const val FreeTextQuestionId = "__baton_free_text__"
private val ApprovalButtonHeight = 48.dp
private val PlanPreviewHeight = 280.dp
