package com.homycdev.baton.ui.screens.lab

import android.content.ClipData
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.unit.dp
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class AdbCommand(val title: String, val command: String)

/** The research doc's audition commands (syntax verified on an API 35 emulator) plus the playground design. */
internal fun adbCommands(playground: String): List<AdbCommand> = listOf(
    AdbCommand("What the vibrator reports, and what played recently", "adb shell dumpsys vibrator_manager"),
    AdbCommand("Every vibrator command on this Android version", "adb shell cmd vibrator_manager help"),
    AdbCommand("A knock without Baton: CLICK, 130 ms, CLICK", "adb shell cmd vibrator_manager synced -f -d knock primitives 1 -w 130 1"),
    AdbCommand("Your playground design", playground),
    AdbCommand("Stop whatever is playing", "adb shell cmd vibrator_manager cancel"),
)

/** "From a computer": copyable adb commands for auditioning haptics over USB debugging. */
@Composable
internal fun AdbCard(commands: List<AdbCommand>, modifier: Modifier = Modifier) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1_500)
            copied = null
        }
    }
    LabCard(modifier) {
        Text(
            "With USB debugging on, these play and inspect vibrations from a terminal. Recent vibrations, " +
                "and why any were ignored, appear at the end of dumpsys.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            commands.forEach { cmd ->
                CommandRow(
                    cmd,
                    copied = copied == cmd.command,
                    onCopy = {
                        scope.launch {
                            runCatching { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("adb command", cmd.command))) }
                                .onSuccess { copied = cmd.command }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun CommandRow(cmd: AdbCommand, copied: Boolean, onCopy: () -> Unit) {
    Column {
        Text(cmd.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = LocalBatonColors.current.codeBg,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
                ) {
                    Text(cmd.command, style = BatonCode.small, softWrap = false, color = MaterialTheme.colorScheme.onSurface)
                }
                IconButton(onClick = onCopy) {
                    Crossfade(copied, label = "copy") { done ->
                        Icon(
                            if (done) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                            contentDescription = if (done) "Copied" else "Copy command: ${cmd.title}",
                            tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
