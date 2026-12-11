package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FrontHand
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.ApprovalCard
import com.homycdev.baton.ui.theme.LocalBatonColors

/**
 * This session's pending approvals, docked above the composer: the oldest one as a full
 * ApprovalCard (not swipeable here), with "1 of 3" when several are queued. Collapses to its
 * header while the keyboard is up or when the user folds it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApprovalDock(
    approvals: List<ApprovalEntry>,
    busyKeys: Set<String>,
    onDecision: (entry: ApprovalEntry, decision: String, message: String?, answers: Map<String, String>?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    var userCollapsed by rememberSaveable { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    val collapsed = userCollapsed || imeVisible
    val current = approvals.firstOrNull()
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.55f).dp
    val motion = MaterialTheme.motionScheme
    val chevron by animateFloatAsState(if (collapsed) 180f else 0f, motion.defaultSpatialSpec(), label = "dockChevron")

    AnimatedVisibility(
        visible = current != null,
        modifier = modifier,
        enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
        exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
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
                        .heightIn(min = 48.dp)
                        .padding(start = 16.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier.size(28.dp).background(baton.waitingContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.FrontHand, contentDescription = null, tint = baton.waiting, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = if (approvals.size > 1) "Needs your approval · 1 of ${approvals.size}" else "Needs your approval",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .weight(1f)
                            .semantics {
                                heading()
                                liveRegion = LiveRegionMode.Polite
                            },
                    )
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp).rotate(chevron),
                    )
                }
                AnimatedVisibility(
                    visible = !collapsed,
                    enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                    exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = maxHeight)
                            .verticalScroll(rememberScrollState())
                            .padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
                    ) {
                        if (current != null) {
                            AnimatedContent(
                                targetState = current,
                                contentKey = { it.key },
                                transitionSpec = {
                                    (fadeIn(motion.defaultEffectsSpec()) + slideInVertically(motion.defaultSpatialSpec()) { it / 6 }) togetherWith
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
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
