package com.homycdev.baton.ui.screens.session

import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Campaign
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.automirrored.rounded.ScheduleSend
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.TranscriptState
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.MarkdownText
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.theme.LocalBatonColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the newest item on screen while the user is at the bottom ("follow tail"); otherwise
 * raises [newActivity] for the "New activity" pill.
 */
@Stable
internal class TailFollower {
    /** The list is at (or within a few pixels of) the newest item. */
    var atBottom by mutableStateOf(true)
        internal set
    var newActivity by mutableStateOf(false)
    var follow = true
    var forceNext = false
    var newestKey: String? = null
}

/** What transcript rows can ask the screen to do. Created once per screen. */
@Immutable
internal class TranscriptActions(
    val openOrchestration: (itemId: String) -> Unit,
    /** Open the Changes sheet, for these change items only (one turn) or for all when null. */
    val openChanges: (editIds: List<String>?) -> Unit,
    val retryPending: (PendingMessage) -> Unit,
    val editPending: (PendingMessage) -> Unit,
)

/**
 * When each tool call started running, as this screen saw it. A call that waited for an approval
 * starts its timer when it leaves `pending`, not when the agent asked (audit M4).
 */
internal class ToolClock {
    private val seenPending = HashSet<String>()
    private val starts = HashMap<String, Long>()

    fun runStart(itemId: String, pending: Boolean, itemTs: Long, now: Long): Long? {
        if (pending) {
            seenPending += itemId
            return null
        }
        return starts.getOrPut(itemId) { if (itemId in seenPending || itemTs <= 0) now else itemTs }
    }
}

internal val LocalToolClock = staticCompositionLocalOf { ToolClock() }

/**
 * The transcript, newest at the bottom (reverseLayout keeps the newest item anchored on top of
 * the composer, also while it streams and while the keyboard opens). [pending] are the messages
 * still on their way to the computer, shown after the newest row.
 */
@Composable
internal fun TranscriptList(
    state: TranscriptState,
    rows: List<TranscriptRow>,
    pending: List<PendingMessage>,
    listState: LazyListState,
    follower: TailFollower,
    anchor: TranscriptAnchor,
    actions: TranscriptActions,
    awaitingApproval: Boolean,
    onLoadOlder: suspend () -> Unit,
    onRetry: () -> Unit,
    sessionCreatedAt: Long,
    emptyHint: String,
    modifier: Modifier = Modifier,
) {
    val display = remember(rows) { rows.asReversed() }
    val pendingDisplay = remember(pending) { pending.asReversed() }
    val latestTodoId = remember(state.items) { state.items.lastOrNull { it.tool?.kind == ToolKind.Todo }?.id }
    val scope = rememberCoroutineScope()
    val latestState by rememberUpdatedState(state)
    val loadOlder by rememberUpdatedState(onLoadOlder)

    val keys = remember(display, pendingDisplay) {
        ArrayList<Any>(display.size + pendingDisplay.size + 1).apply {
            pendingDisplay.forEach { add(it.key) }
            display.forEach { add(it.key) }
            add(START_KEY)
        }
    }
    SideEffect { anchor.keys = keys }

    val newestKey = pendingDisplay.firstOrNull()?.key ?: display.firstOrNull()?.key
    SideEffect {
        if (newestKey != follower.newestKey) {
            val firstLoad = follower.newestKey == null
            follower.newestKey = newestKey
            if (!firstLoad && newestKey != null) {
                if (follower.follow || follower.forceNext) {
                    anchor.release()
                    listState.requestScrollToItem(0)
                    follower.newActivity = false
                } else {
                    follower.newActivity = true
                }
            }
            follower.forceNext = false
        }
    }
    LaunchedEffect(listState, follower) {
        snapshotFlow { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset < 96 }
            .collect { atBottom ->
                follower.atBottom = atBottom
                follower.follow = atBottom
                if (atBottom) follower.newActivity = false
            }
    }

    // Earlier pages: loaded automatically near the top; a failed page shows "Retry" instead of
    // silently trying again and again (audit m15).
    var olderFailed by remember { mutableStateOf(false) }
    var olderBusy by remember { mutableStateOf(false) }
    fun requestOlder() {
        if (olderBusy) return
        olderBusy = true
        olderFailed = false
        scope.launch {
            val before = latestState.items.size
            try {
                loadOlder()
                // The new page arrives through the transcript flow, a frame or two after the call returns.
                val arrived = withTimeoutOrNull(OLDER_SETTLE_MS) {
                    snapshotFlow { latestState }.first { !it.loadingMore && (it.items.size != before || !it.hasMore) }
                }
                olderFailed = arrived == null && latestState.hasMore && latestState.items.size == before
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                olderFailed = true
            } finally {
                olderBusy = false
            }
        }
    }
    val canLoadOlder = state.hasMore && !state.loadingMore && !state.loading && rows.isNotEmpty() && !olderFailed && !olderBusy
    LaunchedEffect(listState, canLoadOlder) {
        if (!canLoadOlder) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            info.totalItemsCount > 0 && lastVisible >= info.totalItemsCount - 3
        }
            .distinctUntilChanged()
            .filter { it }
            .collect { requestOlder() }
    }

    if (rows.isEmpty() && pending.isEmpty()) {
        TranscriptPlaceholder(state, emptyHint, onRetry, modifier)
        return
    }

    val motion = MaterialTheme.motionScheme
    val timeFormat = LocalTimeFormat.current
    LazyColumn(
        state = listState,
        reverseLayout = true,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
    ) {
        items(pendingDisplay, key = { it.key }, contentType = { PENDING_TYPE }) { message ->
            PendingBubble(
                message = message,
                onRetry = { actions.retryPending(message) },
                onEdit = { actions.editPending(message) },
                modifier = Modifier
                    .fillMaxWidth()
                    .animateItem(fadeInSpec = motion.defaultEffectsSpec(), placementSpec = null, fadeOutSpec = null),
            )
        }
        items(display, key = { it.key }, contentType = { it.type }) { row ->
            val resize = remember(row.key, anchor) { RowResize { collapsing -> anchor.holdTop(row.key, collapsing) } }
            CompositionLocalProvider(LocalRowResize provides resize) {
                TranscriptRowView(
                    row = row,
                    latestPlan = row is TranscriptRow.Tool && row.item.id == latestTodoId,
                    awaitingApproval = awaitingApproval,
                    actions = actions,
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = motion.defaultEffectsSpec(),
                            placementSpec = null,
                            fadeOutSpec = motion.fastEffectsSpec(),
                        ),
                )
            }
        }
        item(key = START_KEY, contentType = -1) {
            Box(Modifier.fillMaxWidth().animateItem(), contentAlignment = Alignment.Center) {
                when {
                    state.loadingMore || olderBusy -> Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
                        BusyGlyph(Modifier.size(36.dp), label = "Loading earlier messages")
                    }
                    state.error != null -> InlineError(state.error, onRetry)
                    olderFailed -> InlineError("Couldn't load earlier messages", ::requestOlder)
                    state.hasMore -> TextButton(onClick = ::requestOlder) { Text("Load earlier messages") }
                    else -> Text(
                        text = if (sessionCreatedAt > 0) {
                            "Start of session · ${transcriptTimeLabel(sessionCreatedAt, timeFormat = timeFormat)}"
                        } else {
                            "Start of session"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            }
        }
    }
}

private const val START_KEY = "__start"
private const val PENDING_TYPE = 9
private const val OLDER_SETTLE_MS = 1_500L

@Composable
private fun TranscriptRowView(
    row: TranscriptRow,
    latestPlan: Boolean,
    awaitingApproval: Boolean,
    actions: TranscriptActions,
    modifier: Modifier,
) {
    when (row) {
        is TranscriptRow.Time -> TimeSeparator(row.ts, modifier)
        is TranscriptRow.User -> UserBubble(row.item, modifier)
        is TranscriptRow.Assistant -> AssistantMessage(row.item, modifier)
        is TranscriptRow.Reasoning -> ReasoningRow(row, modifier)
        is TranscriptRow.Tool -> ToolCard(
            item = row.item,
            tool = row.tool,
            modifier = modifier,
            latestPlan = latestPlan,
            awaitingApproval = awaitingApproval,
            onOpenOrchestration = actions.openOrchestration,
        )
        is TranscriptRow.Explore -> ExploreGroup(row, modifier, awaitingApproval = awaitingApproval)
        is TranscriptRow.System -> SystemNote(row.item, modifier)
        is TranscriptRow.Error -> ErrorCard(row.item, modifier)
        is TranscriptRow.TurnEnd -> TurnEndDivider(row, onViewChanges = { actions.openChanges(row.editIds) }, modifier = modifier)
    }
}

@Composable
private fun TimeSeparator(ts: Long, modifier: Modifier) {
    Text(
        text = transcriptTimeLabel(ts, timeFormat = LocalTimeFormat.current),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier.padding(top = 4.dp).semantics { heading() },
    )
}

/** Your message: a bubble on the right, with "Note via Baton" / "Queued" under it when it got there another way. */
@Composable
private fun UserBubble(item: TranscriptItem, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val resize = LocalRowResize.current
    val text = item.text.orEmpty().trimEnd()
    val long = remember(text) { text.length > 900 || text.count { it == '\n' } > 14 }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val via = item.via
    Column(modifier.padding(start = 48.dp), horizontalAlignment = Alignment.End) {
        Surface(
            color = if (via == MessageVia.Nudge) scheme.secondaryContainer else scheme.primaryContainer,
            contentColor = if (via == MessageVia.Nudge) scheme.onSecondaryContainer else scheme.onPrimaryContainer,
            shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = 6.dp, bottomStart = 22.dp),
        ) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = if (long) 4.dp else 10.dp)) {
                val ink = LocalContentColor.current
                SelectionContainer {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = if (long && !expanded) 12 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (long) {
                    TextButton(
                        onClick = {
                            resize?.beforeResize(collapsing = expanded)
                            expanded = !expanded
                        },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(if (expanded) "Show less" else "Show more", color = ink)
                    }
                }
            }
        }
        when (via) {
            MessageVia.Nudge -> BubbleLabel(Icons.Rounded.Campaign, "Note via ${item.from?.takeIf { it.isNotBlank() } ?: "Baton"}")
            MessageVia.Queued -> BubbleLabel(Icons.Rounded.Schedule, "Queued while busy")
            null -> Unit
        }
    }
}

@Composable
private fun BubbleLabel(icon: ImageVector, text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(
        modifier = Modifier.padding(top = 4.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

/** A message on its way: "Sending…", then "Sent" until the computer's copy arrives, or "Not sent" with Retry / Edit. */
@Composable
private fun PendingBubble(message: PendingMessage, onRetry: () -> Unit, onEdit: () -> Unit, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val failed = message.state == PendingState.Failed
    val actions = if (failed) {
        listOf(
            CustomAccessibilityAction("Retry") { onRetry(); true },
            CustomAccessibilityAction("Edit") { onEdit(); true },
        )
    } else {
        emptyList()
    }
    Column(
        modifier
            .padding(start = 48.dp)
            .semantics { customActions = actions },
        horizontalAlignment = Alignment.End,
    ) {
        Surface(
            color = if (failed) scheme.errorContainer else scheme.primaryContainer.copy(alpha = 0.72f),
            contentColor = if (failed) scheme.onErrorContainer else scheme.onPrimaryContainer,
            shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp, bottomEnd = 6.dp, bottomStart = 22.dp),
        ) {
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 12,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        when (message.state) {
            PendingState.Sending -> Row(
                Modifier.padding(top = 4.dp, end = 6.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ScheduleSend, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (message.nudge) "Sending note…" else "Sending…", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
            PendingState.Sent -> BubbleLabel(Icons.Rounded.Check, if (message.nudge) "Note sent" else "Sent")
            PendingState.Failed -> Row(
                Modifier.padding(top = 2.dp).semantics(mergeDescendants = false) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = baton.error, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = message.error?.let { "Not sent · $it" } ?: "Not sent",
                    style = MaterialTheme.typography.labelSmall,
                    color = baton.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                TextButton(onClick = onEdit) {
                    Icon(Icons.AutoMirrored.Rounded.Undo, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Edit")
                }
                TextButton(onClick = onRetry) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Retry")
                }
            }
        }
    }
}

@Composable
private fun AssistantMessage(item: TranscriptItem, modifier: Modifier) {
    ProvideTextStyle(MaterialTheme.typography.bodyLarge) {
        MarkdownText(
            text = item.text.orEmpty(),
            streaming = item.streaming == true,
            modifier = modifier,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ReasoningRow(row: TranscriptRow.Reasoning, modifier: Modifier) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val resize = LocalRowResize.current
    val reduced = LocalReducedMotion.current
    val item = row.item
    val streaming = item.streaming == true
    val text = item.text.orEmpty()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chevron")
    val label = when {
        streaming -> "Thinking…"
        row.durationMs != null -> "Thought for ${formatDuration(row.durationMs)}"
        else -> "Thought"
    }
    val pulse = if (streaming && !reduced) {
        val transition = rememberInfiniteTransition(label = "thinking")
        transition.animateFloat(1f, 0.45f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "thinkingAlpha")
    } else {
        null
    }
    Column(modifier) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = text.isNotBlank(), role = Role.Button, onClickLabel = if (expanded) "Hide thoughts" else "Show thoughts") {
                    resize?.beforeResize(collapsing = expanded)
                    expanded = !expanded
                    haptics.play(HapticSignature.Tick)
                }
                .heightIn(min = 48.dp)
                .padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Psychology,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.graphicsLayer { alpha = pulse?.value ?: 1f },
            )
            if (text.isNotBlank()) {
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 2.dp).size(18.dp).rotate(chevron),
                )
            }
        }
        AnimatedVisibility(
            visible = expanded && text.isNotBlank(),
            enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            val bar = scheme.outlineVariant
            Box(
                Modifier
                    .padding(start = 12.dp, top = 2.dp, bottom = 4.dp)
                    .drawBehind {
                        drawLine(bar, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 2.dp.toPx())
                    }
                    .padding(start = 14.dp),
            ) {
                ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                    MarkdownText(text = text, streaming = streaming, color = scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun SystemNote(item: TranscriptItem, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val text = item.text?.takeIf { it.isNotBlank() } ?: item.tool?.title ?: return
    Box(modifier, contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(12.dp), color = scheme.surfaceContainer, contentColor = scheme.onSurfaceVariant) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Info, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = text.trim(),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** "Done in 4m 12s · 3 files changed · +40 −12 · View changes" after a turn that changed files (audit m14). */
@Composable
private fun TurnEndDivider(row: TranscriptRow.TurnEnd, onViewChanges: () -> Unit, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val files = if (row.files == 1) "1 file changed" else "${row.files} files changed"
    val done = row.durationMs?.takeIf { it >= 1_000 }?.let { "Done in ${formatDuration(it)}" } ?: "Done"
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant)
        Surface(
            onClick = onViewChanges,
            shape = CircleShape,
            color = scheme.surfaceContainer,
            contentColor = scheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
            Row(
                Modifier
                    .clearAndSetSemantics { contentDescription = "$done. $files, ${row.added} lines added, ${row.removed} removed. View changes" }
                    .heightIn(min = 48.dp)
                    .padding(start = 12.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Difference, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("$done · $files", style = MaterialTheme.typography.labelMedium, maxLines = 2)
                Spacer(Modifier.width(6.dp))
                Text("+${row.added}", style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), color = baton.diffAddFg)
                Spacer(Modifier.width(3.dp))
                Text("−${row.removed}", style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), color = baton.diffDelFg)
            }
        }
        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant)
    }
}

@Composable
private fun ErrorCard(item: TranscriptItem, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHaptics.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1_600)
            copied = false
        }
    }
    val text = item.text?.trim().orEmpty().ifEmpty { "The agent reported an error." }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = scheme.errorContainer,
        contentColor = scheme.onErrorContainer,
    ) {
        Row(Modifier.padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, modifier = Modifier.padding(top = 2.dp).size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).padding(top = 1.dp)) {
                Text("Error", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                SelectionContainer {
                    Text(text = text, style = MaterialTheme.typography.bodyMedium, maxLines = 30, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(
                onClick = {
                    scope.launch {
                        try {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Error", text)))
                            copied = true
                            haptics.play(HapticSignature.Tick)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: RuntimeException) {
                            copied = false
                        }
                    }
                },
            ) {
                Icon(
                    imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = if (copied) "Copied" else "Copy error",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun InlineError(message: String, onRetry: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.padding(vertical = 4.dp).semantics(mergeDescendants = false) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = scheme.error, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        TextButton(onClick = onRetry) { Text("Retry") }
    }
}

/** A loading indicator, or a still shape with the same meaning when animations are off (audit m16). */
@Composable
internal fun BusyGlyph(modifier: Modifier = Modifier, label: String? = null, color: Color = MaterialTheme.colorScheme.primary) {
    val described = if (label != null) Modifier.semantics { contentDescription = label } else Modifier
    if (LocalReducedMotion.current) {
        Box(modifier.then(described), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .fillMaxSize(0.62f)
                    .clip(MaterialShapes.Cookie9Sided.toShape())
                    .drawBehind { drawRect(color) },
            )
        }
    } else {
        LoadingIndicator(modifier = modifier.then(described), color = color)
    }
}

@Composable
private fun TranscriptPlaceholder(state: TranscriptState, emptyHint: String, onRetry: () -> Unit, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(modifier.fillMaxSize().padding(horizontal = 32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                state.loading -> {
                    BusyGlyph(Modifier.size(56.dp))
                    Text("Loading transcript…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                state.error != null -> {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = scheme.error, modifier = Modifier.size(40.dp))
                    Text("Couldn't load the transcript", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    Text(state.error, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    FilledTonalButton(onClick = onRetry) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Try again")
                    }
                }
                else -> {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(40.dp))
                    Text("Nothing here yet", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                    Text(emptyHint, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

/** "↓ New activity" pill (or a compact "jump to latest" button when scrolled far up). */
@Composable
internal fun JumpToLatestButton(visible: Boolean, newActivity: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec(), initialScale = 0.8f),
        exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec(), targetScale = 0.8f),
    ) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = if (newActivity) scheme.primary else scheme.surfaceContainerHighest,
            contentColor = if (newActivity) scheme.onPrimary else scheme.onSurface,
            shadowElevation = 3.dp,
        ) {
            Row(
                modifier = Modifier.heightIn(min = 48.dp).padding(horizontal = if (newActivity) 16.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowDownward,
                    contentDescription = if (newActivity) null else "Jump to latest",
                    modifier = Modifier.size(18.dp),
                )
                if (newActivity) {
                    Spacer(Modifier.width(6.dp))
                    Text("New activity", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
