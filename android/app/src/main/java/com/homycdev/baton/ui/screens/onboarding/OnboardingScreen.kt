package com.homycdev.baton.ui.screens.onboarding

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.screens.machines.MorphingShape
import com.homycdev.baton.ui.screens.machines.ShapeCluster
import com.homycdev.baton.ui.screens.machines.rememberNotificationAccess
import com.homycdev.baton.ui.screens.machines.rememberReducedMotion
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

private data class OnboardingPage(val title: String, val body: String)

private val Pages = listOf(
    OnboardingPage(
        "One inbox for every agent",
        "Claude Code and Codex sessions from all your computers, in one place. See at a glance what's working, " +
            "what's done and what needs you.",
    ),
    OnboardingPage(
        "Approve from anywhere",
        "When an agent wants to run a command or change files, you get the request on your phone. " +
            "Swipe to allow it, or deny it and say what to do instead.",
    ),
    OnboardingPage(
        "Feel your agents work",
        "Each kind of event has its own haptic: a knock when an agent needs you, a chime when it's done, " +
            "an alarm when something breaks. You know what happened without looking.",
    ),
)

/**
 * First run: three hero pages (one inbox, approvals, haptics), then pair a computer or explore
 * the demo. Asks for notification permission (Android 13+) when the user moves on.
 */
@Composable
fun OnboardingScreen(
    onPair: () -> Unit,
    /** Finish onboarding (after enabling demo mode or skipping). Must set AppSettings.onboardingDone. */
    onDone: () -> Unit,
) {
    val container = LocalAppContainer.current
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val notifications = rememberNotificationAccess()
    val pagerState = rememberPagerState(pageCount = { Pages.size })
    var askedNotifications by rememberSaveable { mutableStateOf(false) }
    var leaving by remember { mutableStateOf(false) }

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.drop(1).collect { haptics.play(HapticSignature.Detent) }
    }

    /** Ask for notifications once (Android 13+), right before the user moves on. */
    fun afterNotificationPrompt(then: () -> Unit) {
        if (!askedNotifications && notifications.needsRuntimeRequest) {
            askedNotifications = true
            notifications.request(openSettingsIfBlocked = false) { then() }
        } else {
            then()
        }
    }

    fun finish(demo: Boolean) {
        if (leaving) return
        leaving = true
        scope.launch {
            container.settings.update { it.copy(onboardingDone = true, demoMode = if (demo) true else it.demoMode) }
            onDone()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = {
                    haptics.play(HapticSignature.Tick)
                    finish(demo = false)
                },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("Skip")
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) { page ->
            val offset = ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    Modifier
                        .heightIn(min = 280.dp)
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = lerp(1f, 0.3f, offset)
                            val scale = lerp(1f, 0.82f, offset)
                            scaleX = scale
                            scaleY = scale
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    when (page) {
                        0 -> ShapeCluster(extent = 240.dp)
                        1 -> ApprovalHero(active = pagerState.currentPage == 1)
                        else -> HapticsHero()
                    }
                }
                Spacer(Modifier.height(28.dp))
                Text(
                    Pages[page].title,
                    style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    Pages[page].body,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 460.dp),
                )
                if (page == 1 && notifications.needsRuntimeRequest) {
                    Spacer(Modifier.height(16.dp))
                    TextButton(
                        onClick = {
                            haptics.play(HapticSignature.Tick)
                            askedNotifications = true
                            notifications.request(openSettingsIfBlocked = true)
                        },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Allow notifications")
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }

        PageIndicator(pagerState, Modifier.align(Alignment.CenterHorizontally).padding(vertical = 16.dp))

        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val height = ButtonDefaults.MediumContainerHeight
            Button(
                onClick = {
                    if (leaving) return@Button
                    haptics.play(HapticSignature.Press)
                    afterNotificationPrompt(onPair)
                },
                shapes = ButtonDefaults.shapesFor(height),
                contentPadding = ButtonDefaults.contentPaddingFor(height),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .heightIn(min = height),
            ) {
                Text("Pair a computer", style = ButtonDefaults.textStyleFor(height))
                Spacer(Modifier.width(10.dp))
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(ButtonDefaults.iconSizeFor(height)))
            }
            FilledTonalButton(
                onClick = {
                    if (leaving) return@FilledTonalButton
                    haptics.play(HapticSignature.Press)
                    afterNotificationPrompt { finish(demo = true) }
                },
                shapes = ButtonDefaults.shapes(),
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .heightIn(min = 52.dp),
            ) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Explore the demo")
            }
        }
    }
}

@Composable
private fun PageIndicator(state: PagerState, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val current = state.currentPage
    Row(
        modifier.clearAndSetSemantics { contentDescription = "Page ${current + 1} of ${state.pageCount}" },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(state.pageCount) { index ->
            val selected = index == current
            val width by animateDpAsState(
                targetValue = if (selected) 28.dp else 8.dp,
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "indicator width",
            )
            Box(
                Modifier
                    .size(width = width, height = 8.dp)
                    .background(if (selected) cs.primary else cs.outlineVariant, CircleShape),
            )
        }
    }
}

/** Page 2: an approval request card whose "allow" thumb slides across by itself. */
@Composable
private fun ApprovalHero(active: Boolean) {
    val cs = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val reduced = rememberReducedMotion()
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(active, reduced) {
        if (reduced || !active) {
            progress.snapTo(if (reduced) 1f else 0f)
            return@LaunchedEffect
        }
        while (true) {
            progress.snapTo(0f)
            delay(900)
            progress.animateTo(1f, tween(900, easing = FastOutSlowInEasing))
            delay(1600)
        }
    }
    val allowed = progress.value >= 0.98f
    Box(Modifier.size(width = 320.dp, height = 280.dp).clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        MorphingShape(
            shapes = remember { listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Clover8Leaf, MaterialShapes.Cookie12Sided) },
            color = baton.claudeContainer.copy(alpha = 0.7f),
            stepMillis = 3000,
            turnMillis = 30_000,
            modifier = Modifier.size(250.dp),
        )
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = cs.surfaceContainerHigh,
            shadowElevation = 6.dp,
            modifier = Modifier.width(292.dp),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AgentAvatar(Agent.Claude, size = 36.dp)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text("Claude Code · baton-api", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
                        Text("Wants to run a command", style = MaterialTheme.typography.titleSmall)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(12.dp), color = baton.codeBg, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "$ npm test -- --watch=false",
                        style = BatonCode.small,
                        color = cs.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                SwipeTrack(progress = progress.value, allowed = allowed)
            }
        }
    }
}

@Composable
private fun SwipeTrack(progress: Float, allowed: Boolean) {
    val cs = MaterialTheme.colorScheme
    val thumb = 48.dp
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .background(if (allowed) cs.primaryContainer else cs.surfaceContainerHighest, RoundedCornerShape(28.dp)),
    ) {
        val travel: Dp = maxWidth - thumb - 8.dp
        Text(
            if (allowed) "Allowed" else "Swipe to allow",
            style = MaterialTheme.typography.labelLarge,
            color = if (allowed) cs.onPrimaryContainer else cs.onSurfaceVariant,
            modifier = Modifier.align(Alignment.Center),
        )
        Box(
            Modifier
                .padding(4.dp)
                .offset { IntOffset((travel.toPx() * progress).roundToInt(), 0) }
                .size(thumb)
                .background(cs.primary, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (allowed) Icons.Rounded.Check else Icons.AutoMirrored.Rounded.ArrowForward,
                contentDescription = null,
                tint = cs.onPrimary,
            )
        }
    }
}

private data class HapticSample(val label: String, val icon: ImageVector, val signature: HapticSignature)

/** Page 3: a morphing shape that pulses with sample haptics. */
@Composable
private fun HapticsHero() {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val pulse = remember { Animatable(1f) }
    val reduced = rememberReducedMotion()
    val hasVibrator = remember(haptics) { haptics.capabilities.hasVibrator }
    val samples = remember {
        listOf(
            HapticSample("Needs you", Icons.Rounded.PanTool, HapticSignature.Knock),
            HapticSample("Done", Icons.Rounded.DoneAll, HapticSignature.Chime),
            HapticSample("Error", Icons.Rounded.ErrorOutline, HapticSignature.Alarm),
        )
    }
    val wobble = if (!reduced) {
        rememberInfiniteTransition(label = "haptics hero").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                keyframes {
                    durationMillis = 2400
                    0f at 0
                    1f at 120
                    -1f at 240
                    0.6f at 360
                    0f at 520
                    0f at 2400
                },
            ),
            label = "wobble",
        )
    } else null
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(200.dp), contentAlignment = Alignment.Center) {
            MorphingShape(
                shapes = remember { listOf(MaterialShapes.SoftBurst, MaterialShapes.Puffy, MaterialShapes.Cookie7Sided, MaterialShapes.Flower) },
                color = cs.tertiaryContainer,
                stepMillis = 1800,
                turnMillis = 20_000,
                modifier = Modifier
                    .size(180.dp)
                    .graphicsLayer {
                        val s = pulse.value
                        scaleX = s
                        scaleY = s
                        translationX = (wobble?.value ?: 0f) * 4.dp.toPx()
                    }
                    .clearAndSetSemantics { },
            ) {
                Icon(Icons.Rounded.Vibration, contentDescription = null, tint = cs.onTertiaryContainer, modifier = Modifier.size(56.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            samples.forEach { sample ->
                AssistChip(
                    onClick = {
                        haptics.play(sample.signature)
                        if (!reduced) {
                            scope.launch {
                                pulse.snapTo(1f)
                                pulse.animateTo(1.12f, tween(90))
                                pulse.animateTo(1f, tween(260, easing = FastOutSlowInEasing))
                            }
                        }
                    },
                    label = { Text(sample.label) },
                    leadingIcon = { Icon(sample.icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        if (hasVibrator) {
            Spacer(Modifier.height(4.dp))
            Text("Tap to feel them", style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        }
    }
}
