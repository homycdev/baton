package com.homycdev.baton.ui.screens.settings

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.Waves
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.settings.AppSettings
import com.homycdev.baton.data.settings.ThemeMode
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.screens.machines.ClickRow
import com.homycdev.baton.ui.screens.machines.SegmentedGroup
import com.homycdev.baton.ui.screens.machines.SegmentedRow
import com.homycdev.baton.ui.screens.machines.SetupSteps
import com.homycdev.baton.ui.screens.machines.SwitchRow
import com.homycdev.baton.ui.screens.machines.rememberNotificationAccess
import com.homycdev.baton.ui.screens.machines.segmentedToggleColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private data class ThemeOption(val mode: ThemeMode, val label: String, val icon: ImageVector)

private val ThemeOptions = listOf(
    ThemeOption(ThemeMode.System, "System", Icons.Rounded.BrightnessAuto),
    ThemeOption(ThemeMode.Dark, "Dark", Icons.Rounded.DarkMode),
    ThemeOption(ThemeMode.Light, "Light", Icons.Rounded.LightMode),
)

/** Appearance, haptics, notifications, security, demo mode and about (grouped segmented lists). */
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onOpenHapticsLab: () -> Unit,
) {
    val container = LocalAppContainer.current
    val haptics = LocalHaptics.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by container.settings.settings.collectAsStateWithLifecycle()
    val notifications = rememberNotificationAccess()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val layoutDirection = LocalLayoutDirection.current
    val version by produceState<String?>(initialValue = null, context) {
        value = withContext(Dispatchers.IO) { runCatching { appVersion(context) }.getOrNull() }
    }
    val hasVibrator = remember(haptics) { haptics.capabilities.hasVibrator }

    fun update(transform: (AppSettings) -> AppSettings) {
        scope.launch { container.settings.update(transform) }
    }

    var intensity by remember(s.hapticIntensity) { mutableFloatStateOf(s.hapticIntensity) }
    var showSetup by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp + padding.calculateStartPadding(layoutDirection),
                end = 16.dp + padding.calculateEndPadding(layoutDirection),
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + 32.dp,
            ),
        ) {
            // ---------------------------------------------------------------- Appearance
            item(key = "appearance") {
                SegmentedGroup(title = "Appearance") {
                    item { shape ->
                        SegmentedRow(
                            shape = shape,
                            title = "Theme",
                            icon = Icons.Rounded.Palette,
                            summary = when (s.theme) {
                                ThemeMode.System -> "Follows your phone"
                                ThemeMode.Dark -> "Always dark"
                                ThemeMode.Light -> "Always light"
                            },
                            below = {
                                ButtonGroup(
                                    overflowIndicator = { menuState -> ButtonGroupDefaults.OverflowIndicator(menuState) },
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                                ) {
                                    ThemeOptions.forEachIndexed { index, option ->
                                        val select = {
                                            if (s.theme != option.mode) {
                                                haptics.play(HapticSignature.Tick)
                                                update { it.copy(theme = option.mode) }
                                            }
                                        }
                                        customItem(
                                            buttonGroupContent = {
                                                val interaction = remember { MutableInteractionSource() }
                                                ToggleButton(
                                                    checked = s.theme == option.mode,
                                                    onCheckedChange = { select() },
                                                    interactionSource = interaction,
                                                    shapes = when (index) {
                                                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                                        ThemeOptions.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                                                    },
                                                    colors = segmentedToggleColors(),
                                                    modifier = Modifier.weight(1f).animateWidth(interaction),
                                                ) {
                                                    Icon(
                                                        if (s.theme == option.mode) Icons.Rounded.Check else option.icon,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                    Spacer(Modifier.width(6.dp))
                                                    Text(option.label, maxLines = 1)
                                                }
                                            },
                                            menuContent = { menuState ->
                                                DropdownMenuItem(
                                                    text = { Text(option.label) },
                                                    leadingIcon = { Icon(option.icon, contentDescription = null) },
                                                    trailingIcon = if (s.theme == option.mode) {
                                                        { Icon(Icons.Rounded.Check, contentDescription = "Selected") }
                                                    } else null,
                                                    onClick = {
                                                        select()
                                                        menuState.dismiss()
                                                    },
                                                )
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        item { shape ->
                            SwitchRow(
                                shape = shape,
                                title = "Wallpaper colours",
                                summary = "Use Material You colours from your wallpaper instead of Baton's palette",
                                icon = Icons.Rounded.Wallpaper,
                                checked = s.dynamicColor,
                                onCheckedChange = { on -> update { it.copy(dynamicColor = on) } },
                            )
                        }
                    }
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Pure black",
                            summary = "True-black backgrounds in the dark theme, for OLED screens",
                            icon = Icons.Rounded.Contrast,
                            checked = s.amoled,
                            onCheckedChange = { on -> update { it.copy(amoled = on) } },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- Haptics
            item(key = "haptics") {
                SegmentedGroup(title = "Haptics") {
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Haptics",
                            summary = if (hasVibrator) "Feel approvals, finished turns and failures without looking"
                            else "This phone has no vibration motor",
                            icon = Icons.Rounded.Vibration,
                            checked = s.hapticsEnabled && hasVibrator,
                            enabled = hasVibrator,
                            tick = false,
                            onCheckedChange = { on ->
                                if (on) {
                                    haptics.enabled = true
                                    haptics.play(HapticSignature.Tick)
                                } else {
                                    haptics.play(HapticSignature.Tick)
                                    haptics.enabled = false
                                }
                                update { it.copy(hapticsEnabled = on) }
                            },
                        )
                    }
                    item { shape ->
                        val enabled = s.hapticsEnabled && hasVibrator
                        SegmentedRow(
                            shape = shape,
                            title = "Strength",
                            summary = strengthLabel(intensity),
                            icon = Icons.Rounded.GraphicEq,
                            enabled = enabled,
                            below = {
                                Slider(
                                    value = intensity,
                                    onValueChange = { value ->
                                        val stepped = (value * 10f).roundToInt() / 10f
                                        if (stepped != intensity) {
                                            intensity = stepped
                                            haptics.intensity = stepped
                                            haptics.play(HapticSignature.Tick)
                                        }
                                    },
                                    onValueChangeFinished = {
                                        haptics.intensity = intensity
                                        haptics.play(HapticSignature.Knock)
                                        update { it.copy(hapticIntensity = intensity) }
                                    },
                                    valueRange = 0.2f..1f,
                                    steps = 7,
                                    enabled = enabled,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .semantics { stateDescription = strengthLabel(intensity) },
                                )
                            },
                        )
                    }
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Streaming texture",
                            summary = "Feather-light ticks while an agent writes in the session you have open",
                            icon = Icons.Rounded.Waves,
                            checked = s.streamingTexture,
                            enabled = s.hapticsEnabled && hasVibrator,
                            onCheckedChange = { on -> update { it.copy(streamingTexture = on) } },
                        )
                    }
                    item { shape ->
                        ClickRow(
                            shape = shape,
                            title = "Haptics Lab",
                            summary = "Try every signal and see what your phone's vibration motor can do",
                            icon = Icons.Rounded.Science,
                            onClick = {
                                haptics.play(HapticSignature.Tick)
                                onOpenHapticsLab()
                            },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- Notifications
            item(key = "notifications") {
                val status = notifications.status
                SegmentedGroup(title = "Notifications") {
                    if (!status.allowed) {
                        item { shape ->
                            ClickRow(
                                shape = shape,
                                title = "Notifications are off",
                                summary = "Turn them on to get approval requests on your lock screen",
                                icon = Icons.Rounded.NotificationsOff,
                                accent = MaterialTheme.colorScheme.error,
                                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                                trailingIcon = Icons.AutoMirrored.Rounded.OpenInNew,
                                onClickLabel = "Turn on notifications",
                                onClick = {
                                    haptics.play(HapticSignature.Press)
                                    notifications.request(openSettingsIfBlocked = true)
                                },
                            )
                        }
                    }
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Approval requests",
                            summary = "When an agent needs your permission",
                            icon = Icons.Rounded.NotificationsActive,
                            checked = s.notifyApprovals,
                            onCheckedChange = { on -> update { it.copy(notifyApprovals = on) } },
                        )
                    }
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Finished turns",
                            summary = "When an agent is done and waiting for you",
                            icon = Icons.Rounded.CheckCircle,
                            checked = s.notifyCompletions,
                            onCheckedChange = { on -> update { it.copy(notifyCompletions = on) } },
                        )
                    }
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Errors",
                            summary = "When a session fails or a computer has a problem",
                            icon = Icons.Rounded.Error,
                            checked = s.notifyErrors,
                            onCheckedChange = { on -> update { it.copy(notifyErrors = on) } },
                        )
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                        item { shape ->
                            SwitchRow(
                                shape = shape,
                                title = "Live Updates",
                                summary = "Working agents as a chip in the status bar",
                                icon = Icons.Rounded.Timelapse,
                                checked = s.liveUpdates,
                                onCheckedChange = { on -> update { it.copy(liveUpdates = on) } },
                            )
                        }
                        if (s.liveUpdates && status.allowed && !status.canPromote) {
                            item { shape ->
                                ClickRow(
                                    shape = shape,
                                    title = "Live Updates are off for Baton",
                                    summary = "Allow them in system settings to see progress in the status bar",
                                    icon = Icons.Rounded.Info,
                                    accent = MaterialTheme.colorScheme.tertiary,
                                    trailingIcon = Icons.AutoMirrored.Rounded.OpenInNew,
                                    onClick = { notifications.openPromotionSettings() },
                                )
                            }
                        }
                    }
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Stay connected in the background",
                            summary = "Keeps a quiet notification so alerts arrive right away. Uses a little battery.",
                            icon = Icons.Rounded.Sync,
                            checked = s.backgroundConnection,
                            onCheckedChange = { on -> update { it.copy(backgroundConnection = on) } },
                        )
                    }
                    item { shape ->
                        ClickRow(
                            shape = shape,
                            title = "System notification settings",
                            summary = "Sounds, channels and lock screen privacy",
                            trailingIcon = Icons.AutoMirrored.Rounded.OpenInNew,
                            onClick = { notifications.openSettings() },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- Security
            item(key = "security") {
                SegmentedGroup(title = "Security") {
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Confirm risky approvals",
                            summary = "Ask for your fingerprint, face or PIN before allowing high-risk actions",
                            icon = Icons.Rounded.Fingerprint,
                            checked = s.confirmHighRisk,
                            onCheckedChange = { on ->
                                if (on) {
                                    update { it.copy(confirmHighRisk = true) }
                                } else {
                                    scope.launch {
                                        val confirmed = SecureConfirm.confirm(
                                            context,
                                            "Stop confirming risky approvals?",
                                            "High-risk actions will be allowed without your fingerprint, face or PIN",
                                        )
                                        if (confirmed) container.settings.update { it.copy(confirmHighRisk = false) }
                                    }
                                }
                            },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- Demo
            item(key = "demo") {
                SegmentedGroup(title = "Demo") {
                    item { shape ->
                        SwitchRow(
                            shape = shape,
                            title = "Demo mode",
                            summary = "Show sample computers and sessions. Your paired computers stay paired.",
                            icon = Icons.Rounded.AutoAwesome,
                            checked = s.demoMode,
                            onCheckedChange = { on -> update { it.copy(demoMode = on) } },
                        )
                    }
                }
            }

            // ---------------------------------------------------------------- About
            item(key = "about") {
                SegmentedGroup(Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()), title = "About") {
                    item { shape ->
                        SegmentedRow(
                            shape = shape,
                            title = "Baton",
                            summary = version?.let { "Version $it" } ?: "Version",
                            icon = Icons.Rounded.Info,
                        )
                    }
                    item { shape ->
                        ClickRow(
                            shape = shape,
                            title = "Set up a computer",
                            summary = "Install the Baton bridge and pair it with this phone",
                            icon = Icons.Rounded.Terminal,
                            trailingIcon = if (showSetup) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            onClickLabel = if (showSetup) "Hide instructions" else "Show instructions",
                            onClick = {
                                haptics.play(HapticSignature.Tick)
                                showSetup = !showSetup
                            },
                        )
                    }
                    if (showSetup) {
                        item { shape ->
                            SegmentedRow(
                                shape = shape,
                                title = "On each computer",
                                summary = "Needs Node.js 20 or newer, and Claude Code or Codex signed in as usual",
                                below = { SetupSteps(Modifier.padding(top = 8.dp)) },
                            )
                        }
                    }
                    item { shape ->
                        SegmentedRow(
                            shape = shape,
                            title = "Open-source licences",
                            summary = "Built with open-source software under the Apache License 2.0: AndroidX, " +
                                "Jetpack Compose and Material 3, Material Icons, Kotlin, kotlinx.coroutines, " +
                                "kotlinx.serialization and OkHttp. QR scanning uses the Google Play services code scanner.",
                            icon = Icons.AutoMirrored.Rounded.MenuBook,
                        )
                    }
                }
            }
            item(key = "footer") {
                Text(
                    "Your computers talk to this phone directly. Nothing goes through the cloud.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
                )
            }
        }
    }
}

private fun strengthLabel(intensity: Float): String {
    val percent = (intensity * 100).roundToInt()
    val name = when {
        intensity < 0.45f -> "Subtle"
        intensity < 0.8f -> "Standard"
        else -> "Strong"
    }
    return "$name · $percent%"
}

private fun appVersion(context: Context): String? {
    val pm = context.packageManager
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        pm.getPackageInfo(context.packageName, 0)
    }
    return info.versionName
}
