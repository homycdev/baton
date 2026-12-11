package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FrontHand
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.ApprovalCard
import com.homycdev.baton.ui.components.rememberApprovalForms
import com.homycdev.baton.ui.theme.LocalBatonColors

/**
 * This session's pending approvals, docked above the composer: one request at a time as a compact
 * ApprovalCard (not swipeable here), with arrows to page through several.
 *
 * - Typed answers, picks and notes live outside the card (keyed by approval), so collapsing the
 *   dock or paging never loses them (audit B1).
 * - It folds to its header while the keyboard is up for the message field, never while you type
 *   into the dock itself; [onFocusChange] tells the screen when the dock has the focus.
 * - At most [maxHeight] tall: the card's body scrolls and its buttons stay in view (audit M5).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApprovalDock(
    approvals: List<ApprovalEntry>,
    busyKeys: Set<String>,
    onDecision: (entry: ApprovalEntry, decision: String, message: String?, answers: Map<String, String>?) -> Unit,
    composerFocused: Boolean,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    onFocusChange: (Boolean) -> Unit = {},
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val motion = MaterialTheme.motionScheme
    val forms = rememberApprovalForms()
    var userCollapsed by rememberSaveable { mutableStateOf(false) }
    var index by rememberSaveable { mutableIntStateOf(0) }
    var forward by rememberSaveable { mutableStateOf(true) }
    val imeVisible = WindowInsets.isImeVisible
    val collapsed = userCollapsed || (imeVisible && composerFocused)
    val shown = index.coerceIn(0, (approvals.size - 1).coerceAtLeast(0))
    val current = approvals.getOrNull(shown)
    val chevron by animateFloatAsState(if (collapsed) 180f else 0f, motion.defaultSpatialSpec(), label = "dockChevron")

    LaunchedEffect(approvals) {
        forms.retain(approvals.mapTo(HashSet()) { it.key })
        if (index > approvals.lastIndex && approvals.isNotEmpty()) index = approvals.lastIndex
    }

    AnimatedVisibility(
        visible = current != null,
        modifier = modifier,
        enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
        exit = shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .onFocusChanged { onFocusChange(it.hasFocus) },
            shape = RoundedCornerShape(28.dp),
            color = scheme.surfaceContainer,
            tonalElevation = 2.dp,
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            role = Role.Button,
                            onClickLabel = if (collapsed) "Show approval" else "Hide approval",
                        ) {
                            userCollapsed = !collapsed
                            haptics.play(HapticSignature.Tick)
                        }
                        .heightIn(min = 52.dp)
                        .padding(start = 16.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(28.dp).background(baton.waitingContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.FrontHand, contentDescription = null, tint = baton.waiting, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(
                        Modifier
                            .weight(1f)
                            .semantics {
                                heading()
                                liveRegion = LiveRegionMode.Polite
                            },
                    ) {
                        Text(
                            text = if (approvals.size > 1) "Needs you · ${shown + 1} of ${approvals.size}" else "Needs you",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        // Folded, the header still says what is waiting.
                        if (collapsed && current != null) {
                            Text(
                                text = current.approval.title.ifBlank { current.approval.summary },
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (approvals.size > 1 && !collapsed) {
                        IconButton(
                            onClick = {
                                haptics.play(HapticSignature.Tick)
                                forward = false
                                index = (shown - 1).coerceAtLeast(0)
                            },
                            enabled = shown > 0,
                        ) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, contentDescription = "Previous request") }
                        IconButton(
                            onClick = {
                                haptics.play(HapticSignature.Tick)
                                forward = true
                                index = (shown + 1).coerceAtMost(approvals.lastIndex)
                            },
                            enabled = shown < approvals.lastIndex,
                        ) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "Next request") }
                    }
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp).size(22.dp).rotate(chevron),
                    )
                }
                AnimatedVisibility(
                    visible = !collapsed,
                    enter = expandVertically(motion.defaultSpatialSpec()) + fadeIn(motion.defaultEffectsSpec()),
                    exit = shrinkVertically(motion.defaultSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                ) {
                    Box(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 4.dp)) {
                        if (current != null) {
                            AnimatedContent(
                                targetState = current,
                                contentKey = { it.key },
                                transitionSpec = {
                                    val dir = if (forward) 1 else -1
                                    (fadeIn(motion.defaultEffectsSpec()) + slideInHorizontally(motion.defaultSpatialSpec()) { dir * it / 5 }) togetherWith
                                        fadeOut(motion.fastEffectsSpec())
                                },
                                label = "approval",
                            ) { entry ->
                                // The card shows its own progress while the decision is in flight and
                                // comes back by itself if it fails or the unlock prompt is cancelled.
                                ApprovalCard(
                                    entry = entry,
                                    onDecision = { decision, message, answers -> onDecision(entry, decision, message, answers) },
                                    swipeable = false,
                                    inFlight = entry.key in busyKeys,
                                    compact = true,
                                    formState = forms[entry.key],
                                    maxHeight = (maxHeight - 60.dp).coerceAtLeast(160.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
