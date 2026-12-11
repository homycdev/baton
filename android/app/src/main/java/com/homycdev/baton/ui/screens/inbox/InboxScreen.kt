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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.FrontHand
import androidx.compose.material.icons.rounded.HourglassEmpty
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.NoticeLevel
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.system.DecisionLog
import com.homycdev.baton.system.NotificationText
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.relativeTime
import com.homycdev.baton.ui.components.relativeTimeLong
import com.homycdev.baton.ui.screens.computer.projectNameOf
import com.homycdev.baton.ui.screens.home.CountBubble
import com.homycdev.baton.ui.screens.home.SectionHeader
import com.homycdev.baton.ui.screens.home.rememberScreenClock
import com.homycdev.baton.ui.screens.home.whereText
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors
import com.homycdev.baton.ui.theme.groupedItemShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

/**
 * Inbox: what happened, and a compact view of what is waiting (docs/DESIGN.md §8).
 *
 * - "Waiting for you": one dense row per pending request ("Claude wants to run a command · devbox › infra"), at
 *   most three, then "and N more". A row opens its session, where the request is docked; [onReviewApprovals] (Home's
 *   swipeable cards) answers them in a row. The full cards live on Home only.
 * - History grouped by day: finished and failed turns and other notices, and every request answered while Baton ran
 *   ("You allowed a command · from a notification"), each naming "Computer › project". A tap opens the session, or
 *   the computer ([onOpenMachine]) for notices about the computer itself.
 *
 * Each notice is marked read once it has been on screen, so a notice far down stays new until seen.
 */
@Composable
fun InboxScreen(
    onOpenSession: (machineId: String, sessionId: String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenMachine: ((machineId: String) -> Unit)? = null,
    onReviewApprovals: (() -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val repo = container.repository
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val inbox by repo.inbox.collectAsStateWithLifecycle()
    val approvals by repo.approvals.collectAsStateWithLifecycle()
    val sessions by repo.sessions.collectAsStateWithLifecycle()
    val decisions by DecisionLog.records.collectAsStateWithLifecycle()
    val now = rememberScreenClock()
    val listState = rememberLazyListState()

    // Notices that were unread when they came into view keep their emphasis for this visit.
    val freshThisVisit = remember { mutableStateMapOf<String, Boolean>() }
    val seenThisVisit = remember { HashSet<String>() }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(repo, lifecycleOwner, listState) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val visibleKeys = snapshotFlow {
                val info = listState.layoutInfo
                info.visibleItemsInfo
                    .filter { mostlyVisible(it.offset, it.size, info.viewportStartOffset, info.viewportEndOffset) }
                    .mapNotNullTo(HashSet()) { it.key as? String }
            }
            combine(visibleKeys, repo.inbox) { visible, list -> visible to list }.collectLatest { (visible, list) ->
                // Seen = on screen while the list rests for a moment, not flicked past (or shown for one frame
                // while the screen loads).
                delay(SeenAfterMs)
                val unread = list.filter { !it.read }
                visible.filterTo(seenThisVisit) { it.startsWith("n:") }
                unread.map(::noticeRowKey).filter { it in visible }.forEach { freshThisVisit[it] = true }
                // Each notice is read once it has rested on screen; one further down stays new until scrolled to.
                val seen = unread.filter { noticeRowKey(it) in seenThisVisit }
                if (seen.isNotEmpty()) {
                    delay(MarkReadDelayMs)
                    repo.markInboxRead(seen.map { it.key })
                }
            }
        }
    }

    val context = LocalContext.current
    val clock = remember(context) { android.text.format.DateFormat.getTimeFormat(context) }
    val todayStart = remember(now / 60_000L) { startOfDay(now) }
    // Rows of earlier days show their time of day (the day is in the header), today's how long ago.
    val timeLabel: (Long) -> String = { at -> if (at >= todayStart) relativeTime(at, now) else clock.format(java.util.Date(at)) }
    val freshKeys = freshThisVisit.keys.toSet()
    val rows = remember(inbox, decisions, sessions, freshKeys) { buildInboxRows(inbox, decisions, sessions, freshKeys) }
    val days = remember(rows, now / 60_000L) { groupByDay(rows, now) }
    val (preview, more) = remember(approvals) { waitingPreview(approvals) }
    val freshCount = rows.count { it is InboxRow.Notice && it.unread }
    val subtitle = inboxSubtitle(approvals.size, freshCount, rows.isNotEmpty())

    val open: (InboxRow) -> Unit = { row ->
        val sid = row.sessionId
        when {
            sid != null -> {
                haptics.play(HapticSignature.Tick)
                onOpenSession(row.machineId, sid)
            }
            onOpenMachine != null -> {
                haptics.play(HapticSignature.Tick)
                onOpenMachine(row.machineId)
            }
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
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
        containerColor = scheme.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (approvals.isEmpty() && rows.isEmpty()) {
                item(key = "empty", contentType = "state") {
                    InboxEmptyState(Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut))
                }
            }
            if (approvals.isNotEmpty()) {
                item(key = "waiting", contentType = "waiting") {
                    WaitingCard(
                        shown = preview,
                        more = more,
                        total = approvals.size,
                        now = now,
                        onOpen = { entry ->
                            haptics.play(HapticSignature.Tick)
                            onOpenSession(entry.machineId, entry.approval.sessionId)
                        },
                        onReviewAll = onReviewApprovals?.let { review ->
                            {
                                haptics.play(HapticSignature.Tick)
                                review()
                            }
                        },
                        modifier = Modifier
                            .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                            .padding(top = 8.dp, bottom = 4.dp),
                    )
                }
                if (rows.isEmpty()) {
                    item(key = "history-hint", contentType = "hint") {
                        Text(
                            "Finished turns, errors and your answers will show up below.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 24.dp),
                        )
                    }
                }
            }
            days.forEach { day ->
                item(key = day.key, contentType = "header") {
                    SectionHeader(
                        title = day.title,
                        modifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut),
                    )
                }
                itemsIndexed(day.rows, key = { _, row -> row.key }, contentType = { _, row -> row::class.simpleName }) { i, row ->
                    val shape = groupedItemShape(i, day.rows.size)
                    val rowModifier = Modifier.animateItem(itemFadeIn, itemPlacement, itemFadeOut)
                    val onRowClick: (() -> Unit)? = if (row.sessionId != null || onOpenMachine != null) {
                        { open(row) }
                    } else null
                    when (row) {
                        is InboxRow.Notice -> NoticeRow(row, now, timeLabel(row.at), shape, onRowClick, rowModifier)
                        is InboxRow.Decision -> DecisionRow(row, now, timeLabel(row.at), shape, onRowClick, rowModifier)
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------- waiting

/** The pending requests in brief: Home has the full, swipeable cards. */
@Composable
private fun WaitingCard(
    shown: List<ApprovalEntry>,
    more: Int,
    total: Int,
    now: Long,
    onOpen: (ApprovalEntry) -> Unit,
    onReviewAll: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = lerp(scheme.surfaceContainer, baton.waiting, 0.07f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, bottom = 10.dp)
                    .semantics(mergeDescendants = true) { heading() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .background(baton.waiting.copy(alpha = 0.18f), MaterialShapes.Cookie7Sided.toShape()),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.FrontHand, contentDescription = null, tint = baton.waiting, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(12.dp))
                Text("Waiting for you", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                CountBubble(total)
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val count = shown.size + if (onReviewAll != null || more > 0) 1 else 0
                shown.forEachIndexed { i, entry ->
                    WaitingRow(entry, now, groupedItemShape(i, count), onClick = { onOpen(entry) })
                }
                if (onReviewAll != null || more > 0) {
                    ReviewAllRow(more = more, shape = groupedItemShape(count - 1, count), onClick = onReviewAll)
                }
            }
        }
    }
}

@Composable
private fun WaitingRow(entry: ApprovalEntry, now: Long, shape: Shape, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val a = entry.approval
    val title = NotificationText.approvalTitle(a)
    val project = entry.session?.let(::projectNameOf)
    val line = NotificationText.approvalText(a)
    val code = a.kind == ApprovalKind.Command
    val showRisk = a.kind != ApprovalKind.Question && a.kind != ApprovalKind.Plan
    val spoken = buildString {
        append(title).append(". ")
        append(listOfNotNull(entry.machineName.ifBlank { null }, project).joinToString(", ")).append(". ")
        append(line.take(160))
        if (showRisk) append(". ").append(NotificationText.riskLabel(a.risk))
        append(". ").append(relativeTimeLong(a.createdAt, now))
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .clickable(onClickLabel = "Open to answer", role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = spoken
                role = Role.Button
                onClick(label = "Open to answer") {
                    onClick()
                    true
                }
            }
            .heightIn(min = 64.dp)
            .padding(start = 12.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        AgentAvatar(a.agent, status = SessionStatus.Waiting, size = 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(relativeTime(a.createdAt, now), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    whereText(entry.machineName, project),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (showRisk) {
                    Spacer(Modifier.width(8.dp))
                    RiskTag(a.risk)
                }
            }
            if (line.isNotBlank()) {
                Text(
                    if (code) "$ $line" else line,
                    style = if (code) BatonCode.small else MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = if (code) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ReviewAllRow(more: Int, shape: Shape, onClick: (() -> Unit)?) {
    val scheme = MaterialTheme.colorScheme
    val label = when {
        onClick == null -> "And $more more"
        more > 0 -> "Review all on Home · $more more"
        else -> "Review them on Home"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = if (onClick != null) scheme.primary else scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (onClick != null) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = scheme.primary)
        }
    }
}

/** Risk in words and shape, never colour alone. */
@Composable
private fun RiskTag(risk: Risk, modifier: Modifier = Modifier) {
    val color = LocalBatonColors.current.risk(risk)
    val glyph = when (risk) {
        Risk.Low -> MaterialShapes.Circle
        Risk.Medium -> MaterialShapes.Diamond
        Risk.High -> MaterialShapes.Burst
    }.toShape()
    Row(
        modifier
            .background(color.copy(alpha = 0.14f), CircleShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(9.dp).background(color, glyph))
        Spacer(Modifier.width(5.dp))
        Text(NotificationText.riskLabel(risk), style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
    }
}

// ------------------------------------------------------------------------------- history rows

@Composable
private fun NoticeRow(
    row: InboxRow.Notice,
    now: Long,
    time: String,
    shape: Shape,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val notice = row.entry.notice
    val scheme = MaterialTheme.colorScheme
    val accent = noticeColor(notice.level)
    val emphasized = row.unread
    val headline = row.headline.ifBlank { noticeFallbackTitle(notice.kind) }
    val container = if (emphasized) lerp(scheme.surfaceContainer, accent, 0.07f) else scheme.surfaceContainerLow
    val openLabel = if (notice.sessionId != null) "Open session" else "Open computer"
    val spoken = buildString {
        append(headline)
        append(". ").append(listOfNotNull(row.entry.machineName.ifBlank { null }, row.project).joinToString(", "))
        notice.body?.takeIf { it.isNotBlank() }?.let { append(". ").append(it.take(160)) }
        append(". ").append(relativeTimeLong(notice.ts, now))
        if (emphasized) append(". New")
    }
    HistoryRow(
        shape = shape,
        container = container,
        spoken = spoken,
        openLabel = openLabel,
        onOpen = onOpen,
        modifier = modifier,
        glyph = { RowGlyph(noticeGlyph(notice.kind), accent) },
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(
                text = headline,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = time,
                style = MaterialTheme.typography.labelSmall,
                color = if (emphasized) accent else scheme.onSurfaceVariant,
            )
            if (emphasized) {
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .padding(top = 4.dp)
                        .size(8.dp)
                        .background(accent, CircleShape),
                )
            }
        }
        Text(
            whereText(row.entry.machineName, row.project),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        notice.body?.takeIf { it.isNotBlank() }?.let { body ->
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DecisionRow(
    row: InboxRow.Decision,
    now: Long,
    time: String,
    shape: Shape,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val record = row.record
    val (icon, accent) = decisionGlyph(row.outcome)
    val source = decisionSource(record, row.outcome)
    val code = record.kind == ApprovalKind.Command
    val summary = record.summary.ifBlank { record.title }.replace(Regex("\\s+"), " ").trim()
    val spoken = buildString {
        append(row.headline)
        append(". ").append(listOfNotNull(record.machineName.ifBlank { null }, row.project).joinToString(", "))
        if (summary.isNotBlank()) append(". ").append(summary.take(160))
        source?.let { append(". ").append(it) }
        append(". ").append(relativeTimeLong(record.at, now))
    }
    HistoryRow(
        shape = shape,
        container = scheme.surfaceContainerLow,
        spoken = spoken,
        openLabel = "Open session",
        onOpen = onOpen,
        modifier = modifier,
        glyph = { RowGlyph(MaterialShapes.Cookie6Sided to icon, accent) },
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(
                text = row.headline,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(time, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
        Text(
            whereText(record.machineName, row.project),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (summary.isNotBlank()) {
            Text(
                if (code) "$ $summary" else summary,
                style = if (code) BatonCode.small else MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        source?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
    }
}

/** One history row: glyph, then text; one accessibility node that opens the session or computer. */
@Composable
private fun HistoryRow(
    shape: Shape,
    container: Color,
    spoken: String,
    openLabel: String,
    onOpen: (() -> Unit)?,
    modifier: Modifier = Modifier,
    glyph: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(container)
            .then(if (onOpen != null) Modifier.clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen) else Modifier)
            .clearAndSetSemantics {
                contentDescription = spoken
                if (onOpen != null) {
                    role = Role.Button
                    onClick(label = openLabel) {
                        onOpen()
                        true
                    }
                }
            }
            .heightIn(min = 64.dp)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        glyph()
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) { content() }
    }
}

@Composable
private fun RowGlyph(glyph: Pair<RoundedPolygon, ImageVector>, accent: Color) {
    val (polygon, icon) = glyph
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
private fun decisionGlyph(outcome: DecisionOutcome): Pair<ImageVector, Color> {
    val baton = LocalBatonColors.current
    val neutral = MaterialTheme.colorScheme.onSurfaceVariant
    return when (outcome) {
        DecisionOutcome.Allowed, DecisionOutcome.Approved, DecisionOutcome.Answered -> Icons.Rounded.Check to baton.idle
        DecisionOutcome.AllowedAlways, DecisionOutcome.ApprovedAutoEdit -> Icons.Rounded.DoneAll to baton.idle
        DecisionOutcome.Denied -> Icons.Rounded.Close to baton.error
        DecisionOutcome.KeptPlanning, DecisionOutcome.Dismissed -> Icons.AutoMirrored.Rounded.Undo to neutral
        DecisionOutcome.AnsweredElsewhere -> Icons.Rounded.Computer to MaterialTheme.colorScheme.primary
        DecisionOutcome.TimedOut -> Icons.Rounded.HourglassEmpty to neutral
        DecisionOutcome.Withdrawn -> Icons.AutoMirrored.Rounded.Undo to neutral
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
        Text(
            "You're all caught up",
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Requests, finished turns, errors and your answers show up here.",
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

private const val SeenAfterMs = 600L
private const val MarkReadDelayMs = 400L
