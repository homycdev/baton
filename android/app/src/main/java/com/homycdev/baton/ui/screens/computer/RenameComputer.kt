package com.homycdev.baton.ui.screens.computer

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.SettingsBackupRestore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.screens.home.requestScope
import com.homycdev.baton.ui.theme.BatonCode
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Rename a computer (docs/PROTOCOL.md `machine.rename`): prefilled and selected, 1–64 characters,
 * plus "Use <computer>'s own name", which sends an empty name so the computer's own name (its
 * hostname) comes back.
 *
 * [hostname] is the computer's own name when known; the restore button is hidden when the
 * computer already uses it.
 */
@Composable
internal fun RenameComputerDialog(
    current: String,
    hostname: String?,
    onDismiss: () -> Unit,
    onRename: (name: String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var value by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(current, selection = TextRange(0, current.length)))
    }
    var edited by rememberSaveable { mutableStateOf(false) }
    val check = checkComputerName(value.text, current)
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) {
        try {
            focus.requestFocus()
        } catch (_: RuntimeException) {
            // not attached yet
        }
    }
    val own = hostname?.trim()?.takeIf { it.isNotEmpty() }
    val offerOwnName = own == null || own != current.trim()
    val length = nameLength(normaliseComputerName(value.text))
    val error = when {
        !edited -> null
        check is NameCheck.Empty -> "Enter a name"
        check is NameCheck.TooLong -> "Use $ComputerNameMaxLength characters or fewer"
        else -> null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
        title = { Text("Rename computer") },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = {
                        if (it.text != value.text) edited = true
                        value = it
                    },
                    label = { Text("Name") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = {
                        Text(
                            error ?: "$length/$ComputerNameMaxLength",
                            modifier = Modifier.semantics { if (error != null) liveRegion = LiveRegionMode.Polite },
                        )
                    },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Words,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { (check as? NameCheck.Ok)?.let { onRename(it.name) } }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focus),
                )
                if (offerOwnName) {
                    Spacer(Modifier.height(4.dp))
                    TextButton(
                        onClick = { onRename("") },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
                    ) {
                        Icon(
                            Icons.Rounded.SettingsBackupRestore,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.IconSize),
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Column {
                            Text(ownNameLabel(current), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (own != null) {
                                Text(
                                    own,
                                    style = BatonCode.small,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { (check as? NameCheck.Ok)?.let { onRename(it.name) } },
                enabled = check is NameCheck.Ok,
            ) { Text("Rename") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Which computer's rename dialog is open (survives rotation). */
@Stable
internal class ComputerRenamer internal constructor(private val target: MutableState<String?>) {
    val machineId: String? get() = target.value

    fun open(machineId: String) {
        target.value = machineId
    }

    fun close() {
        target.value = null
    }
}

/**
 * Remembers a [ComputerRenamer] and hosts its dialog. The rename runs in [requestScope] so it
 * finishes even if the user leaves the screen; the outcome is reported in [snackbar] (Press
 * haptic on confirm).
 */
@Composable
internal fun rememberComputerRenamer(snackbar: SnackbarHostState): ComputerRenamer {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val uiScope = rememberCoroutineScope()
    val target = rememberSaveable { mutableStateOf<String?>(null) }
    val renamer = remember(target) { ComputerRenamer(target) }
    val machines by repo.machines.collectAsStateWithLifecycle()

    val id = target.value
    if (id != null) {
        val machine: MachineState? = machines.firstOrNull { it.id == id }
        if (machine == null) {
            SideEffect { renamer.close() }
        } else {
            val oldName = machine.displayName
            RenameComputerDialog(
                current = oldName,
                hostname = machine.info?.hostname,
                onDismiss = renamer::close,
                onRename = { name ->
                    renamer.close()
                    haptics.play(HapticSignature.Press)
                    requestScope.launch {
                        val result = repo.renameMachine(id, name)
                        val text = when {
                            result.isFailure -> result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                                ?: "Couldn't rename $oldName"
                            name.isEmpty() -> "$oldName uses its own name again"
                            else -> "Renamed to “$name”"
                        }
                        if (uiScope.isActive) uiScope.launch { snackbar.showSnackbar(text, withDismissAction = true) }
                    }
                },
            )
        }
    }
    return renamer
}
