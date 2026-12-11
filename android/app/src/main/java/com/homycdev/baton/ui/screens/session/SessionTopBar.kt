package com.homycdev.baton.ui.screens.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.DriveFileRenameOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.AgentAvatar

/**
 * Back · avatar + title + "<machine> › <project> · <model label>" · Changes (with how many files
 * changed) · overflow.
 */
@Composable
internal fun SessionTopBar(
    entry: SessionEntry?,
    fallbackTitle: String,
    onBack: () -> Unit,
    onDetails: () -> Unit,
    onRename: () -> Unit,
    onCopyResumeCommand: () -> Unit,
    onTakeOver: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    modelLabel: String? = null,
    changedFiles: Int = 0,
    onChanges: () -> Unit = {},
) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
        },
        title = {
            if (entry == null) {
                Text(fallbackTitle, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                val session = entry.session
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AgentAvatar(agent = session.agent, status = session.status, size = 36.dp)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = sessionTitle(session),
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val subtitle = sessionSubtitle(entry.machineName, session, modelLabel ?: session.model)
                        if (subtitle.isNotBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        actions = {
            if (entry != null) {
                val session = entry.session
                val caps = session.capabilities
                if (changedFiles > 0) {
                    IconButton(onClick = {
                        haptics.play(HapticSignature.Tick)
                        onChanges()
                    }) {
                        BadgedBox(badge = { Badge { Text(if (changedFiles > 99) "99+" else changedFiles.toString()) } }) {
                            Icon(
                                Icons.Rounded.Difference,
                                contentDescription = if (changedFiles == 1) "Changes, 1 file" else "Changes, $changedFiles files",
                            )
                        }
                    }
                }
                IconButton(onClick = {
                    haptics.play(HapticSignature.Tick)
                    menuOpen = true
                }) {
                    Icon(Icons.Rounded.MoreVert, contentDescription = "More options")
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    shape = RoundedCornerShape(16.dp),
                ) {
                    DropdownMenuItem(
                        text = { Text("Session details") },
                        leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onDetails()
                        },
                    )
                    if (caps.rename && entry.online) {
                        DropdownMenuItem(
                            text = { Text("Rename") },
                            leadingIcon = { Icon(Icons.Rounded.DriveFileRenameOutline, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onRename()
                            },
                        )
                    }
                    if (!session.resumeCommand.isNullOrBlank()) {
                        DropdownMenuItem(
                            text = { Text("Copy resume command") },
                            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onCopyResumeCommand()
                            },
                        )
                    }
                    if (caps.takeover && entry.online && session.control == Control.Observed) {
                        DropdownMenuItem(
                            text = { Text("Take over") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onTakeOver()
                            },
                        )
                    }
                    if (caps.takeover && entry.online && session.control == Control.History) {
                        DropdownMenuItem(
                            text = { Text("Resume here") },
                            leadingIcon = { Icon(Icons.Rounded.PlayArrow, contentDescription = null) },
                            onClick = {
                                menuOpen = false
                                onResume()
                            },
                        )
                    }
                    if (caps.stop && entry.online && session.status != SessionStatus.Ended) {
                        HorizontalDivider(modifier = Modifier.fillMaxWidth())
                        DropdownMenuItem(
                            text = { Text("Stop session") },
                            leadingIcon = { Icon(Icons.Rounded.StopCircle, contentDescription = null) },
                            colors = MenuDefaults.itemColors(textColor = scheme.error, leadingIconColor = scheme.error),
                            onClick = {
                                menuOpen = false
                                onStop()
                            },
                        )
                    }
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = scheme.surface,
            scrolledContainerColor = scheme.surfaceContainer,
        ),
    )
}

@Composable
internal fun RenameSessionDialog(currentTitle: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(currentTitle, TextRange(0, currentTitle.length)))
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val valid = value.text.isNotBlank() && value.text.trim() != currentTitle.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename session") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                label = { Text("Title") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) onRename(value.text.trim()) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(onClick = { onRename(value.text.trim()) }, enabled = valid) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun ConfirmStopDialog(machineName: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.StopCircle, contentDescription = null) },
        title = { Text("Stop this session?") },
        text = { Text("The agent on $machineName stops and the session ends. You can resume it later from its history.") },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Stop session", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
internal fun ConfirmTakeoverDialog(entry: SessionEntry, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val where = originLabel(entry.session.origin)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.AutoMirrored.Rounded.Login, contentDescription = null) },
        title = { Text("Take over from $where?") },
        text = {
            Text(
                "Baton resumes this ${entry.session.agent.displayName} session on ${entry.machineName} so you can steer it " +
                    "and answer approvals from your phone. It may continue as a copy of the conversation. " +
                    "Close it in $where first so two agents don't edit the same files.",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Take over") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
