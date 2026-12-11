package com.homycdev.baton.ui.screens.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FrontHand
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Pending
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.homycdev.baton.data.protocol.TodoEntry
import com.homycdev.baton.data.protocol.TodoStatus
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.LocalHaptics
import com.homycdev.baton.ui.components.CodeBlock
import com.homycdev.baton.ui.components.DiffView
import com.homycdev.baton.ui.components.MarkdownText
import com.homycdev.baton.ui.components.formatDuration
import com.homycdev.baton.ui.components.shortPath
import com.homycdev.baton.ui.theme.BatonCode
import com.homycdev.baton.ui.theme.LocalBatonColors

/*
 * Tool calls in the transcript: a compact row (kind icon · title · status · duration) that
 * expands to input / output / diff; todo lists render as a checklist; consecutive read/search
 * calls collapse into one "Explored N files" row.
 */

private const val OUTPUT_LINES = 12
private const val DIFF_LINES = 40

private data class DiffStats(val additions: Int, val deletions: Int)

private fun quickDiffStats(diff: String): DiffStats {
    var add = 0
    var del = 0
    for (line in diff.lineSequence()) {
        when {
            line.startsWith("+++") || line.startsWith("---") -> Unit
            line.startsWith("+") -> add++
            line.startsWith("-") -> del++
        }
    }
    return DiffStats(add, del)
}

private fun touchesSeveralFiles(diff: String): Boolean {
    var gitHeaders = 0
    var newFileHeaders = 0
    for (line in diff.lineSequence()) {
        if (line.startsWith("diff --git ")) gitHeaders++ else if (line.startsWith("+++ ")) newFileHeaders++
        if (gitHeaders > 1 || newFileHeaders > 1) return true
    }
    return false
}

private fun ToolCall.isActive() = status == ToolStatus.Running || status == ToolStatus.Pending

private fun ToolCall.command(): String = input?.trim()?.takeIf { it.isNotEmpty() } ?: title.ifBlank { name }

private fun ToolCall.hasDetails(latestPlan: Boolean): Boolean = when (kind) {
    ToolKind.Todo -> !latestPlan && !todos.isNullOrEmpty()
    ToolKind.Shell -> !output.isNullOrBlank() || command().let { it.length > 90 || it.contains('\n') }
    else -> !input.isNullOrBlank() || !output.isNullOrBlank() || !diff.isNullOrBlank()
}

/**
 * One tool call. [awaitingApproval]: the session has a request waiting for the user, so a pending
 * call is waiting for them (not running). Multi-agent runs (workflow/task with an orchestration)
 * render as an [OrchestrationCard]; [onOpenOrchestration] opens their agents sheet.
 */
@Composable
internal fun ToolCard(
    item: TranscriptItem,
    tool: ToolCall,
    modifier: Modifier = Modifier,
    nested: Boolean = false,
    latestPlan: Boolean = true,
    awaitingApproval: Boolean = false,
    onOpenOrchestration: ((itemId: String) -> Unit)? = null,
) {
    val orchestration = tool.orchestration
    if (orchestration != null && !nested && (tool.kind == ToolKind.Workflow || tool.kind == ToolKind.Task)) {
        OrchestrationCard(
            item = item,
            tool = tool,
            orchestration = orchestration,
            onOpen = { onOpenOrchestration?.invoke(item.id) },
            modifier = modifier,
        )
        return
    }
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val resize = LocalRowResize.current
    val expandable = tool.hasDetails(latestPlan)
    var expanded by rememberSaveable { mutableStateOf(tool.status == ToolStatus.Error && !tool.output.isNullOrBlank()) }
    // A command that fails while you watch opens its output (audit p1).
    var lastStatus by remember { mutableStateOf(tool.status) }
    LaunchedEffect(tool.status) {
        if (tool.status == ToolStatus.Error && lastStatus != ToolStatus.Error && !tool.output.isNullOrBlank() && !expanded) {
            resize?.beforeResize(collapsing = false)
            expanded = true
        }
        lastStatus = tool.status
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (nested) 12.dp else 18.dp),
        color = if (nested) Color.Transparent else scheme.surfaceContainerLow,
        border = if (nested) null else BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column {
            ToolHeader(
                item = item,
                tool = tool,
                expandable = expandable,
                expanded = expanded,
                nested = nested,
                awaitingApproval = awaitingApproval,
                onToggle = {
                    resize?.beforeResize(collapsing = expanded)
                    expanded = !expanded
                    haptics.play(HapticSignature.Tick)
                },
            )
            val todos = tool.todos
            if (tool.kind == ToolKind.Todo && !todos.isNullOrEmpty() && latestPlan) {
                TodoChecklist(todos, Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp))
            }
            AnimatedVisibility(
                visible = expanded && expandable,
                enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                ToolDetails(tool, Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp))
            }
        }
    }
}

@Composable
private fun ToolHeader(
    item: TranscriptItem,
    tool: ToolCall,
    expandable: Boolean,
    expanded: Boolean,
    nested: Boolean,
    awaitingApproval: Boolean,
    onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val clock = LocalToolClock.current
    val pending = tool.status == ToolStatus.Pending
    val running = tool.status == ToolStatus.Running
    val now = rememberNow(running)
    val runStart = if (running || pending) clock.runStart(item.id, pending, item.ts, now) else null
    // No timer while a call waits (it hasn't run yet), none under a second (audit M4, p1).
    val duration: String? = when {
        running && runStart != null -> (now - runStart).takeIf { it >= 1_000 }?.let(::formatDuration)
        !running && !pending && tool.durationMs != null && tool.durationMs >= 1_000 -> formatDuration(tool.durationMs)
        else -> null
    }
    val stats = remember(tool.diff) { tool.diff?.takeIf { it.isNotBlank() }?.let(::quickDiffStats) }
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chevron")

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (expandable) {
                    Modifier.clickable(
                        role = Role.Button,
                        onClickLabel = if (expanded) "Collapse" else "Expand",
                        onClick = onToggle,
                    )
                } else {
                    Modifier
                },
            )
            .heightIn(min = 52.dp)
            .padding(start = if (nested) 6.dp else 10.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        KindBadge(
            icon = toolIcon(tool.kind),
            tint = if (tool.status == ToolStatus.Error) baton.error else scheme.onSecondaryContainer,
            container = if (tool.status == ToolStatus.Error) baton.error.copy(alpha = 0.14f) else scheme.secondaryContainer,
            small = nested,
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            ToolTitle(tool)
            ToolSubtitle(tool, stats, awaitingApproval)
        }
        Spacer(Modifier.width(8.dp))
        if (tool.kind == ToolKind.Shell && tool.exitCode != null && !tool.isActive()) {
            ExitBadge(tool.exitCode)
            Spacer(Modifier.width(6.dp))
        }
        if (duration != null) {
            Text(
                text = duration,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
        }
        ToolStatusGlyph(tool.status, awaitingApproval = awaitingApproval)
        if (expandable) {
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 2.dp).size(20.dp).rotate(chevron),
            )
        }
    }
}

@Composable
private fun KindBadge(icon: ImageVector, tint: Color, container: Color, small: Boolean) {
    Box(
        modifier = Modifier
            .size(if (small) 28.dp else 32.dp)
            .background(container, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(if (small) 16.dp else 18.dp))
    }
}

@Composable
private fun ToolTitle(tool: ToolCall) {
    val scheme = MaterialTheme.colorScheme
    when (tool.kind) {
        ToolKind.Shell -> {
            val command = tool.command()
            Text(
                text = buildAnnotatedString {
                    // No break after the prompt or a leading "./", breaks at spaces: "$ ./" never sits alone on a
                    // line (audit p1; see SessionText.shellTitleBreaks).
                    withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append("$\u00A0") }
                    append(SessionText.shellTitleBreaks(command))
                },
                style = BatonCode.small.copy(lineBreak = LineBreak.Simple),
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = "Command: $command" },
            )
        }
        ToolKind.Edit, ToolKind.Write, ToolKind.Read -> {
            val path = tool.path?.takeIf { it.isNotBlank() } ?: tool.title.ifBlank { tool.name }
            Text(
                text = path.substringAfterLast('/').ifBlank { path },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
        }
        ToolKind.Todo -> {
            val todos = tool.todos.orEmpty()
            val done = todos.count { it.status == TodoStatus.Completed }
            Text(
                text = if (todos.isEmpty()) "Updated plan" else "Plan · $done/${todos.size} done",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
        else -> Text(
            text = tool.title.ifBlank { tool.name.ifBlank { toolKindLabel(tool.kind) } },
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ToolSubtitle(tool: ToolCall, stats: DiffStats?, awaitingApproval: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val style = MaterialTheme.typography.labelMedium
    when {
        tool.status == ToolStatus.Denied -> Text("Denied", style = style, color = scheme.onSurfaceVariant)
        tool.status == ToolStatus.Pending && awaitingApproval -> Text("Waiting for your approval", style = style, color = baton.waiting)
        tool.status == ToolStatus.Pending -> Text("Not started yet", style = style, color = scheme.onSurfaceVariant)
        tool.kind == ToolKind.Shell && tool.isActive() -> {
            val last = remember(tool.output) {
                tool.output?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim()?.take(200)
            }
            if (last != null) {
                Text(
                    text = last,
                    style = BatonCode.tiny,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        tool.kind == ToolKind.Edit || tool.kind == ToolKind.Write || tool.kind == ToolKind.Read -> {
            val path = tool.path?.takeIf { it.isNotBlank() }
            val dir = path?.substringBeforeLast('/', missingDelimiterValue = "")?.takeIf { it.isNotBlank() }?.let(::shortPath)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = dir ?: toolKindLabel(tool.kind),
                    style = style,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (stats != null && (stats.additions > 0 || stats.deletions > 0)) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "+${stats.additions}",
                        style = style.copy(fontFeatureSettings = "tnum"),
                        color = baton.diffAddFg,
                        modifier = Modifier.semantics { contentDescription = "${stats.additions} added" },
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "−${stats.deletions}",
                        style = style.copy(fontFeatureSettings = "tnum"),
                        color = baton.diffDelFg,
                        modifier = Modifier.semantics { contentDescription = "${stats.deletions} removed" },
                    )
                }
            }
        }
        tool.kind == ToolKind.Mcp -> {
            // "mcp__github__list_pull_requests" → "github" (audit p1); only when the title doesn't say it already.
            val server = mcpServer(tool.name)
            if (server != null && !tool.title.contains(server, ignoreCase = true)) {
                Text("MCP · $server", style = style, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else if (server == null && tool.title.isNotBlank() && tool.name.isNotBlank() && tool.name != tool.title) {
                Text(tool.name, style = style, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        tool.kind == ToolKind.Task -> Text("Subagent", style = style, color = scheme.onSurfaceVariant)
        else -> Unit
    }
}

@Composable
private fun ExitBadge(code: Int) {
    val baton = LocalBatonColors.current
    val color = if (code == 0) baton.idle else baton.error
    Text(
        text = "exit $code",
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .semantics { contentDescription = "Exit code $code" },
    )
}

/** Status glyph of a tool call; a pending call waits (a hand while an approval is open), it doesn't spin (audit M4). */
@Composable
internal fun ToolStatusGlyph(status: ToolStatus, modifier: Modifier = Modifier, awaitingApproval: Boolean = false) {
    val baton = LocalBatonColors.current
    when (status) {
        ToolStatus.Pending -> if (awaitingApproval) {
            Icon(Icons.Rounded.FrontHand, contentDescription = "Waiting for your approval", tint = baton.waiting, modifier = modifier.size(20.dp))
        } else {
            Icon(Icons.Rounded.HourglassTop, contentDescription = "Not started yet", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.size(20.dp))
        }
        ToolStatus.Running -> BusyGlyph(modifier = modifier.size(24.dp), label = "Running")
        ToolStatus.Ok -> Icon(Icons.Rounded.CheckCircle, contentDescription = "Succeeded", tint = baton.idle, modifier = modifier.size(20.dp))
        ToolStatus.Error -> Icon(Icons.Rounded.Cancel, contentDescription = "Failed", tint = baton.error, modifier = modifier.size(20.dp))
        ToolStatus.Denied -> Icon(Icons.Rounded.Block, contentDescription = "Denied", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.size(20.dp))
    }
}

@Composable
private fun ToolDetails(tool: ToolCall, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val input = tool.input?.takeIf { it.isNotBlank() }
        val output = tool.output?.takeIf { it.isNotBlank() }
        val diff = tool.diff?.takeIf { it.isNotBlank() }
        when (tool.kind) {
            ToolKind.Shell -> {
                val command = tool.command()
                if (command.length > 90 || command.contains('\n')) {
                    CodeBlock(code = command, showTail = false, language = "bash", label = "Command", maxLines = OUTPUT_LINES, textStyle = BatonCode.small)
                }
                if (output != null) {
                    CodeBlock(
                        code = output,
                        showTail = true,
                        label = if (tool.exitCode != null && !tool.isActive()) "Output · exit ${tool.exitCode}" else "Output",
                        maxLines = OUTPUT_LINES,
                        textStyle = BatonCode.small,
                    )
                }
            }
            ToolKind.Edit, ToolKind.Write -> {
                when {
                    diff != null -> {
                        // The card header already names the file; keep headers when a patch spans several.
                        val multiFile = remember(diff) { touchesSeveralFiles(diff) }
                        DiffView(diff = diff, lineNumbers = true, maxLines = DIFF_LINES, showFileHeaders = multiFile)
                    }
                    input != null -> CodeBlock(
                        code = input,
                        showTail = false,
                        language = languageForPath(tool.path),
                        label = tool.path?.substringAfterLast('/') ?: "Content",
                        maxLines = 16,
                        textStyle = BatonCode.small,
                    )
                }
                if (output != null && (tool.status == ToolStatus.Error || diff == null && input == null)) {
                    CodeBlock(code = output, showTail = false, label = "Result", maxLines = OUTPUT_LINES, textStyle = BatonCode.small)
                }
            }
            ToolKind.Read -> {
                if (output != null) {
                    CodeBlock(
                        code = output,
                        showTail = false,
                        language = languageForPath(tool.path),
                        label = tool.path?.substringAfterLast('/') ?: "Content",
                        maxLines = OUTPUT_LINES,
                        textStyle = BatonCode.small,
                    )
                } else if (input != null) {
                    ToolInput(input)
                }
            }
            ToolKind.Todo -> TodoChecklist(tool.todos.orEmpty(), Modifier.padding(horizontal = 2.dp))
            ToolKind.Plan, ToolKind.Task -> {
                if (input != null) {
                    val pretty = remember(input) { prettyJsonOrNull(input) }
                    if (pretty != null) {
                        CodeBlock(code = pretty, showTail = false, language = "json", label = "Input", maxLines = 10, textStyle = BatonCode.small)
                    } else {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                            MarkdownText(text = input, color = scheme.onSurfaceVariant)
                        }
                    }
                }
                if (output != null) {
                    Surface(shape = RoundedCornerShape(12.dp), color = scheme.surfaceContainer) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                            MarkdownText(text = output, modifier = Modifier.padding(12.dp))
                        }
                    }
                }
            }
            else -> {
                if (input != null) ToolInput(input)
                if (output != null) {
                    val pretty = remember(output) { prettyJsonOrNull(output) }
                    CodeBlock(
                        code = pretty ?: output,
                        showTail = false,
                        language = if (pretty != null) "json" else null,
                        label = if (tool.status == ToolStatus.Error) "Error" else "Result",
                        maxLines = OUTPUT_LINES,
                        textStyle = BatonCode.small,
                    )
                }
                if (diff != null) DiffView(diff = diff, lineNumbers = true, maxLines = DIFF_LINES)
            }
        }
    }
}

@Composable
private fun ToolInput(input: String) {
    val pretty = remember(input) { prettyJsonOrNull(input) }
    CodeBlock(
        code = pretty ?: input,
        showTail = false,
        language = if (pretty != null) "json" else null,
        label = "Input",
        maxLines = 10,
        textStyle = BatonCode.small,
    )
}

@Composable
internal fun TodoChecklist(todos: List<TodoEntry>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        todos.forEach { todo ->
            val state = when (todo.status) {
                TodoStatus.Completed -> "Done"
                TodoStatus.InProgress -> "In progress"
                TodoStatus.Pending -> "To do"
            }
            Row(
                modifier = Modifier.semantics(mergeDescendants = true) { stateDescription = state },
                verticalAlignment = Alignment.Top,
            ) {
                Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                    when (todo.status) {
                        TodoStatus.Completed -> Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = baton.idle, modifier = Modifier.size(20.dp))
                        TodoStatus.InProgress -> Icon(Icons.Rounded.Pending, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(20.dp))
                        TodoStatus.Pending -> Icon(Icons.Rounded.RadioButtonUnchecked, contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    text = todo.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = when (todo.status) {
                        TodoStatus.Completed -> scheme.onSurfaceVariant
                        TodoStatus.InProgress -> scheme.onSurface
                        TodoStatus.Pending -> scheme.onSurface
                    },
                    fontWeight = if (todo.status == TodoStatus.InProgress) FontWeight.SemiBold else null,
                    textDecoration = if (todo.status == TodoStatus.Completed) TextDecoration.LineThrough else null,
                    modifier = Modifier.padding(top = 1.dp),
                )
            }
        }
    }
}

@Composable
internal fun ExploreGroup(row: TranscriptRow.Explore, modifier: Modifier = Modifier, awaitingApproval: Boolean = false) {
    val haptics = LocalHaptics.current
    val scheme = MaterialTheme.colorScheme
    val baton = LocalBatonColors.current
    val resize = LocalRowResize.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "chevron")
    val running = row.running
    val failed = row.failed
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = scheme.surfaceContainerLow,
        border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Show files") {
                        resize?.beforeResize(collapsing = expanded)
                        expanded = !expanded
                        haptics.play(HapticSignature.Tick)
                    }
                    .heightIn(min = 52.dp)
                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KindBadge(Icons.Rounded.TravelExplore, scheme.onSecondaryContainer, scheme.secondaryContainer, small = false)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = TranscriptRows.exploreLabel(row.files, row.searches),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val latest = row.items.lastOrNull()?.tool
                    val latestLabel = latest?.let { t ->
                        (t.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: t.title).takeIf { it.isNotBlank() }
                    }
                    if (!expanded && latestLabel != null) {
                        Text(
                            text = latestLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                when {
                    row.items.any { it.tool?.status == ToolStatus.Running } -> ToolStatusGlyph(ToolStatus.Running)
                    running -> ToolStatusGlyph(ToolStatus.Pending, awaitingApproval = awaitingApproval)
                    failed > 0 -> {
                        Text("$failed failed", style = MaterialTheme.typography.labelSmall, color = baton.error)
                        Spacer(Modifier.width(4.dp))
                        ToolStatusGlyph(ToolStatus.Error)
                    }
                    else -> ToolStatusGlyph(ToolStatus.Ok)
                }
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 2.dp).size(20.dp).rotate(chevron),
                )
            }
            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                exit = shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) + fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
            ) {
                Column(Modifier.padding(start = 8.dp, end = 4.dp, bottom = 6.dp)) {
                    row.items.forEach { item ->
                        val tool = item.tool
                        if (tool != null) ToolCard(item = item, tool = tool, nested = true, awaitingApproval = awaitingApproval)
                    }
                }
            }
        }
    }
}

/** "mcp__github__list_pull_requests" → "github"; null when [name] isn't an MCP tool name. */
internal fun mcpServer(name: String): String? {
    if (!name.startsWith("mcp__")) return null
    return name.removePrefix("mcp__").substringBefore("__").takeIf { it.isNotBlank() }
}
