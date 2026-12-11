package com.homycdev.baton.ui.screens.newsession

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderSpecial
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.FsListResult
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.groupedItemShape

private val TrustSaver: Saver<Map<String, Boolean>, Any> = listSaver(
    save = { map -> map.map { (path, trusted) -> (if (trusted) "+" else "-") + path } },
    restore = { saved -> saved.filter { it.isNotEmpty() }.associate { it.substring(1) to (it[0] == '+') } },
)

private sealed interface FolderLoad {
    data object Loading : FolderLoad
    data class Loaded(val result: FsListResult) : FolderLoad
    data class Failed(val message: String) : FolderLoad
}

/**
 * Folder picker on the computer (`fs.list`): breadcrumbs, folders (projects marked), "Use this
 * folder". Back goes up the visited folders, then closes the browser. [onPick] also gets Claude
 * Code's trust of the folder when the computer reported it (project folders only).
 */
@Composable
internal fun FolderBrowser(
    machineId: String,
    machineName: String,
    startPath: String?,
    onPick: (path: String, trusted: Boolean?) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val repo = LocalAppContainer.current.repository
    val haptics = LocalHaptics.current
    val cs = MaterialTheme.colorScheme
    // null = the computer's home folder. History holds the folders visited before (""= home).
    var path by rememberSaveable(machineId) { mutableStateOf(startPath) }
    var history by rememberSaveable(machineId) { mutableStateOf(listOf<String>()) }
    var reload by rememberSaveable { mutableIntStateOf(0) }
    // Trust of folders seen in listings (`FsEntry.trusted`), to tell the sheet about the one picked.
    var trustByPath by rememberSaveable(machineId, stateSaver = TrustSaver) { mutableStateOf(emptyMap<String, Boolean>()) }

    val load by produceState<FolderLoad>(FolderLoad.Loading, machineId, path, reload) {
        value = FolderLoad.Loading
        value = repo.listDir(machineId, path).fold(
            onSuccess = { FolderLoad.Loaded(it) },
            onFailure = { FolderLoad.Failed(it.message?.takeIf(String::isNotBlank) ?: "Couldn't open this folder") },
        )
    }
    val loaded = (load as? FolderLoad.Loaded)?.result
    val currentPath = loaded?.path ?: path
    LaunchedEffect(loaded) {
        val seen = loaded?.entries.orEmpty().mapNotNull { e -> e.trusted?.let { e.path to it } }
        if (seen.isNotEmpty()) trustByPath = (trustByPath + seen).entries.toList().takeLast(200).associate { it.key to it.value }
    }

    fun open(target: String) {
        if (target == currentPath) return
        haptics.play(HapticSignature.Tick)
        history = history + (currentPath ?: "")
        path = target
    }

    fun back() {
        if (history.isEmpty()) {
            onClose()
        } else {
            path = history.last().ifEmpty { null }
            history = history.dropLast(1)
        }
    }
    BackHandler { back() }

    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to the new session")
            }
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text("Choose a folder", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                Text("on $machineName", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            }
        }

        val crumbs = currentPath?.let(::breadcrumbs).orEmpty()
        val crumbState = rememberLazyListState()
        LaunchedEffect(crumbs.size) { if (crumbs.isNotEmpty()) crumbState.animateScrollToItem(crumbs.lastIndex) }
        LazyRow(
            state = crumbState,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            contentPadding = PaddingValues(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(crumbs, key = { _, crumb -> crumb.path }) { index, crumb ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (index > 0) {
                        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                    val last = index == crumbs.lastIndex
                    Surface(
                        onClick = { open(crumb.path) },
                        enabled = !last,
                        shape = RoundedCornerShape(12.dp),
                        color = if (last) cs.secondaryContainer else cs.surfaceContainerHigh,
                        contentColor = if (last) cs.onSecondaryContainer else cs.onSurface,
                        modifier = Modifier.heightIn(min = 40.dp),
                    ) {
                        Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                            Text(
                                crumb.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (last) FontWeight.SemiBold else null,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        Box(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 240.dp)) {
            when (val state = load) {
                FolderLoad.Loading -> Box(Modifier.fillMaxWidth().heightIn(min = 240.dp), contentAlignment = Alignment.Center) {
                    LoadingIndicator(Modifier.size(56.dp))
                }
                is FolderLoad.Failed -> Column(
                    Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(state.message, style = MaterialTheme.typography.bodyLarge, color = cs.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { reload++ }, shapes = ButtonDefaults.shapes()) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Try again")
                        }
                        if (path != null) {
                            TextButton(
                                onClick = {
                                    history = history + (path ?: "")
                                    path = null
                                },
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Icon(Icons.Rounded.Home, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Home folder")
                            }
                        }
                    }
                }
                is FolderLoad.Loaded -> {
                    val result = state.result
                    val folders = result.entries.filter { it.isDir }.distinctBy { it.path }
                    val rows = (if (result.parent != null) 1 else 0) + folders.size
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        result.parent?.let { parent ->
                            item(key = "..") {
                                FolderRow(
                                    name = "Up one level",
                                    detail = shortPath(parent),
                                    project = false,
                                    up = true,
                                    shape = groupedItemShape(0, rows),
                                    onClick = { open(parent) },
                                    modifier = Modifier.animateItem(),
                                )
                            }
                        }
                        val offset = if (result.parent != null) 1 else 0
                        itemsIndexed(folders, key = { _, entry -> entry.path }) { index, entry ->
                            FolderRow(
                                name = entry.name,
                                detail = when {
                                    entry.isProject && entry.trusted == false -> "Project · not trusted in Claude Code"
                                    entry.isProject -> "Project"
                                    else -> null
                                },
                                project = entry.isProject,
                                up = false,
                                shape = groupedItemShape(index + offset, rows),
                                onClick = { open(entry.path) },
                                modifier = Modifier.animateItem(),
                            )
                        }
                        if (folders.isEmpty()) {
                            item(key = "empty") {
                                Text(
                                    "No folders in here.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 16.dp, horizontal = 8.dp).animateItem(),
                                )
                            }
                        }
                    }
                }
            }
        }

        val pickable = loaded?.path
        Button(
            onClick = {
                if (pickable != null) {
                    haptics.play(HapticSignature.Tick)
                    onPick(pickable, trustByPath[pickable] ?: trustByPath[pickable.trimEnd('/', '\\')])
                }
            },
            enabled = pickable != null,
            shapes = ButtonDefaults.shapes(),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .heightIn(min = ButtonDefaults.MediumContainerHeight),
        ) {
            Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column {
                Text("Use this folder")
                if (pickable != null) {
                    Text(
                        shortPath(pickable),
                        style = BatonCode.tiny,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FolderRow(
    name: String,
    detail: String?,
    project: Boolean,
    up: Boolean,
    shape: androidx.compose.ui.graphics.Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cs = MaterialTheme.colorScheme
    Surface(shape = shape, color = cs.surfaceContainerHigh, modifier = modifier.fillMaxWidth()) {
        Row(
            Modifier
                .clickable(role = Role.Button, onClickLabel = "Open", onClick = onClick)
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                when {
                    up -> Icons.Rounded.ArrowUpward
                    project -> Icons.Rounded.FolderSpecial
                    else -> Icons.Rounded.Folder
                },
                contentDescription = null,
                tint = if (project) cs.primary else cs.onSurfaceVariant,
            )
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (detail != null) {
                    Text(
                        detail,
                        style = if (up) BatonCode.small else MaterialTheme.typography.labelMedium,
                        color = if (project) cs.primary else cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!up) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
            }
        }
    }
}
