package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.AgentRunStatus
import com.homycdev.baton.data.protocol.Orchestration
import com.homycdev.baton.data.protocol.OrchestrationAgent
import com.homycdev.baton.data.protocol.OrchestrationPhase
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.PhaseStatus

/*
 * Scripted multi-agent work for the demo: Claude's Ultracode workflows (phases of sub-agents) and single
 * sub-agents ('task' tools). A script knows which agent runs when and what it is doing, so the engine only asks
 * for the orchestration at each moment it changes. Pure.
 */

/** One sub-agent of a workflow; times are ms after the workflow started. Its activity lines are spread evenly. */
internal data class ScriptedAgent(
    val id: String,
    val label: String,
    val phase: String,
    val startMs: Long,
    val endMs: Long,
    val activities: List<String>,
    val tokens: Long,
    val fails: Boolean = false,
) {
    init {
        require(startMs >= 0 && endMs > startMs) { "agent $id must end after it starts" }
        require(activities.isNotEmpty()) { "agent $id has nothing to do" }
    }

    /** When activity line [n] begins. */
    fun activityStart(n: Int): Long = startMs + (endMs - startMs) * n / activities.size

    fun activityAt(elapsedMs: Long): String {
        val n = ((elapsedMs - startMs) * activities.size / (endMs - startMs)).toInt()
        return activities[n.coerceIn(0, activities.size - 1)]
    }
}

/** A workflow played from a script: [at] is the orchestration at any moment of the run. */
internal class WorkflowScript(
    val name: String,
    val phases: List<String>,
    val agents: List<ScriptedAgent>,
    /** The finished workflow's tool output. */
    val summary: String,
) {
    init {
        require(agents.isNotEmpty()) { "a workflow needs agents" }
        require(agents.all { it.phase in phases }) { "every agent belongs to a phase" }
        require(agents.map { it.id }.toSet().size == agents.size) { "agent ids are unique" }
    }

    val durationMs: Long = agents.maxOf { it.endMs }

    /** Every moment the orchestration visibly changes (an agent starts, moves on or ends), ascending. */
    val changePoints: List<Long> = agents
        .flatMap { a -> listOf(a.startMs, a.endMs) + (1 until a.activities.size).map(a::activityStart) }
        .distinct()
        .sorted()

    /**
     * The orchestration [elapsedMs] into the run. [timeOf] turns a script moment into epoch ms: when it actually
     * happened, so timestamps stay true even when the story pauses.
     */
    fun at(elapsedMs: Long, timeOf: (Long) -> Long): Orchestration {
        val states = agents.map { stateOf(it, elapsedMs, timeOf) }
        val finished = elapsedMs >= durationMs
        return Orchestration(
            name = name,
            status = when {
                !finished -> OrchestrationStatus.Running
                states.any { it.status == AgentRunStatus.Failed } -> OrchestrationStatus.Failed
                else -> OrchestrationStatus.Completed
            },
            phases = phases.map { title -> phaseOf(title, states.filter { it.phase == title }) },
            agents = states,
            agentsDone = states.count { it.status.ended },
            agentsTotal = states.size,
            startedAt = timeOf(0),
            endedAt = if (finished) timeOf(durationMs) else null,
        )
    }

    /** One line for the session while the workflow runs: what the most recently active agent is doing. */
    fun headline(elapsedMs: Long): String {
        val running = agents.filter { elapsedMs >= it.startMs && elapsedMs < it.endMs }
        val latest = running.maxByOrNull { a -> (0 until a.activities.size).map(a::activityStart).last { it <= elapsedMs } }
            ?: return "$name · ${agents.count { elapsedMs >= it.endMs }}/${agents.size} agents done"
        return "${latest.label}: ${latest.activityAt(elapsedMs)}".take(200)
    }

    private fun stateOf(a: ScriptedAgent, elapsedMs: Long, timeOf: (Long) -> Long): OrchestrationAgent = when {
        elapsedMs < a.startMs -> OrchestrationAgent(id = a.id, label = a.label, phase = a.phase, status = AgentRunStatus.Queued)
        elapsedMs < a.endMs -> OrchestrationAgent(
            id = a.id,
            label = a.label,
            phase = a.phase,
            status = AgentRunStatus.Running,
            startedAt = timeOf(a.startMs),
            activity = a.activityAt(elapsedMs).take(ACTIVITY_MAX),
            tokens = a.tokens * (elapsedMs - a.startMs) / (a.endMs - a.startMs),
        )
        else -> OrchestrationAgent(
            id = a.id,
            label = a.label,
            phase = a.phase,
            status = if (a.fails) AgentRunStatus.Failed else AgentRunStatus.Done,
            startedAt = timeOf(a.startMs),
            endedAt = timeOf(a.endMs),
            activity = a.activities.last().take(ACTIVITY_MAX),
            tokens = a.tokens,
        )
    }

    private fun phaseOf(title: String, members: List<OrchestrationAgent>): OrchestrationPhase {
        val done = members.count { it.status.ended }
        return OrchestrationPhase(
            title = title,
            status = when {
                members.isNotEmpty() && done == members.size -> PhaseStatus.Done
                members.any { it.status != AgentRunStatus.Queued } -> PhaseStatus.Running
                else -> PhaseStatus.Pending
            },
            done = done,
            total = members.size,
        )
    }

    companion object {
        /** PROTOCOL: an agent's activity line is at most 120 characters. */
        const val ACTIVITY_MAX = 120
    }
}

/** Ran to an end (finished or failed); skipped agents never ran. */
internal val AgentRunStatus.ended: Boolean get() = this == AgentRunStatus.Done || this == AgentRunStatus.Failed

/** A workflow stopped at [at] (interrupt or stop): what hadn't finished is skipped. */
internal fun Orchestration.cancelled(at: Long): Orchestration {
    if (status != OrchestrationStatus.Running) return this
    val stopped = agents.map { a ->
        when (a.status) {
            AgentRunStatus.Queued -> a.copy(status = AgentRunStatus.Skipped)
            AgentRunStatus.Running -> a.copy(status = AgentRunStatus.Skipped, endedAt = at, activity = "Stopped")
            else -> a
        }
    }
    return copy(status = OrchestrationStatus.Cancelled, agents = stopped, agentsDone = stopped.count { it.status.ended }, endedAt = at)
}

/** One sub-agent ('task' tool): [label] doing [activity]. Without [endedAt] it is still running. */
internal fun subAgentRun(
    description: String,
    label: String,
    activity: String,
    tokens: Long,
    startedAt: Long? = null,
    endedAt: Long? = null,
): Orchestration {
    val done = startedAt == null || endedAt != null
    return Orchestration(
        name = description,
        status = if (done) OrchestrationStatus.Completed else OrchestrationStatus.Running,
        agents = listOf(
            OrchestrationAgent(
                id = "agent-1",
                label = label,
                status = if (done) AgentRunStatus.Done else AgentRunStatus.Running,
                startedAt = startedAt,
                endedAt = endedAt,
                activity = activity.take(WorkflowScript.ACTIVITY_MAX),
                tokens = if (done) tokens else tokens / 3,
            ),
        ),
        agentsDone = if (done) 1 else 0,
        agentsTotal = 1,
        startedAt = startedAt,
        endedAt = endedAt,
    )
}

/** A sub-agent's orchestration re-timed for a live run: started at [startedAt], finished at [endedAt] (null = running). */
internal fun Orchestration.retimed(startedAt: Long, endedAt: Long?): Orchestration {
    val agent = agents.firstOrNull() ?: return copy(startedAt = startedAt, endedAt = endedAt)
    val tokens = agent.tokens ?: 0L
    return subAgentRun(name.orEmpty(), agent.label, agent.activity.orEmpty(), tokens, startedAt, endedAt)
}

/** A workflow the seeded transcript shows mid-run; the demo continues it live. */
internal data class SeededWorkflow(
    val itemId: String,
    val title: String,
    val script: WorkflowScript,
    /** How far into the script the seed is. */
    val elapsedMs: Long,
    /** Epoch ms when the workflow started. */
    val startedAt: Long,
)

internal object DemoWorkflows {
    /** The seeded Ultracode session: storefront's hard-coded styles move to design tokens. */
    val designTokens: WorkflowScript = WorkflowScript(
        name = "Move storefront to design tokens",
        phases = listOf("Inventory", "Migrate", "Verify"),
        agents = listOf(
            ScriptedAgent(
                "inv-colors", "Colors", "Inventory", 0, 38_000,
                listOf("Grep \"#[0-9a-fA-F]{3,6}\" in src", "Read src/styles/legacy.css", "Found 214 hex colors in 61 files"),
                tokens = 21_400,
            ),
            ScriptedAgent(
                "inv-spacing", "Spacing and type", "Inventory", 2_000, 44_000,
                listOf("Grep \"[0-9]+px\" in src/components", "Read src/styles/typography.css", "Mapped 38 spacing values to 9 tokens"),
                tokens = 18_900,
            ),
            ScriptedAgent(
                "mig-checkout", "Checkout pages", "Migrate", 46_000, 112_000,
                listOf("Edit src/checkout/CartSummary.tsx", "Edit src/checkout/PaymentForm.tsx", "Edit src/checkout/OrderStatus.tsx", "Replaced 41 values with tokens"),
                tokens = 33_200,
            ),
            ScriptedAgent(
                "mig-account", "Account pages", "Migrate", 48_000, 126_000,
                listOf("Edit src/account/Profile.tsx", "Edit src/account/Orders.tsx", "Edit src/account/Addresses.tsx", "Replaced 37 values with tokens"),
                tokens = 29_700,
            ),
            ScriptedAgent(
                "mig-shared", "Shared components", "Migrate", 50_000, 140_000,
                listOf("Read src/components/Button.tsx", "Edit src/components/Button.tsx", "Edit src/components/Card.tsx", "Edit src/components/Badge.tsx", "Replaced 136 values with tokens"),
                tokens = 41_800,
            ),
            ScriptedAgent(
                "verify-visual", "Visual check", "Verify", 142_000, 186_000,
                listOf("Run npm run build", "Run npx playwright test --project=visual", "48 of 50 screenshots match; 2 differ by under 1%"),
                tokens = 15_300,
            ),
        ),
        summary = "6 agents finished: 214 colors and 38 spacing values now use 23 tokens in 61 files. Visual check: 48 of 50 screenshots match, 2 differ by under 1% (font anti-aliasing).",
    )

    /** How far into [designTokens] the seeded session is: inventory done, migration just started. */
    const val DESIGN_TOKENS_SEEDED_MS = 52_000L

    /** A small workflow for any Ultracode turn: two agents explore, two change, one checks. */
    fun forTask(goal: String, file: String, testFile: String, testCommand: String, searchTerm: String): WorkflowScript {
        val short = goal.take(60)
        return WorkflowScript(
            name = short,
            phases = listOf("Explore", "Change", "Check"),
            agents = listOf(
                ScriptedAgent("explore-code", "Call sites", "Explore", 0, 14_000, listOf("Grep \"$searchTerm\"", "Read $file", "Found 4 call sites"), tokens = 9_800),
                ScriptedAgent("explore-tests", "Existing tests", "Explore", 1_000, 16_000, listOf("Find test files", "Read $testFile", "Tests cover the happy path only"), tokens = 7_400),
                ScriptedAgent("change-code", "Implementation", "Change", 18_000, 48_000, listOf("Read $file", "Edit $file", "Done: $short"), tokens = 21_300),
                ScriptedAgent("change-tests", "Tests", "Change", 19_000, 44_000, listOf("Edit $testFile", "Added 3 test cases"), tokens = 12_600),
                ScriptedAgent("check-run", "Test run", "Check", 50_000, 72_000, listOf("Run $testCommand", "All tests pass"), tokens = 6_100),
            ),
            summary = "5 agents finished: $short. Tests added in $testFile; $testCommand passes.",
        )
    }
}
