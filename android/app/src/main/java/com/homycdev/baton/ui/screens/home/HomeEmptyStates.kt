package com.homycdev.baton.ui.screens.home

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.animation.animateContentSize
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.homycdev.baton.ui.screens.machines.BridgeSetup
import com.homycdev.baton.ui.screens.machines.SetupSteps
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

@Composable
private fun homeReduceMotion(context: Context): Boolean = remember(context) {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}

/**
 * Hero for the first run: two agents passing a baton, on a slowly turning MaterialShapes halo.
 */
@Composable
internal fun HeroIllustration(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    val still = homeReduceMotion(LocalContext.current)
    val spin = if (still) {
        null
    } else {
        rememberInfiniteTransition(label = "hero").animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(60_000, easing = LinearEasing), RepeatMode.Restart),
            label = "heroSpin",
        )
    }
    val halo = MaterialShapes.Cookie12Sided.toShape()
    val core = MaterialShapes.Cookie9Sided.toShape()
    val spark = MaterialShapes.Sunny.toShape()
    val gem = MaterialShapes.Diamond.toShape()
    Box(
        modifier.clearAndSetSemantics { contentDescription = "Claude and Codex passing a baton" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .fillMaxSize(0.94f)
                .graphicsLayer { rotationZ = spin?.value ?: 0f }
                .background(scheme.primaryContainer.copy(alpha = 0.55f), halo),
        )
        Box(
            Modifier
                .fillMaxSize(0.6f)
                .graphicsLayer { rotationZ = -(spin?.value ?: 0f) * 1.5f }
                .background(scheme.surfaceContainerHigh, core),
        )
        Box(
            Modifier
                .fillMaxWidth(0.74f)
                .height(14.dp)
                .graphicsLayer { rotationZ = -32f }
                .background(Brush.horizontalGradient(listOf(colors.claude, scheme.tertiary, colors.codex)), CircleShape),
        )
        AgentAvatar(
            agent = Agent.Claude,
            status = SessionStatus.Running,
            size = 72.dp,
            modifier = Modifier
                .align(Alignment.TopStart)
                .offset(x = 18.dp, y = 30.dp),
        )
        AgentAvatar(
            agent = Agent.Codex,
            status = SessionStatus.Running,
            size = 64.dp,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .offset(x = (-22).dp, y = (-30).dp),
        )
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset(x = (-38).dp, y = 44.dp)
                .size(20.dp)
                .background(colors.waiting, spark),
        )
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .offset(x = 42.dp, y = (-52).dp)
                .size(12.dp)
                .background(scheme.primary, gem),
        )
    }
}

/** Centred, scrollable column that still centres vertically when it fits. */
@Composable
private fun CenteredScroll(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val minHeight = maxHeight
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = minHeight)
                .padding(horizontal = 28.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) { content() }
    }
}

/** No computers paired yet: hero + "Pair your first computer" + "Explore the demo". */
@Composable
internal fun NoComputersState(onPair: () -> Unit, onExploreDemo: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    CenteredScroll(modifier) {
        HeroIllustration(Modifier.size(248.dp))
        Spacer(Modifier.height(28.dp))
        Text(
            text = "Every agent, one baton",
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "See and steer your Claude Code and Codex sessions on every computer, and answer them from your Pixel.",
            style = MaterialTheme.typography.bodyLarge,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 420.dp),
        )
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onPair,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .heightIn(min = 56.dp),
        ) {
            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text("Pair your first computer", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.height(10.dp))
        FilledTonalButton(
            onClick = onExploreDemo,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .heightIn(min = 56.dp),
        ) {
            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text("Explore the demo", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.height(24.dp))
        BridgeSetupHint()
    }
}

/** "On your computer, install the bridge and run baton start", with the commands one tap away. */
@Composable
private fun BridgeSetupHint() {
    val scheme = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = buildAnnotatedString {
                append("On your computer, install the Baton bridge and run ")
                withStyle(SpanStyle(fontFamily = BatonCode.small.fontFamily, color = scheme.onSurface)) {
                    append(BridgeSetup.START)
                }
                append(". It shows a QR code to scan.")
            },
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        TextButton(
            onClick = { open = !open },
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Icon(Icons.Rounded.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (open) "Hide the commands" else "Show the commands")
        }
        if (open) {
            // The same steps as Settings and pairing ([BridgeSetup] is the one source of the commands).
            SetupSteps(Modifier.fillMaxWidth().padding(top = 8.dp))
        }
    }
}

/** Every computer is offline and nothing is cached. Rendered as a list item (pull to refresh works). */
@Composable
internal fun AllOfflineState(singleName: String?, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(112.dp)
                .background(scheme.surfaceContainerHigh, MaterialShapes.PixelCircle.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.CloudOff, contentDescription = null, modifier = Modifier.size(44.dp), tint = scheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = if (singleName != null) "Can't reach $singleName" else "Can't reach your computers",
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Baton keeps trying in the background. A few things to check:",
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        Column(
            Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.large)
                .background(scheme.surfaceContainer)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HintRow(Icons.Rounded.Terminal, "The Baton bridge is running on the computer (${BridgeSetup.START}).")
            HintRow(Icons.Rounded.Wifi, "Your phone and the computer share a Wi-Fi network or Tailscale.")
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = onRetry, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text("Try again")
        }
    }
}

@Composable
private fun HintRow(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * A calm centred message for empty lists: a soft MaterialShapes glyph, title, body and an
 * optional action.
 */
@Composable
internal fun EmptyMessage(
    icon: ImageVector,
    tint: androidx.compose.ui.graphics.Color,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(96.dp)
                .background(tint.copy(alpha = 0.16f), MaterialShapes.Cookie9Sided.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(40.dp), tint = tint)
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
        if (action != null) {
            Spacer(Modifier.height(8.dp))
            action()
        }
    }
}
