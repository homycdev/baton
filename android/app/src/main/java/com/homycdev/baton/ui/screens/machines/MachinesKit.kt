package com.homycdev.baton.ui.screens.machines

import android.content.ClipData
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.LaptopWindows
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.material3.toPath
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Shared UI kit for the Computers, Pair, Settings, New session and Onboarding screens
 * (owner: ui-machines). Everything here is internal to the app module.
 */

// ------------------------------------------------------------------------------------- motion

/** True when the system "Remove animations" setting is on (animator duration scale 0). */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    val reduced by produceState(initialValue = false, context) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            }.getOrDefault(false)
        }
    }
    return reduced
}

/** Scales a path built from a normalised (0..1) MaterialShapes polygon to [size] and centres it. */
private fun Path.fitTo(size: Size, scale: Float, matrix: Matrix) {
    matrix.reset()
    matrix.scale(size.width * scale, size.height * scale)
    transform(matrix)
    translate(size.center - getBounds().center)
}

/** Draws one frame of [morph] filling this draw scope. [path] and [matrix] are reused buffers. */
internal fun DrawScope.drawMorph(
    morph: Morph,
    progress: Float,
    color: Color,
    path: Path,
    matrix: Matrix,
    rotation: Float = 0f,
    scale: Float = 1f,
) {
    morph.toPath(progress = progress, path = path)
    path.fitTo(size, scale, matrix)
    if (rotation == 0f) drawPath(path, color) else rotate(rotation, pivot = center) { drawPath(path, color) }
}

private const val MorphHold = 0.5f
private val MorphEasing = CubicBezierEasing(0.3f, 1.45f, 0.6f, 1f)

/**
 * MaterialShapes that morph from one to the next in a loop (hold, then an expressive overshooting
 * morph) while slowly turning. Shows the first shape, still, when animations are off.
 */
@Composable
internal fun MorphingShape(
    shapes: List<RoundedPolygon>,
    color: Color,
    modifier: Modifier = Modifier,
    stepMillis: Int = 2600,
    turnMillis: Int = 18_000,
    content: @Composable BoxScope.() -> Unit = {},
) {
    require(shapes.isNotEmpty())
    val reduced = rememberReducedMotion()
    val morphs = remember(shapes) { List(shapes.size) { i -> Morph(shapes[i], shapes[(i + 1) % shapes.size]) } }
    val path = remember { Path() }
    val matrix = remember { Matrix() }
    val phase: State<Float>?
    val turn: State<Float>?
    if (!reduced && (shapes.size > 1 || turnMillis > 0)) {
        val transition = rememberInfiniteTransition(label = "morphing shape")
        phase = if (shapes.size > 1) {
            transition.animateFloat(
                initialValue = 0f,
                targetValue = shapes.size.toFloat(),
                animationSpec = infiniteRepeatable(tween(stepMillis * shapes.size, easing = LinearEasing)),
                label = "phase",
            )
        } else null
        turn = if (turnMillis > 0) {
            transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(turnMillis, easing = LinearEasing)),
                label = "turn",
            )
        } else null
    } else {
        phase = null
        turn = null
    }
    Box(
        modifier.drawBehind {
            val p = phase?.value ?: 0f
            val index = p.toInt().coerceIn(0, morphs.lastIndex)
            val t = p - index
            val progress = if (t < MorphHold) 0f else MorphEasing.transform((t - MorphHold) / (1f - MorphHold))
            drawMorph(morphs[index], progress, color, path, matrix, rotation = turn?.value ?: 0f)
        },
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * Agent shapes drifting slowly (Claude's Sunny, Codex's Cookie, a computer pill) — the illustration
 * for empty states and onboarding. Decorative: hidden from accessibility services.
 */
@Composable
internal fun ShapeCluster(modifier: Modifier = Modifier, extent: Dp = 220.dp) {
    val baton = LocalBatonColors.current
    val cs = MaterialTheme.colorScheme
    val reduced = rememberReducedMotion()
    val drift: State<Float>? = if (!reduced) {
        rememberInfiniteTransition(label = "cluster").animateFloat(
            initialValue = -1f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(4200, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "drift",
        )
    } else null
    val claude = remember { listOf(MaterialShapes.Sunny, MaterialShapes.VerySunny) }
    val codex = remember { listOf(MaterialShapes.Cookie6Sided, MaterialShapes.Cookie7Sided) }
    val pill = remember { listOf(MaterialShapes.Pill, MaterialShapes.Oval) }
    val dot = remember { listOf(MaterialShapes.Cookie4Sided) }
    Box(modifier.size(extent).clearAndSetSemantics { }) {
        MorphingShape(
            shapes = claude,
            color = baton.claudeContainer,
            stepMillis = 3400,
            turnMillis = 26_000,
            modifier = Modifier
                .size(extent * 0.5f)
                .align(Alignment.TopStart)
                .graphicsLayer {
                    translationX = extent.toPx() * 0.04f
                    translationY = extent.toPx() * 0.1f + (drift?.value ?: 0f) * 6.dp.toPx()
                },
        ) { Icon(Icons.Rounded.AutoAwesome, null, tint = baton.claude, modifier = Modifier.size(extent * 0.16f)) }
        MorphingShape(
            shapes = codex,
            color = baton.codexContainer,
            stepMillis = 3000,
            turnMillis = -1,
            modifier = Modifier
                .size(extent * 0.44f)
                .align(Alignment.BottomEnd)
                .graphicsLayer {
                    translationX = -extent.toPx() * 0.04f
                    translationY = -extent.toPx() * 0.06f - (drift?.value ?: 0f) * 8.dp.toPx()
                    rotationZ = (drift?.value ?: 0f) * 10f
                },
        ) { Icon(Icons.Rounded.Code, null, tint = baton.codex, modifier = Modifier.size(extent * 0.14f)) }
        MorphingShape(
            shapes = pill,
            color = cs.primaryContainer,
            stepMillis = 3800,
            turnMillis = -1,
            modifier = Modifier
                .size(width = extent * 0.34f, height = extent * 0.2f)
                .align(Alignment.TopEnd)
                .graphicsLayer {
                    translationX = -extent.toPx() * 0.02f
                    translationY = extent.toPx() * 0.12f + (drift?.value ?: 0f) * 4.dp.toPx()
                    rotationZ = -18f + (drift?.value ?: 0f) * 6f
                },
        ) { Icon(Icons.Rounded.LaptopMac, null, tint = cs.onPrimaryContainer, modifier = Modifier.size(extent * 0.1f)) }
        MorphingShape(
            shapes = dot,
            color = cs.tertiaryContainer,
            turnMillis = 14_000,
            modifier = Modifier
                .size(extent * 0.15f)
                .align(Alignment.BottomStart)
                .graphicsLayer {
                    translationX = extent.toPx() * 0.16f
                    translationY = -extent.toPx() * 0.12f + (drift?.value ?: 0f) * 5.dp.toPx()
                },
        )
    }
}

// --------------------------------------------------------------------------- grouped lists

@Composable
internal fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

/** Collects the rows of a [SegmentedGroup]; each row receives its segmented shape. */
internal class SegmentedGroupScope {
    val rows = mutableListOf<@Composable (Shape) -> Unit>()

    fun item(content: @Composable (shape: Shape) -> Unit) {
        rows += content
    }
}

/** M3 Expressive segmented list: 24 dp outer corners, 6 dp inner corners, 2 dp gaps. */
@Composable
internal fun SegmentedGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    build: SegmentedGroupScope.() -> Unit,
) {
    val rows = SegmentedGroupScope().apply(build).rows
    Column(modifier) {
        if (title != null) SectionHeader(title)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            rows.forEachIndexed { index, row -> row(groupedItemShape(index, rows.size)) }
        }
    }
}

/**
 * One row of a segmented group: optional icon, title, summary and trailing slot, plus optional
 * content below (a slider, a button group). [interaction] (click/toggle) is applied inside the
 * row's clip so the ripple follows its shape.
 */
@Composable
internal fun SegmentedRow(
    shape: Shape,
    title: String,
    modifier: Modifier = Modifier,
    interaction: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    accent: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
    below: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    val titleColor = if (enabled) cs.onSurface else cs.onSurface.copy(alpha = 0.38f)
    val summaryColor = if (enabled) cs.onSurfaceVariant else cs.onSurfaceVariant.copy(alpha = 0.38f)
    Surface(shape = shape, color = containerColor, modifier = modifier.fillMaxWidth()) {
        Column(interaction) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (icon != null) {
                    RowIcon(icon, enabled, accent)
                    Spacer(Modifier.width(16.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge, color = titleColor)
                    if (summary != null) {
                        Text(summary, style = MaterialTheme.typography.bodyMedium, color = summaryColor)
                    }
                }
                if (trailing != null) {
                    Spacer(Modifier.width(12.dp))
                    trailing()
                }
            }
            if (below != null) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    content = below,
                )
            }
        }
    }
}

@Composable
private fun RowIcon(icon: ImageVector, enabled: Boolean, accent: Color?) {
    val cs = MaterialTheme.colorScheme
    val container = accent?.copy(alpha = 0.16f) ?: cs.secondaryContainer
    val tint = accent ?: cs.onSecondaryContainer
    Box(
        Modifier
            .size(40.dp)
            .background(if (enabled) container else container.copy(alpha = container.alpha * 0.5f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = if (enabled) tint else tint.copy(alpha = 0.38f), modifier = Modifier.size(22.dp))
    }
}

/** A row that opens something: chevron (or [trailingIcon]) at the end. */
@Composable
internal fun ClickRow(
    shape: Shape,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    accent: Color? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    trailingIcon: ImageVector? = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
    onClickLabel: String? = null,
) {
    SegmentedRow(
        shape = shape,
        title = title,
        modifier = modifier,
        interaction = Modifier.clickable(enabled = enabled, onClickLabel = onClickLabel, role = Role.Button, onClick = onClick),
        summary = summary,
        icon = icon,
        enabled = enabled,
        containerColor = containerColor,
        accent = accent,
        trailing = trailingIcon?.let { image ->
            { Icon(image, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        },
    )
}

/** A row with a switch; the whole row toggles (one accessibility node) and plays the Tick haptic. */
@Composable
internal fun SwitchRow(
    shape: Shape,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    busy: Boolean = false,
    tick: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
) {
    val haptics = LocalHaptics.current
    SegmentedRow(
        shape = shape,
        title = title,
        modifier = modifier,
        interaction = Modifier.toggleable(
            value = checked,
            enabled = enabled && !busy,
            role = Role.Switch,
            onValueChange = {
                if (tick) haptics.play(HapticSignature.Tick)
                onCheckedChange(it)
            },
        ),
        summary = summary,
        icon = icon,
        enabled = enabled,
        containerColor = containerColor,
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (busy) {
                    LoadingIndicator(Modifier.size(28.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Switch(
                    checked = checked,
                    onCheckedChange = null,
                    enabled = enabled && !busy,
                    thumbContent = if (checked) {
                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
                    } else null,
                )
            }
        },
    )
}

/** Colours for connected (segmented) toggle buttons that sit on a surfaceContainer card. */
@Composable
internal fun segmentedToggleColors(): ToggleButtonColors {
    val cs = MaterialTheme.colorScheme
    return ToggleButtonColors(
        containerColor = cs.surfaceContainerHighest,
        contentColor = cs.onSurface,
        disabledContainerColor = cs.onSurface.copy(alpha = 0.08f),
        disabledContentColor = cs.onSurface.copy(alpha = 0.38f),
        checkedContainerColor = cs.primary,
        checkedContentColor = cs.onPrimary,
    )
}

// ----------------------------------------------------------------------------- commands

/** A copyable shell command: tap to copy (Tick haptic, check mark). */
@Composable
internal fun CommandChip(command: String, modifier: Modifier = Modifier) {
    val clipboard = LocalClipboard.current
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = {
            haptics.play(HapticSignature.Tick)
            copied = true
            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Command", command))) }
        },
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = LocalBatonColors.current.codeBg,
        contentColor = cs.onSurface,
    ) {
        Row(
            Modifier
                .heightIn(min = 48.dp)
                .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("$", style = BatonCode.body, color = cs.primary, modifier = Modifier.clearAndSetSemantics { })
            Spacer(Modifier.width(10.dp))
            Text(command, style = BatonCode.body, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(4.dp))
            Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                AnimatedContent(
                    targetState = copied,
                    transitionSpec = { (scaleIn() + fadeIn()) togetherWith (scaleOut() + fadeOut()) },
                    label = "copy",
                ) { done ->
                    if (done) {
                        Icon(Icons.Rounded.Check, "Copied", tint = LocalBatonColors.current.running, modifier = Modifier.size(20.dp))
                    } else {
                        Icon(Icons.Rounded.ContentCopy, "Copy", tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

/** How to install the bridge and get a pairing code (README.md "Set up a computer"; the commands live in [BridgeSetup]). */
@Composable
internal fun SetupSteps(modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SetupStep(1, "Install the bridge", "In a terminal on your computer. ${BridgeSetup.REQUIREMENTS}.") {
            BridgeSetup.install.forEach { CommandChip(it) }
        }
        SetupStep(2, "Start it", "It shows a pairing QR code. Scan it with this phone.") {
            CommandChip(BridgeSetup.START)
        }
        SetupStep(3, "Keep it running", "Once pairing works, stop it with Ctrl+C and let it start at every login.") {
            CommandChip(BridgeSetup.SERVICE)
        }
        SetupStep(4, "Need a new code?", "Run this while the bridge is running. Codes work once and expire after 10 minutes.") {
            CommandChip(BridgeSetup.NEW_CODE)
        }
    }
}

@Composable
private fun SetupStep(number: Int, title: String, body: String, commands: @Composable ColumnScope.() -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .size(36.dp)
                .background(cs.primaryContainer, MaterialShapes.Cookie4Sided.toShape())
                .clearAndSetSemantics { },
            contentAlignment = Alignment.Center,
        ) {
            Text("$number", style = MaterialTheme.typography.labelLarge, color = cs.onPrimaryContainer)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .semantics {
                        heading()
                        contentDescription = "Step $number: $title"
                    },
            )
            Text(body, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            commands()
        }
    }
}

// ------------------------------------------------------------------------------- machines

internal fun osIcon(os: OsKind?): ImageVector = when (os) {
    OsKind.MacOs -> Icons.Rounded.LaptopMac
    OsKind.Windows -> Icons.Rounded.LaptopWindows
    OsKind.Linux -> Icons.Rounded.Computer
    null -> Icons.Rounded.Devices
}

private val avatarPolygons: List<RoundedPolygon>
    get() = listOf(
        MaterialShapes.Cookie9Sided, MaterialShapes.Pentagon, MaterialShapes.Gem, MaterialShapes.Clover4Leaf,
        MaterialShapes.Arch, MaterialShapes.Fan, MaterialShapes.Bun, MaterialShapes.Puffy,
        MaterialShapes.Ghostish, MaterialShapes.Cookie7Sided, MaterialShapes.SoftBurst, MaterialShapes.Flower,
        MaterialShapes.PuffyDiamond, MaterialShapes.ClamShell, MaterialShapes.Cookie12Sided, MaterialShapes.Diamond,
    )

/** Each computer gets its own stable MaterialShape (never the agents' Sunny / Cookie6Sided). */
internal fun machinePolygon(machineId: String): RoundedPolygon {
    val shapes = avatarPolygons
    return shapes[Math.floorMod(machineId.hashCode(), shapes.size)]
}

/**
 * The computer's avatar: its own shape while reachable, a pixel circle when offline and a boom when
 * something is wrong; morphs between them with the fast spatial spring.
 */
@Composable
internal fun MachineAvatar(
    machineId: String,
    os: OsKind?,
    link: LinkState,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
) {
    val cs = MaterialTheme.colorScheme
    val target = when (link) {
        LinkState.Online, LinkState.Connecting -> machinePolygon(machineId)
        LinkState.Offline -> MaterialShapes.PixelCircle
        LinkState.Unauthorized, LinkState.Error -> MaterialShapes.SoftBoom
    }
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Color>()
    val container by animateColorAsState(
        when (link) {
            LinkState.Online -> cs.primaryContainer
            LinkState.Connecting -> cs.secondaryContainer
            LinkState.Offline -> cs.surfaceContainerHighest
            LinkState.Unauthorized, LinkState.Error -> cs.errorContainer
        },
        effects,
        label = "avatar container",
    )
    val content by animateColorAsState(
        when (link) {
            LinkState.Online -> cs.onPrimaryContainer
            LinkState.Connecting -> cs.onSecondaryContainer
            LinkState.Offline -> cs.onSurfaceVariant
            LinkState.Unauthorized, LinkState.Error -> cs.onErrorContainer
        },
        effects,
        label = "avatar content",
    )
    var from by remember { mutableStateOf(target) }
    var to by remember { mutableStateOf(target) }
    val progress = remember { Animatable(1f) }
    val spatial = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    LaunchedEffect(target) {
        if (target != to) {
            from = to
            to = target
            progress.snapTo(0f)
            progress.animateTo(1f, spatial)
        }
    }
    val morph = remember(from, to) { Morph(from, to) }
    val path = remember { Path() }
    val matrix = remember { Matrix() }
    Box(
        modifier
            .size(size)
            .drawBehind { drawMorph(morph, progress.value, container, path, matrix) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(osIcon(os), contentDescription = osLabel(os), tint = content, modifier = Modifier.size(size * 0.44f))
    }
}

@Composable
internal fun StatusDot(color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(8.dp)
            .background(color, CircleShape),
    )
}

/** "● Online · 12 ms · LAN" / "Connecting…" / "Offline since 14:02" / problems — never colour alone. */
@Composable
internal fun LinkStatusLine(state: MachineState, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val style = MaterialTheme.typography.bodyMedium
    Row(modifier.heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        when (state.link) {
            LinkState.Online -> {
                StatusDot(baton.running)
                Spacer(Modifier.width(8.dp))
                Text(onlineText(state.latencyMs, routeLabel(state.activeHost)), style = style, color = cs.onSurfaceVariant)
            }
            LinkState.Connecting -> {
                LoadingIndicator(Modifier.size(22.dp))
                Spacer(Modifier.width(4.dp))
                Text("Connecting…", style = style, color = cs.onSurfaceVariant)
            }
            LinkState.Offline -> {
                Icon(Icons.Rounded.CloudOff, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(offlineSince(state.lastSeen), style = style, color = cs.onSurfaceVariant)
            }
            LinkState.Unauthorized -> {
                Icon(Icons.Rounded.LinkOff, contentDescription = null, tint = cs.error, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text("This phone was removed", style = style, color = cs.error)
            }
            LinkState.Error -> {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = cs.error, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    state.error?.takeIf { it.isNotBlank() } ?: "Can't connect",
                    style = style,
                    color = cs.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
