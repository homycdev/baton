package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.ApprovalQuestion
import com.homycdev.baton.data.protocol.ApprovalSource
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Orchestration
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.TodoEntry
import com.homycdev.baton.data.protocol.TodoStatus
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus

/*
 * The vocabulary of the demo's stories: a turn is a list of beats the engine plays back with
 * human-feeling timing (streamed words, tool calls that take a moment, approvals that wait).
 */

/** How the user (or the computer) answered an approval. */
internal data class Answer(
    val decision: String,
    val message: String? = null,
    val answers: Map<String, String>? = null,
    /** phone | local | timeout | cancelled */
    val by: String = "phone",
) {
    val allowed: Boolean get() = decision == Decision.ALLOW || decision == Decision.ALLOW_ALWAYS
    val always: Boolean get() = decision == Decision.ALLOW_ALWAYS
}

/** Everything needed to create an [com.homycdev.baton.data.protocol.Approval] when the beat plays. */
internal data class AskSpec(
    val kind: ApprovalKind,
    val title: String,
    val summary: String,
    val detail: String? = null,
    val diff: String? = null,
    val reason: String? = null,
    val risk: Risk = Risk.Medium,
    val questions: List<ApprovalQuestion>? = null,
    val decisions: List<String> = listOf(Decision.ALLOW, Decision.DENY),
    val alwaysLabel: String? = null,
    val source: ApprovalSource = ApprovalSource.Managed,
    /** Shown on the session while it waits ("approval to edit src/app.ts"). */
    val waitingFor: String,
)

/** What happens to the rest of a turn after an approval is answered. */
internal sealed interface Branch {
    /** Carry on with the turn as written. */
    data object Continue : Branch

    /** Play these first, then the rest of the turn. */
    data class Insert(val beats: List<Beat>) : Branch

    /** Play these instead of the rest of the turn. */
    data class Replace(val beats: List<Beat>) : Branch
}

internal sealed interface Beat {
    /** A reasoning summary ("Thought for 4 s"). */
    data class Think(val text: String, val ms: Long = 1_600) : Beat

    /** Assistant markdown, streamed a few words at a time. */
    data class Say(val text: String) : Beat

    /** A tool call: shows up running, streams its output, then settles. */
    data class Use(val tool: ToolCall, val ms: Long = 1_200) : Beat

    /**
     * A tool call that may need approval, decided when it plays (the session's mode can change
     * mid-turn). If denied, [onDeny] replaces the rest of the turn.
     */
    data class Gate(
        val tool: ToolCall,
        val risk: Risk,
        val reason: String? = null,
        val ms: Long = 1_200,
        val onDeny: List<Beat>,
    ) : Beat

    /**
     * Asks the user. [tool] (if any) is shown as pending and runs on allow / is marked denied;
     * [next] decides how the turn goes on.
     */
    data class Ask(
        val spec: AskSpec,
        val tool: ToolCall? = null,
        val toolMs: Long = 1_200,
        /** Hook approvals (terminal sessions) get answered at the computer if the phone doesn't. */
        val localAfterMs: Long? = null,
        val next: (Answer) -> Branch,
    ) : Beat

    /** The next message the user sends is handled by [handler] (null = the usual replies). */
    data class Expect(val handler: (String) -> List<Beat>?) : Beat

    /** Plan/todo update; also drives the session's progress ("3/7"). */
    data class Todos(val todos: List<TodoEntry>) : Beat

    /** A system line in the transcript. */
    data class Note(val text: String) : Beat

    /** A quiet moment. */
    data class Pause(val ms: Long) : Beat

    /** The turn fails with this error. */
    data class Fail(val text: String) : Beat

    /** The user typed this at the computer (observed sessions). */
    data class UserAtComputer(val text: String) : Beat

    /** Switches the session's mode with a system line. */
    data class Mode(val mode: String, val note: String) : Beat

    /**
     * A multi-agent workflow (Claude's Ultracode): a 'workflow' tool item whose orchestration plays [script] live.
     * [itemId], [fromMs] and [startedAt] continue a workflow the seeded transcript already shows.
     */
    data class Orchestrate(
        val script: WorkflowScript,
        val title: String,
        val itemId: String? = null,
        val fromMs: Long = 0,
        val startedAt: Long? = null,
    ) : Beat
}

/** Small builders that produce realistic tool calls for either agent. */
internal class Tools(private val agent: Agent) {
    private val claude get() = agent == Agent.Claude

    fun shell(command: String, output: String, exit: Int = 0, title: String = command): ToolCall = ToolCall(
        name = if (claude) "Bash" else "commandExecution",
        kind = ToolKind.Shell,
        title = title,
        status = if (exit == 0) ToolStatus.Ok else ToolStatus.Error,
        input = command,
        output = output,
        exitCode = exit,
    )

    fun edit(path: String, diff: String): ToolCall = ToolCall(
        name = if (claude) "Edit" else "fileChange",
        kind = ToolKind.Edit,
        title = "Edit $path",
        status = ToolStatus.Ok,
        diff = normalizeDiff(diff),
        path = path,
    )

    fun write(path: String, content: String): ToolCall = ToolCall(
        name = if (claude) "Write" else "fileChange",
        kind = ToolKind.Write,
        title = "Write $path",
        status = ToolStatus.Ok,
        input = content,
        diff = newFileDiff(path, content),
        path = path,
    )

    fun read(path: String, excerpt: String): ToolCall =
        if (claude) {
            ToolCall(name = "Read", kind = ToolKind.Read, title = "Read $path", status = ToolStatus.Ok, input = path, output = excerpt, path = path)
        } else {
            // Codex reads files through the shell.
            shell("sed -n '1,80p' $path", excerpt)
        }

    fun search(pattern: String, output: String, scope: String = "."): ToolCall =
        if (claude) {
            ToolCall(name = "Grep", kind = ToolKind.Search, title = "Search \"$pattern\"", status = ToolStatus.Ok, input = "pattern: $pattern\npath: $scope", output = output)
        } else {
            shell("rg -n \"$pattern\" $scope", output)
        }

    fun web(title: String, input: String, output: String, fetch: Boolean = true): ToolCall = ToolCall(
        name = if (claude) (if (fetch) "WebFetch" else "WebSearch") else "webSearch",
        kind = ToolKind.Web,
        title = title,
        status = ToolStatus.Ok,
        input = input,
        output = output,
    )

    /** A sub-agent; [orchestration] is its live card (see [subAgentRun]). Titled like the bridge does: "Agent: …". */
    fun task(description: String, prompt: String, output: String, orchestration: Orchestration? = null): ToolCall = ToolCall(
        name = "Task",
        kind = ToolKind.Task,
        title = "Agent: $description",
        status = ToolStatus.Ok,
        input = prompt,
        output = output,
        orchestration = orchestration,
    )

    /** An Ultracode workflow (Claude). */
    fun workflow(title: String, orchestration: Orchestration, status: ToolStatus, output: String? = null): ToolCall = ToolCall(
        name = "Workflow",
        kind = ToolKind.Workflow,
        title = title,
        status = status,
        output = output,
        orchestration = orchestration,
    )

    fun mcp(name: String, title: String, input: String, output: String): ToolCall = ToolCall(
        name = if (claude) name else "mcpToolCall",
        kind = ToolKind.Mcp,
        title = title,
        status = ToolStatus.Ok,
        input = input,
        output = output,
    )

    fun plan(title: String, markdown: String): ToolCall = ToolCall(
        name = "ExitPlanMode",
        kind = ToolKind.Plan,
        title = title,
        status = ToolStatus.Ok,
        input = markdown,
    )

    fun todos(entries: List<TodoEntry>): ToolCall = ToolCall(
        name = if (claude) "TodoWrite" else "updatePlan",
        kind = ToolKind.Todo,
        title = "Update plan",
        status = ToolStatus.Ok,
        todos = entries,
    )
}

/** A checklist with [done] steps completed and the next one in progress. */
internal fun checklist(steps: List<String>, done: Int): List<TodoEntry> = steps.mapIndexed { i, text ->
    TodoEntry(
        text = text,
        status = when {
            i < done -> TodoStatus.Completed
            i == done -> TodoStatus.InProgress
            else -> TodoStatus.Pending
        },
    )
}

/** Blank lines inside a hunk are unchanged blank lines: a single space in unified diff syntax. */
internal fun normalizeDiff(diff: String): String =
    diff.trimEnd('\n').lines().joinToString("\n") { if (it.isEmpty()) " " else it }

internal fun newFileDiff(path: String, content: String): String {
    val lines = content.trimEnd('\n').lines()
    return buildString {
        append("--- /dev/null\n")
        append("+++ b/").append(path).append('\n')
        append("@@ -0,0 +1,").append(lines.size).append(" @@\n")
        lines.forEach { append('+').append(it).append('\n') }
    }.trimEnd('\n')
}

/** Turns a shell/tool call into the approval that guards it. */
internal fun askFor(tool: ToolCall, agent: Agent, project: String, risk: Risk, reason: String?): AskSpec {
    val always = risk != Risk.High
    val decisions = if (always) listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY) else listOf(Decision.ALLOW, Decision.DENY)
    return when (tool.kind) {
        ToolKind.Edit, ToolKind.Write -> AskSpec(
            kind = ApprovalKind.Edit,
            title = if (tool.kind == ToolKind.Write) "Create file" else "Edit file",
            summary = tool.path.orEmpty(),
            diff = tool.diff,
            reason = reason,
            risk = risk,
            decisions = decisions,
            alwaysLabel = if (!always) null else if (agent == Agent.Claude) "Allow all edits in $project this session" else "Allow file changes for the rest of this session",
            waitingFor = "approval to edit ${tool.path?.substringAfterLast('/') ?: "a file"}",
        )
        else -> {
            val command = tool.input ?: tool.title
            AskSpec(
                kind = ApprovalKind.Command,
                title = "Run command",
                summary = command,
                detail = command,
                reason = reason,
                risk = risk,
                decisions = decisions,
                alwaysLabel = if (!always) null else if (agent == Agent.Claude) "Always allow Bash(${commandPrefix(command)}:*) in $project" else "Allow this command for the rest of this session",
                waitingFor = "approval to run ${command.substringBefore(' ')}",
            )
        }
    }
}

/** "npm test -- auth" → "npm test"; used for "always allow" rules. */
internal fun commandPrefix(command: String): String =
    command.trim().split(Regex("\\s+")).take(2).joinToString(" ")
