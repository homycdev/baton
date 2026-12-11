package com.homycdev.baton.ui.screens.lab

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Gesture
import androidx.compose.material.icons.rounded.Grain
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.haptics.DesignMode
import com.homycdev.baton.haptics.DesignPoint
import com.homycdev.baton.haptics.DesignPreset
import com.homycdev.baton.haptics.Effect
import com.homycdev.baton.haptics.EnvelopeDesign
import com.homycdev.baton.haptics.HapticsLab
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.haptics.StatusNote
import com.homycdev.baton.haptics.Tier
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Saves a playground design as flat (time, intensity, sharpness) triples. */
private val DesignSaver = listSaver<List<DesignPoint>, Float>(
    save = { points -> points.flatMap { listOf(it.timeMs.toFloat(), it.intensity, it.sharpness) } },
    restore = { flat -> flat.chunked(3).filter { it.size == 3 }.map { (t, i, s) -> DesignPoint(t.toLong(), i, s) } },
)

/**
 * The Haptics Lab: what this phone's vibrator can do, every Baton signature drawn and playable on
 * any tier, an envelope playground, Android's own haptics side by side, a streaming-texture
 * simulator and adb commands. Leaving the screen undoes every experiment.
 */
@Composable
fun HapticsLabScreen(onBack: () -> Unit) {
    val haptics = LocalHaptics.current
    val lab = remember(haptics) { HapticsLab.of(haptics) }
    val player = remember { LabPlayer() }
    val scheme = MaterialTheme.colorScheme
    val layoutDirection = LocalLayoutDirection.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val noun = remember { deviceNoun() }

    LaunchedEffect(player) { player.run() }
    DisposableEffect(lab) { onDispose { lab.reset() } }

    var forcedName by rememberSaveable { mutableStateOf<String?>(null) }
    val forcedTier = forcedName?.let { name -> Tier.entries.firstOrNull { it.name == name } }?.takeIf { lab.connected }
    var tokens by rememberSaveable { mutableStateOf(false) }
    var viewRequest by rememberSaveable { mutableStateOf(false) }
    var textureOn by rememberSaveable { mutableStateOf(false) }
    var textureRate by rememberSaveable { mutableFloatStateOf(120f) }
    var points by rememberSaveable(stateSaver = DesignSaver) {
        mutableStateOf(EnvelopeDesign.normalize(DesignPreset.Heartbeat.points, lab.limits))
    }
    var selectedPoint by rememberSaveable { mutableIntStateOf(0) }
    var modeName by rememberSaveable { mutableStateOf(lab.bestMode?.name) }
    val mode = modeName?.let { name -> DesignMode.entries.firstOrNull { it.name == name } }
        ?.takeIf { lab.modeReason(it) == null } ?: lab.bestMode

    // The engine is shared with the whole app: apply the Lab's experiments, undone in onDispose above.
    SideEffect {
        lab.forcedTier = forcedTier
        lab.systemTokens = tokens && lab.tokensAvailable
    }

    val notes by produceState(initialValue = emptyList<StatusNote>(), lab, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                value = withContext(Dispatchers.IO) { runCatching { lab.notes() }.getOrDefault(emptyList()) }
                delay(4_000)
            }
        }
    }
    val rows = remember(lab, forcedTier) { Effect.entries.associateWith { lab.row(it, forcedTier) } }
    val commands = remember(lab, points) { adbCommands(lab.adbCommand(points)) }
    val heroTier = forcedTier ?: lab.bestTier
    val heroText = when {
        forcedTier == null -> heroLine(lab.bestTier, noun)
        forcedTier.ordinal < lab.bestTier.ordinal ->
            "Previewing ${forcedTier.label}, which is beyond this $noun. The gallery shows what each signature would need."
        else -> "Previewing ${forcedTier.label}: Baton renders every vibration this way until you leave the Lab."
    }

    fun playEffect(effect: Effect) {
        lab.play(effect)
        player.play(effect, rows[effect]?.trace.orEmpty())
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val listState = rememberLazyListState()
    // The section in view moves into the collapsed bar, so the headers themselves can scroll away (no sticky band).
    val section by remember(listState, noun) {
        derivedStateOf { labSectionOf(listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key, noun) }
    }
    val motion = MaterialTheme.motionScheme
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Haptics Lab") },
                subtitle = {
                    AnimatedContent(
                        targetState = section ?: "Feel every vibration Baton makes",
                        transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
                        label = "lab section",
                    ) { text -> Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = scheme.surface, scrolledContainerColor = scheme.surfaceContainer),
                scrollBehavior = scrollBehavior,
            )
        },
        containerColor = scheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(
                start = padding.calculateStartPadding(layoutDirection),
                end = padding.calculateEndPadding(layoutDirection),
                top = 8.dp,
                bottom = padding.calculateBottomPadding() + 32.dp,
            ),
        ) {
            item(key = "hero", contentType = "hero") {
                LabHero(
                    tier = heroTier,
                    line = heroText,
                    player = player,
                    canPlay = lab.device.hasVibrator,
                    onTap = { playEffect(Effect.Chime) },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (notes.isNotEmpty()) {
                item(key = "notes", contentType = "notes") {
                    StatusNotesCard(
                        notes,
                        Modifier
                            .animateItem()
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp),
                    )
                }
            }

            item(key = "phone-header", contentType = "header") {
                SectionHeader("This $noun", Icons.Rounded.Smartphone, subtitle = "What the vibrator reports to Android")
            }
            item(key = "phone", contentType = "phone") {
                PhoneSection(lab, player, Modifier.padding(horizontal = 16.dp))
            }

            item(key = "gallery-header", contentType = "header") {
                SectionHeader("Signatures", Icons.Rounded.Vibration, subtitle = "Render with") {
                    TierChips(
                        selected = forcedTier,
                        enabled = lab.connected,
                        onSelect = { tier -> forcedName = tier?.name },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            item(key = "tier-caption", contentType = "caption") {
                TierCaption(forcedTier, lab.bestTier, lab.connected)
            }
            GalleryGroups.forEach { group ->
                item(key = "group-${group.title}", contentType = "group") { GroupLabel(group) }
                itemsIndexed(group.effects, key = { _, e -> "signature-${e.name}" }, contentType = { _, _ -> "signature" }) { i, effect ->
                    val row = rows.getValue(effect)
                    SignatureCard(
                        row = row,
                        shape = groupedItemShape(i, group.effects.size),
                        player = player,
                        onPlay = { playEffect(effect) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
                    )
                }
            }

            item(key = "playground-header", contentType = "header") {
                SectionHeader("Envelope playground", Icons.Rounded.Gesture, subtitle = "Draw a vibration, then feel it")
            }
            item(key = "playground", contentType = "playground") {
                EnvelopePlayground(
                    lab = lab,
                    player = player,
                    points = points,
                    onPointsChange = { points = it },
                    selected = selectedPoint,
                    onSelectedChange = { selectedPoint = it.coerceAtLeast(0) },
                    mode = mode,
                    onModeChange = { modeName = it.name },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            item(key = "system-header", contentType = "header") {
                SectionHeader("System feel", Icons.Rounded.TouchApp, subtitle = "Android's haptics next to Baton's")
            }
            item(key = "system", contentType = "system") {
                SystemFeelSection(
                    lab = lab,
                    player = player,
                    viewRequest = viewRequest,
                    onViewRequestChange = { viewRequest = it },
                    tokens = tokens,
                    onTokensChange = { tokens = it },
                    onPlayBaton = ::playEffect,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            item(key = "texture-header", contentType = "header") {
                SectionHeader("Streaming texture", Icons.Rounded.Grain, subtitle = "What an agent typing feels like")
            }
            item(key = "texture", contentType = "texture") {
                TextureSimulator(
                    lab = lab,
                    player = player,
                    running = textureOn,
                    onRunningChange = { textureOn = it },
                    rate = textureRate,
                    onRateChange = { textureRate = it },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            item(key = "adb-header", contentType = "header") {
                SectionHeader("From a computer", Icons.Rounded.Terminal, subtitle = "Audition vibrations over adb")
            }
            item(key = "adb", contentType = "adb") {
                AdbCard(commands, Modifier.padding(horizontal = 16.dp))
            }
            item(key = "end", contentType = "spacer") { Spacer(Modifier.height(8.dp)) }
        }
    }
}
