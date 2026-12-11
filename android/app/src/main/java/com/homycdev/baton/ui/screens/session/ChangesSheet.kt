package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.CodeBlock
import com.homycdev.baton.ui.components.DiffView
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Every file the session changed (in the part of the transcript on the phone), grouped by file:
 * +/− per file, tap a file for its diffs, one wrap toggle for all (audit m14). [onlyIds] narrows
 * it to one turn.
 */
@Composable
internal fun ChangesSheet(
    items: List<TranscriptItem>,
    onlyIds: List<String>?,
    moreHistory: Boolean,
    onShowAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val changeItems = remember(items) { items.filter(ChangesModel::isChange) }
    val files by produceState<List<FileChange>?>(initialValue = null, changeItems, onlyIds) {
        value = withContext(Dispatchers.Default) { ChangesModel.collect(changeItems, onlyIds?.toSet()) }
    }
    var wrap by rememberSaveable { mutableStateOf(false) }
    var open by rememberSaveable(onlyIds) { mutableStateOf(if (onlyIds != null) "*" else "") }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        val list = files
        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (onlyIds != null) "Changes in this turn" else "Changes",
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.semantics { heading() },
                        )
                        if (list != null && list.isNotEmpty()) {
                            Text(
                                text = ChangesModel.summary(list),
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    IconToggleButton(
                        checked = wrap,
                        onCheckedChange = {
                            wrap = it
                            haptics.play(HapticSignature.Tick)
                        },
                        colors = IconButtonDefaults.iconToggleButtonColors(
                            contentColor = scheme.onSurfaceVariant,
                            checkedContentColor = scheme.primary,
                        ),
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.WrapText, contentDescription = "Wrap long lines")
                    }
                }
                if (onlyIds != null) {
                    TextButton(onClick = onShowAll, modifier = Modifier.padding(start = 12.dp)) { Text("Show every change in this session") }
                }
            }
            when {
                list == null -> item(key = "loading") {
                    Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) { BusyGlyph(Modifier.size(40.dp)) }
                }
                list.isEmpty() -> item(key = "empty") {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.Difference, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
                        Spacer(Modifier.height(8.dp))
                        Text("No file changes yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Edits the agent makes show up here, grouped by file.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                else -> {
                    list.forEach { file ->
                        val expanded = open == "*" && list.size == 1 || open == file.path
                        item(key = "f:" + file.path, contentType = "file") {
                            FileRow(
                                file = file,
                                expanded = expanded,
                                onToggle = {
                                    haptics.play(HapticSignature.Tick)
                                    open = if (expanded) "" else file.path
                                },
                            )
                        }
                        if (expanded) {
                            items(file.edits, key = { "e:" + file.path + "/" + it.itemId }, contentType = { "edit" }) { edit ->
                                EditDiff(file, edit, wrap)
                            }
                        }
                    }
                }
            }
            if (moreHistory && onlyIds == null) {
                item(key = "more") {
                    Text(
                        text = "Older messages aren't loaded on this phone, so earlier changes may be missing.",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FileRow(file: FileChange, expanded: Boolean, onToggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "fileChevron")
    val edits = if (file.edits.size == 1) "1 edit" else "${file.edits.size} edits"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = if (expanded) "Hide changes" else "Show changes", onClick = onToggle)
            .semantics {
                stateDescription = if (expanded) "Expanded" else "Collapsed"
                contentDescription = "${file.path}. ${if (file.created) "New file" else edits}. ${file.added} lines added, ${file.removed} removed"
            }
            .heightIn(min = 64.dp)
            .padding(horizontal = 24.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).background(scheme.secondaryContainer, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (file.created) Icons.AutoMirrored.Rounded.NoteAdd else Icons.Rounded.Edit,
                contentDescription = null,
                tint = scheme.onSecondaryContainer,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).clearAndSetSemantics { }) {
            Text(file.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            val meta = listOfNotNull(file.folder.takeIf { it.isNotBlank() }?.let(::shortPath), if (file.created) "new" else edits).joinToString(" · ")
            Text(meta, style = BatonCode.tiny, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        }
        Spacer(Modifier.width(8.dp))
        Row(Modifier.clearAndSetSemantics { }) {
            Text("+${file.added}", style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), color = baton.diffAddFg)
            Spacer(Modifier.width(6.dp))
            Text("−${file.removed}", style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), color = baton.diffDelFg)
        }
        Icon(
            imageVector = Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 6.dp).size(20.dp).rotate(chevron),
        )
    }
}

@Composable
private fun EditDiff(file: FileChange, edit: FileEdit, wrap: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val timeFormat = LocalTimeFormat.current
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (file.edits.size > 1) {
            val index = file.edits.indexOf(edit) + 1
            Text(
                text = if (edit.ts > 0) "Edit $index · ${timeFormat.format(java.util.Date(edit.ts))}" else "Edit $index",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
        }
        val diff = edit.diff
        if (diff != null) {
            val multiFile = remember(diff) { diff.lineSequence().count { it.startsWith("+++ ") } > 1 }
            DiffView(
                diff = diff,
                lineNumbers = true,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 400,
                showFileHeaders = multiFile,
                wrap = wrap,
            )
        } else if (edit.content != null) {
            CodeBlock(
                code = edit.content,
                showTail = false,
                language = languageForPath(file.path),
                label = file.name,
                maxLines = 60,
                textStyle = BatonCode.small,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
