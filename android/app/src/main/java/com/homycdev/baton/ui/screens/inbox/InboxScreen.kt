package com.homycdev.baton.ui.screens.inbox

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MarkEmailRead
import androidx.compose.material.icons.rounded.PriorityHigh
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.TaskAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.RoundedPolygon
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.NoticeLevel
import com.homycdev.baton.data.repo.InboxEntry
import com.homycdev.baton.ui.components.ApprovalCard
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.screens.home.KeyboardAwareBox
import com.homycdev.baton.ui.screens.home.SectionHeader
import com.homycdev.baton.ui.screens.home.rememberApprovalResponder
import com.homycdev.baton.ui.screens.home.rememberScreenClock
import com.homycdev.baton.ui.theme.LocalBatonColors
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.delay
import java.util.Calendar

/**
 * Inbox: pending approvals first, then notices (turn complete, needs input, errors, ...) grouped
 * Today / Earlier. Tap a notice to open its session. Notices are marked read while the screen is
 * shown; the ones that were unread keep their emphasis for this visit.
 */
@Composable
fun InboxScreen(
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val inbox by repo.inbox.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val now = rememberScreenClock()
    val snackbar = remember { SnackbarHostState() }
    val responder = rememberApprovalResponder(snackbar)

    LaunchedEffect(approvals) { responder.retain(approvals.mapTo(HashSet()) { it.key }) }

    // Remember what was unread when we looked, then mark everything read.
    val freshThisVisit = remember { mutableStateMapOf<String, Boolean>() }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(repo, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            repo.inbox.collect { list ->
                val unread = list.filter { !it.read }
                if (unread.isNotEmpty()) {
                    unread.forEach { freshThisVisit[noticeKey(it)] = true }
                    delay(MarkReadDelayMs)
                    repo.markInboxRead()
                }
            }
        }
    }

    val startOfToday = remember(now / 60_000L) { startOfDay(now) }
    val today = inbox.filter { it.notice.ts >= startOfToday }
    val earlier = inbox.filter { it.notice.ts < startOfToday }
    val freshCount = inbox.count { !it.read || freshThisVisit[noticeKey(it)] == true }
    val subtitle = when {
        approvals.isNotEmpty() && freshCount > 0 ->
            "${approvals.size} waiting · $freshCount new"
        approvals.isNotEmpty() -> if (approvals.size == 1) "1 request waiting" else "${approvals.size} requests waiting"
        freshCount > 0 -> "$freshCount new"
        inbox.isEmpty() -> "Nothing yet"
        else -> "Up to date"
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val listState = rememberLazyListState()
    val itemFadeIn = remember(motion) { motion.defaultEffectsSpec<Float>() }
    val itemPlacement = remember(motion) { motion.defaultSpatialSpec<IntOffset>() }
    val itemFadeOut = remember(motion) { motion.fastEffectsSpec<Float>() }

    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("Inbox") },
                subtitle = {
                    AnimatedContent(
                        targetState = subtitle,
                        transitionSpec = { fadeIn(motion.defaultEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec()) },
                        label = "inboxSubtitle",
                    ) { text -> Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = scheme.surface,
                    scrolledContainerColor = scheme.surfaceContainer,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        containerColor = scheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
    ) { padding ->
        KeyboardAwareBox(
            Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (approvals.isEmpty() && inbox.isEmpty()) {
                    item(key = "empty", contentType = "state") {
                        InboxEmptyState(Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut))
                    }
                }
                if (approvals.isNotEmpty()) {
                    item(key = "h:approvals", contentType = "header") {
                        SectionHeader(
                            title = "Waiting for you",
                            count = approvals.size,
                            modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                        )
                    }
                    items(approvals, key = { "a:" + it.key }, contentType = { "approval" }) { entry ->
                        ApprovalCard(
                            entry = entry,
                            onDecision = { decision, message, answers -> responder.respond(entry, decision, message, answers) },
                            modifier = Modifier
                                .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                .padding(bottom = 8.dp),
                            swipeable = true,
                            onOpen = { onOpenSession(entry.machineId, entry.approval.sessionId) },
                            inFlight = responder.isInFlight(entry.key),
                        )
                    }
                }
                listOf("Today" to today, "Earlier" to earlier).forEach { (title, group) ->
                    if (group.isNotEmpty()) {
                        item(key = "h:$title", contentType = "header") {
                            SectionHeader(
                                title = title,
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                            )
                        }
                        itemsIndexed(group, key = { _, e -> "n:" + noticeKey(e) }, contentType = { _, _ -> "notice" }) { i, e ->
                            NoticeRow(
                                entry = e,
                                emphasized = !e.read || freshThisVisit[noticeKey(e)] == true,
                                now = now,
                                shape = groupedItemShape(i, group.size),
                                onOpen = e.notice.sessionId?.let { sid -> { onOpenSession(e.machineId, sid) } },
                                modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeRow(
    entry: InboxEntry,
    emphasized: Boolean,
    now: Long,
    shape: Shape,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val notice = entry.notice
    val scheme = MaterialTheme.colorScheme
    val accent = noticeColor(notice.level)
    val container = if (emphasized) lerp(scheme.surfaceContainer, accent, 0.07f) else scheme.surfaceContainerLow
    val spoken = buildString {
        append(notice.title.ifBlank { noticeFallbackTitle(notice.kind) })
        notice.body?.takeIf { it.isNotBlank() }?.let { append(". ").append(it.take(160)) }
        append(". ").append(entry.machineName).append(", ").append(relativeTimeLong(notice.ts, now))
        if (emphasized) append(". New")
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(container)
            .then(
                if (onOpen != null) Modifier.clickable(onClickLabel = "Open session", onClick = onOpen) else Modifier,
            )
            .clearAndSetSemantics {
                contentDescription = spoken
                if (onOpen != null) {
                    onClick(label = "Open session") {
                        onOpen()
                        true
                    }
                }
            }
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        NoticeGlyph(notice.kind, accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = notice.title.ifBlank { noticeFallbackTitle(notice.kind) },
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Medium,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = relativeTime(notice.ts, now),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (emphasized) accent else scheme.onSurfaceVariant,
                )
                if (emphasized) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(8.dp).background(accent, CircleShape))
                }
            }
            notice.body?.takeIf { it.isNotBlank() }?.let { body ->
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = entry.machineName,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun NoticeGlyph(kind: NoticeKind, accent: Color) {
    val (polygon, icon) = noticeGlyph(kind)
    Box(
        Modifier
            .size(40.dp)
            .background(accent.copy(alpha = 0.16f), polygon.toShape()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = accent)
    }
}

@Composable
private fun InboxEmptyState(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val colors = LocalBatonColors.current
    Column(
        modifier
            .fillMaxWidth()
            .padding(top = 72.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(112.dp)
                .background(colors.idle.copy(alpha = 0.16f), MaterialShapes.Cookie9Sided.toShape()),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.MarkEmailRead, contentDescription = null, modifier = Modifier.size(44.dp), tint = colors.idle)
        }
        Spacer(Modifier.height(20.dp))
        Text("You're all caught up", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Approvals, finished turns and errors from your agents show up here.",
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
    }
}

@Composable
private fun noticeColor(level: NoticeLevel): Color {
    val colors = LocalBatonColors.current
    return when (level) {
        NoticeLevel.Info -> MaterialTheme.colorScheme.primary
        NoticeLevel.Success -> colors.idle
        NoticeLevel.Warning -> colors.waiting
        NoticeLevel.Error -> colors.error
    }
}

private fun noticeGlyph(kind: NoticeKind): Pair<RoundedPolygon, ImageVector> = when (kind) {
    NoticeKind.TurnComplete -> MaterialShapes.Cookie9Sided to Icons.Rounded.TaskAlt
    NoticeKind.NeedsInput -> MaterialShapes.Puffy to Icons.Rounded.QuestionAnswer
    NoticeKind.Error -> MaterialShapes.Cookie4Sided to Icons.Rounded.PriorityHigh
    NoticeKind.SessionStarted -> MaterialShapes.Sunny to Icons.Rounded.RocketLaunch
    NoticeKind.SessionEnded -> MaterialShapes.Square to Icons.Rounded.Flag
    NoticeKind.Info -> MaterialShapes.Circle to Icons.Rounded.Info
}

private fun noticeFallbackTitle(kind: NoticeKind): String = when (kind) {
    NoticeKind.TurnComplete -> "Turn finished"
    NoticeKind.NeedsInput -> "Needs your input"
    NoticeKind.Error -> "Something failed"
    NoticeKind.SessionStarted -> "Session started"
    NoticeKind.SessionEnded -> "Session ended"
    NoticeKind.Info -> "Update"
}

private fun noticeKey(entry: InboxEntry): String = "${entry.machineId}/${entry.notice.id}"

private fun startOfDay(now: Long): Long = Calendar.getInstance().apply {
    timeInMillis = now
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

private const val MarkReadDelayMs = 700L
