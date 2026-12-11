package com.homycdev.baton.ui.screens.fanout

import androidx.compose.foundation.background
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.repo.TranscriptState
import com.homycdev.baton.ui.components.AgentAvatar
import com.homycdev.baton.ui.components.MarkdownText
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.screens.home.plainPreview
import com.homycdev.baton.ui.screens.machines.agentProductName
import kotlinx.coroutines.launch

/** Two answers side by side once the screen is at least this wide (foldables, tablets, landscape). */
private val TwoColumnWidth = 600.dp

/**
 * "Compare answers": each started run's newest answer in its own column, swiped through on a phone and two at a
 * time on wider screens. A column subscribes to its run's transcript only while it is on screen.
 */
@Composable
internal fun CompareAnswers(
    board: FanOutBoard,
    now: Long,
    onOpen: (StartedRun) -> Unit,
    onKeep: ((StartedRun) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val runs = board.started
    val scheme = MaterialTheme.colorScheme
    if (runs.isEmpty()) {
        Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("No run has started yet.", style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant)
        }
        return
    }
    val pager = rememberPagerState(pageCount = { runs.size })
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxSize()) {
        // Which run each column shows, as tappable run numbers.
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            runs.forEachIndexed { page, run ->
                val selected = pager.currentPage == page
                val tint = runStateColor(run.state)
                Box(
                    Modifier
                        .size(48.dp)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { scope.launch { pager.animateScrollToPage(page) } },
                        )
                        .semantics {
                            contentDescription = "Run ${runNumber(run)}, ${agentProductName(run.agent)} on ${run.machineName}, " +
                                runStateLabel(run.state).lowercase()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(if (selected) 32.dp else 26.dp)
                            .background(if (selected) scheme.primary else tint.copy(alpha = 0.16f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            runNumber(run).toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) scheme.onPrimary else tint,
                        )
                    }
                }
            }
        }
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            pageSize = remember { ColumnsPageSize },
            pageSpacing = 12.dp,
            key = { runs[it].key },
        ) { page ->
            AnswerColumn(
                run = runs[page],
                now = now,
                frozenElapsedMs = board.frozenElapsed[runs[page].key],
                winner = board.winnerKey == runs[page].key,
                onOpen = { onOpen(runs[page]) },
                onKeep = onKeep?.let { keep -> { keep(runs[page]) } },
            )
        }
    }
}

/** Full width on phones (the next column peeks in); two columns from [TwoColumnWidth]. */
private val ColumnsPageSize = object : PageSize {
    override fun Density.calculateMainAxisPageSize(availableSpace: Int, pageSpacing: Int): Int {
        val twoColumns = availableSpace >= TwoColumnWidth.roundToPx()
        return if (twoColumns) (availableSpace - pageSpacing) / 2 else availableSpace - 24.dp.roundToPx()
    }
}

@Composable
private fun AnswerColumn(
    run: StartedRun,
    now: Long,
    frozenElapsedMs: Long?,
    winner: Boolean,
    onOpen: () -> Unit,
    onKeep: (() -> Unit)?,
) {
    val repo = LocalAppContainer.current.repository
    val scheme = MaterialTheme.colorScheme
    val machineId = run.entry.machineId
    val sessionId = run.entry.session.id
    // Composed only while the column is on screen: the transcript subscription follows it.
    val transcript by remember(repo, machineId, sessionId) { repo.transcript(machineId, sessionId) }
        .collectAsStateWithLifecycle(initialValue = TranscriptState())
    val answer = remember(transcript.items) { latestAnswer(transcript.items) }
    val facts = runFacts(run, now, frozenElapsedMs)

    Surface(
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainer,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 10.dp)
                    .semantics(mergeDescendants = true) { heading() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AgentAvatar(run.agent, status = if (run.state == RunState.Offline) null else run.entry.session.status, size = 36.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "${runNumber(run)} · ${agentProductName(run.agent)}",
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(
                            "on ${run.machineName}",
                            runSettingsText(run).takeIf { it.isNotBlank() },
                            facts.elapsedMs?.let(::formatDuration),
                            facts.costUsd?.let(::formatCost),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (winner) WinnerTrophy(visible = true, celebrate = false) else RunStatePill(run.state)
            }
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    answer != null -> Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                    ) {
                        MarkdownText(answer.text, color = scheme.onSurface)
                        if (answer.streaming) {
                            Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                LoadingIndicator(Modifier.size(20.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Still writing…", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                            }
                        }
                    }
                    transcript.loading -> Column(
                        Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        LoadingIndicator(Modifier.size(48.dp))
                        Spacer(Modifier.height(8.dp))
                        Text("Loading its answer…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    }
                    else -> NoAnswerYet(run, transcript.error)
                }
            }
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.6f))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onOpen, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Open")
                }
                Spacer(Modifier.weight(1f))
                if (!winner && onKeep != null) {
                    FilledTonalButton(onClick = onKeep, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.EmojiEvents, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Keep this one", maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun NoAnswerYet(run: StartedRun, error: String?) {
    val scheme = MaterialTheme.colorScheme
    val activity = run.entry.session.lastActivity?.let(::plainPreview)?.takeIf { it.isNotBlank() }
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Rounded.HourglassEmpty, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
        Spacer(Modifier.height(10.dp))
        Text(
            when {
                error != null -> "Couldn't load its answer"
                run.state == RunState.Working -> "No answer yet: still working"
                else -> "No answer yet"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        (error ?: activity)?.let {
            Spacer(Modifier.height(4.dp))
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clearAndSetSemantics { contentDescription = it },
            )
        }
    }
}
