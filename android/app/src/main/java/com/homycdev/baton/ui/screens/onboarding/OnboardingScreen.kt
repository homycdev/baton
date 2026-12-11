package com.homycdev.baton.ui.screens.onboarding

import androidx.compose.animation.animateColorAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.SpaceDashboard
import androidx.compose.material.icons.rounded.Wifi
import com.homycdev.baton.R
import com.homycdev.baton.system.QuickSettingsTile
import com.homycdev.baton.system.TileAddResult
import com.homycdev.baton.system.tileAddMessage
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
    OnboardingPage(
        "Check in from Quick Settings",
        "Add the Baton tile to see whether an agent needs you without opening the app. A tap takes you straight there.",
    ),
)

private const val TilePage = 3

/**
 * First run: four hero pages (one inbox, approvals, haptics, the Quick Settings tile), then pair a
 * computer or explore the demo. Asks for notification permission (Android 13+) when the user moves
 * on; the last page offers Android's "Add tile" dialog (Android 13+). Heroes shrink to leave room
 * for large text; the decorative ones keep their designed text size.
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
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = heroScale(maxHeight.value, LocalDensity.current.fontScale)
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
                            .fillMaxWidth()
                            .graphicsLayer {
                                alpha = lerp(1f, 0.3f, offset)
                                val s = lerp(1f, 0.82f, offset)
                                scaleX = s
                                scaleY = s
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        when (page) {
                            0 -> DecorativeHero(scale) { ShapeCluster(extent = 240.dp) }
                            1 -> DecorativeHero(scale) { ApprovalHero(active = pagerState.currentPage == 1) }
                            2 -> HapticsHero(shapeScale = scale)
                            else -> DecorativeHero(scale) { TileHero(active = pagerState.currentPage == TilePage) }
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
                    if (page == TilePage) {
                        Spacer(Modifier.height(16.dp))
                        AddTileOffer()
                    }
                    Spacer(Modifier.height(16.dp))
                }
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

/** Page 3: a morphing shape that pulses with sample haptics. Only the shape shrinks; the chips stay full size. */
@Composable
private fun HapticsHero(shapeScale: Float) {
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
        Box(Modifier.shrinkBy(shapeScale).size(200.dp), contentAlignment = Alignment.Center) {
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

/**
 * A decorative hero (hidden from TalkBack): drawn at its designed text size whatever the font scale, then shrunk by
 * [scale] so the page's real text has room.
 */
@Composable
private fun DecorativeHero(scale: Float, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
        Box(
            Modifier
                .shrinkBy(scale)
                .heightIn(min = HeroDesignHeight.dp)
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

/** Lays the content out at its own size, then draws and reports it [scale] times as large (centred). */
private fun Modifier.shrinkBy(scale: Float): Modifier =
    if (scale >= 1f) {
        this
    } else {
        layout { measurable, constraints ->
            val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
            val width = (placeable.width * scale).roundToInt()
            val height = (placeable.height * scale).roundToInt()
            layout(width, height) {
                placeable.placeWithLayer((width - placeable.width) / 2, (height - placeable.height) / 2) {
                    scaleX = scale
                    scaleY = scale
                }
            }
        }
    }

private data class TileState(val subtitle: String, val active: Boolean)

private val TileStates = listOf(
    TileState("All quiet", active = false),
    TileState("2 working", active = false),
    TileState("1 needs you", active = true),
)

/** Page 4: a Quick Settings panel whose Baton tile cycles through "All quiet", "2 working" and "1 needs you". */
@Composable
private fun TileHero(active: Boolean) {
    val cs = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    var index by remember { mutableIntStateOf(TileStates.lastIndex) }
    LaunchedEffect(active, reduced) {
        if (reduced || !active) {
            index = TileStates.lastIndex
            return@LaunchedEffect
        }
        index = 0
        while (true) {
            delay(1_400)
            index = (index + 1) % TileStates.size
        }
    }
    val state = TileStates[index]
    Box(Modifier.size(width = 320.dp, height = 280.dp), contentAlignment = Alignment.Center) {
        MorphingShape(
            shapes = remember { listOf(MaterialShapes.Cookie12Sided, MaterialShapes.Clover8Leaf) },
            color = cs.primaryContainer.copy(alpha = 0.45f),
            stepMillis = 3200,
            turnMillis = 34_000,
            modifier = Modifier.size(250.dp),
        )
        Surface(shape = RoundedCornerShape(32.dp), color = cs.surfaceContainerHigh, shadowElevation = 6.dp, modifier = Modifier.width(296.dp)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MockTile(
                        label = "Baton",
                        subtitle = state.subtitle,
                        active = state.active,
                        icon = { tint -> Icon(painterResource(R.drawable.ic_stat_baton), contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.weight(1f),
                    )
                    MockTile(
                        label = "Internet",
                        subtitle = "Wi-Fi",
                        active = false,
                        icon = { tint -> Icon(Icons.Rounded.Wifi, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MockTile(
                        label = "Flashlight",
                        subtitle = null,
                        active = false,
                        icon = { tint -> Icon(Icons.Rounded.FlashlightOn, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.weight(1f),
                    )
                    MockTile(
                        label = "Do Not Disturb",
                        subtitle = null,
                        active = false,
                        icon = { tint -> Icon(Icons.Rounded.DoNotDisturbOn, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp)) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun MockTile(
    label: String,
    subtitle: String?,
    active: Boolean,
    icon: @Composable (tint: Color) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val container by animateColorAsState(if (active) cs.primary else cs.surfaceContainerHighest, motion.defaultEffectsSpec(), label = "tile")
    val content by animateColorAsState(if (active) cs.onPrimary else cs.onSurface, motion.defaultEffectsSpec(), label = "tile content")
    Row(
        modifier
            .heightIn(min = 60.dp)
            .background(container, RoundedCornerShape(20.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon(content)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = content.copy(alpha = 0.8f), maxLines = 1)
            }
        }
    }
}

/** "Add the tile" on Android 13+ (the system dialog), else how to add it by hand; then what happened. */
@Composable
private fun AddTileOffer() {
    val context = LocalContext.current
    val haptics = LocalHaptics.current
    val cs = MaterialTheme.colorScheme
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    if (QuickSettingsTile.canRequest) {
        TextButton(
            onClick = {
                haptics.play(HapticSignature.Tick)
                QuickSettingsTile.request(context) { result ->
                    message = tileAddMessage(result)
                    if (result == TileAddResult.Added) haptics.play(HapticSignature.Approve)
                }
            },
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Icon(Icons.Rounded.SpaceDashboard, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Add to Quick Settings")
        }
    } else {
        Text(
            "Open Quick Settings, tap the pencil, and drag Baton into your tiles.",
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp),
        )
    }
    message?.let { text ->
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(top = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}
