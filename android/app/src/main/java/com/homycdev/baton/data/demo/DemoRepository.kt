package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.ApprovalSource
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.FsListResult
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.NoticeLevel
import com.homycdev.baton.data.protocol.OrchestrationStatus
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionProgress
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.protocol.TodoStatus
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolKind
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.protocol.Usage
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.repo.FanOutResult
import com.homycdev.baton.data.repo.FanOutTarget
import com.homycdev.baton.data.repo.InboxEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineNames
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.data.repo.TranscriptState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.homycdev.baton.data.repo.runFanOut

/** Realistic, animated sample machines/sessions/approvals for first-run demo mode and screenshots. */
fun demoRepository(scope: CoroutineScope): BatonRepository = DemoRepository(scope)

/**
 * A complete fake [BatonRepository]: three computers, sessions in every state, live streaming,
 * approvals of every kind, an Ultracode workflow, fan-out groups with worktrees, and believable
 * reactions to everything the app can do.
 *
 * All state lives on one single-threaded dispatcher. The simulation is seeded (same story every
 * time), unhurried, pauses while [setActive] is false and stops when [parentScope] is cancelled.
 *
 * @param timeScale speeds the story up (tests); 1.0 is real time.
 * @param autoplay plays the stories; false freezes the world as seeded (tests).
 */
internal class DemoRepository(
    parentScope: CoroutineScope,
    seed: Long = DEFAULT_SEED,
    private val timeScale: Double = 1.0,
    autoplay: Boolean = true,
) : BatonRepository {

    private val dispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]) + dispatcher +
            CoroutineName("BatonDemo") +
            CoroutineExceptionHandler { _, e -> log.log(Level.WARNING, "Demo simulation step failed", e) },
    )
    private val ids = IdSource(seed * 7_919 + 13)
    private val rng = Random(seed)
    private val stories = DemoStories(Random(seed + 101))
    private val active = MutableStateFlow(true)

    private val _machines = MutableStateFlow<List<MachineState>>(emptyList())
    private val _sessions = MutableStateFlow<List<SessionEntry>>(emptyList())
    private val _approvals = MutableStateFlow<List<ApprovalEntry>>(emptyList())
    private val _inbox = MutableStateFlow<List<InboxEntry>>(emptyList())
    private val _events = MutableSharedFlow<RepoEvent>(extraBufferCapacity = 128)

    override val machines: StateFlow<List<MachineState>> = _machines.asStateFlow()
    override val sessions: StateFlow<List<SessionEntry>> = _sessions.asStateFlow()
    override val approvals: StateFlow<List<ApprovalEntry>> = _approvals.asStateFlow()
    override val inbox: StateFlow<List<InboxEntry>> = _inbox.asStateFlow()
    override val events: SharedFlow<RepoEvent> = _events.asSharedFlow()

    /** Dispatcher-confined after construction. */
    private val sims = LinkedHashMap<String, Sim>()
    private val pending = LinkedHashMap<String, PendingAsk>()

    /** Touched from collectors on any thread. */
    private val transcripts = ConcurrentHashMap<String, MutableStateFlow<TranscriptState>>()
    private val watchers = ConcurrentHashMap<String, AtomicInteger>()

    private var spawnedTerminalSession = false

    private class Sim(
        val machineId: String,
        var session: Session,
        val items: MutableList<TranscriptItem>,
        var older: List<TranscriptItem>,
        var unread: Boolean,
        val slot: Slot?,
        val rng: Random,
        val prefix: String,
    ) {
        val key: String get() = "${machineId}/${session.id}"
        var turn: Job? = null
        var queue: ArrayDeque<Beat>? = null
        val pendingMessages = ArrayDeque<String>()
        var followUp: ((String) -> List<Beat>?)? = null
        val alwaysAllowed = mutableSetOf<String>()
        var autoEdits = false
        var loaded = false
        var loadingMore = false
        var lastTick = 0L
        var seq = 0
        var turnNo = 0
        var ambientRuns = 0

        /** A workflow the seeded transcript shows mid-run. */
        var seededWorkflow: SeededWorkflow? = null
    }

    private class PendingAsk(
        val machineId: String,
        val approval: Approval,
        val deferred: CompletableDeferred<Answer> = CompletableDeferred(),
    ) {
        val key: String get() = "${machineId}/${approval.id}"
    }

    init {
        val world = DemoWorld(now(), seed)
        _machines.value = world.machines
        val seededPending = mutableListOf<Resume>()
        world.sessions.forEachIndexed { index, seedSession ->
            val sim = Sim(
                machineId = seedSession.machineId,
                session = seedSession.session,
                items = seedSession.items.toMutableList(),
                older = seedSession.older,
                unread = seedSession.unread,
                slot = seedSession.slot,
                rng = Random(seed * 31 + index),
                prefix = seedSession.slot.name.lowercase().take(3) + "L",
            )
            sim.seededWorkflow = seedSession.workflow
            sims[sim.key] = sim
            seedSession.pending?.let { spec ->
                val approval = approvalFrom(sim, spec, seedSession.pendingCreatedAt)
                val ask = PendingAsk(sim.machineId, approval)
                pending[ask.key] = ask
                seededPending += Resume(sim, ask, seedSession.pendingToolItemId, seedSession.pendingTool, stories.afterPending(seedSession.slot, sim.session))
            }
            when (seedSession.slot) {
                Slot.Checkout -> sim.followUp = stories.checkoutFollowUp(sim.session)
                Slot.Release -> sim.followUp = stories.releaseFollowUp(sim.session)
                else -> Unit
            }
        }
        _inbox.value = world.inbox.map { InboxEntry(it.machineId, machineName(it.machineId), it.notice, it.read) }
        publishSessions()
        publishApprovals()
        if (autoplay) {
            scope.launch { play(seededPending) }
        }
    }

    // =========================================================================== BatonRepository

    override fun session(machineId: String, sessionId: String): Flow<SessionEntry?> =
        _sessions.map { list -> list.firstOrNull { it.machineId == machineId && it.session.id == sessionId } }.distinctUntilChanged()

    override fun transcript(machineId: String, sessionId: String): Flow<TranscriptState> = flow {
        val key = "$machineId/$sessionId"
        val state = transcripts.computeIfAbsent(key) { MutableStateFlow(TranscriptState()) }
        val count = watchers.computeIfAbsent(key) { AtomicInteger() }
        count.incrementAndGet()
        try {
            scope.launch { load(key) }
            emitAll(state)
        } finally {
            count.decrementAndGet()
        }
    }

    override suspend fun loadOlder(machineId: String, sessionId: String) = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext
        if (sim.older.isEmpty() || sim.loadingMore) return@withContext
        sim.loadingMore = true
        publishTranscript(sim)
        latency(650)
        sim.items.addAll(0, sim.older)
        sim.older = emptyList()
        sim.loadingMore = false
        publishTranscript(sim)
    }

    override suspend fun send(machineId: String, sessionId: String, text: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        val message = text.trim()
        if (message.isEmpty()) return@withContext fail(ErrorCodes.BAD_REQUEST, "Nothing to send.")
        val s = sim.session
        when {
            s.control == Control.Observed && s.capabilities.nudge -> {
                latency(220)
                // Delivered through the agent's cross-session inbox: a user message labelled as coming from Baton.
                addItem(sim, ItemKind.User, text = message, via = MessageVia.Nudge, from = NUDGE_SENDER)
                when {
                    s.status == SessionStatus.Running -> sim.queue?.addFirst(
                        Beat.Say("Got your note from Baton (\"${message.take(80)}\"). I'll take it into account."),
                    )
                    sim.turn == null && (s.status == SessionStatus.Idle || s.status == SessionStatus.Error) ->
                        launchTurn(sim, stories.nudgeReply(message))
                }
                Result.success(Unit)
            }
            s.control == Control.Observed -> fail(
                ErrorCodes.NOT_CONTROLLABLE,
                "This session is open in Claude Desktop. Reply there, or resume it from Baton after it ends.",
            )
            s.control == Control.History || s.status == SessionStatus.Ended || !s.capabilities.send ->
                fail(ErrorCodes.NOT_CONTROLLABLE, "Resume this session to send messages.")
            else -> {
                latency(180)
                val busy = s.status == SessionStatus.Running || s.status == SessionStatus.Waiting
                addItem(sim, ItemKind.User, text = message, via = if (busy) MessageVia.Queued else null)
                sim.session = sim.session.copy(updatedAt = now())
                if (busy) {
                    sim.pendingMessages.addLast(message)
                    publishSessions()
                } else {
                    startReply(sim, message)
                }
                Result.success(Unit)
            }
        }
    }

    override suspend fun interrupt(machineId: String, sessionId: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.interrupt) return@withContext notControllable(sim)
        latency(160)
        if (sim.session.status != SessionStatus.Running && sim.session.status != SessionStatus.Waiting) {
            return@withContext Result.success(Unit)
        }
        haltTurn(sim, "Interrupted from Baton")
        setStatus(sim, SessionStatus.Idle)
        sim.pendingMessages.removeFirstOrNull()?.let { startReply(sim, it) }
        Result.success(Unit)
    }

    override suspend fun startSession(machineId: String, params: StartParams): Result<Session> = withContext(dispatcher) {
        val machine = machineState(machineId) ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        val prompt = params.prompt.trim()
        if (prompt.isEmpty()) return@withContext fail(ErrorCodes.BAD_REQUEST, "Write what you'd like the agent to do.")
        val info = machine.info?.agents?.get(params.agent)
        if (info?.available != true) {
            return@withContext fail(ErrorCodes.AGENT_UNAVAILABLE, "${params.agent.displayName} isn't installed on ${machine.displayName}.")
        }
        val effort = params.effort?.trim()?.takeIf { it.isNotEmpty() }
        if (effort != null && effort !in info.efforts.orEmpty()) {
            return@withContext fail(ErrorCodes.BAD_REQUEST, "${params.agent.displayName} has no \"$effort\" effort.")
        }
        val folder = params.cwd.trimEnd('/').ifEmpty { homeOf(machineId) }
        val group = params.group?.let { g -> g.copy(index = g.index.coerceAtLeast(0), size = g.size.coerceAtLeast(g.index + 1)) }
        // PROTOCOL §6: a run of its own in a new git worktree, or bad_request outside a git repository.
        val worktree = if (params.isolate == "worktree") {
            val root = demoRepoRoot(machineId, folder)
                ?: return@withContext fail(ErrorCodes.BAD_REQUEST, "$folder is not a git repository.")
            demoWorktree(machineId, root, group?.id ?: ids.uuid(), group?.index ?: 0)
        } else {
            null
        }
        latency(if (worktree != null) 1_100 else 700)
        val native = if (params.agent == Agent.Claude) ids.uuid() else ids.thread()
        val cwd = if (worktree != null) worktree.path + folder.removePrefix(worktree.repoPath) else folder
        val project = (worktree?.repoPath ?: cwd).substringAfterLast('/')
        val now = now()
        val session = Session(
            id = "${params.agent.wire}:$native",
            agent = params.agent,
            nativeId = native,
            title = titleFrom(prompt),
            cwd = cwd,
            projectName = project,
            gitBranch = worktree?.branch ?: branchFor(machineId, cwd),
            status = SessionStatus.Running,
            control = Control.Managed,
            origin = Origin.Baton,
            model = params.model ?: DemoAgents.defaultModel(params.agent),
            mode = params.mode ?: DemoAgents.defaultMode(params.agent),
            createdAt = now,
            updatedAt = now,
            turnStartedAt = now,
            lastActivity = prompt.take(200),
            usage = Usage(inputTokens = 0, outputTokens = 0, costUsd = if (params.agent == Agent.Claude) 0.0 else null, contextPercent = 1.0),
            capabilities = managedCaps(params.agent, worktree = worktree != null),
            resumeCommand = resumeCommand(params.agent, native),
            effort = effort ?: info.defaultEffort ?: DemoAgents.defaultEffort(params.agent),
            ultracode = if (params.ultracode == true && info.ultracode) true else null,
            group = group,
            worktree = worktree,
        )
        val sim = Sim(
            machineId = machineId,
            session = session,
            items = mutableListOf(),
            older = emptyList(),
            unread = false,
            slot = null,
            rng = Random(rng.nextLong()),
            prefix = native.take(4) + "L",
        )
        sims[sim.key] = sim
        sim.loaded = transcripts.containsKey(sim.key)
        addItem(sim, ItemKind.User, text = prompt)
        publishSessions()
        emit(RepoEvent.SessionStatusChanged(entry(sim), previous = null))
        addNotice(
            machineId,
            Notice(
                id = ids.next("n"), kind = NoticeKind.SessionStarted, level = NoticeLevel.Info,
                title = "${params.agent.displayName} started · $project", body = session.title,
                sessionId = session.id, ts = now,
            ),
            read = true,
            announce = false,
        )
        if (params.agent == Agent.Claude && !demoTrusted(worktree?.repoPath ?: cwd)) {
            // As the bridge does for a Claude session in a folder Claude Code doesn't trust.
            addNotice(
                machineId,
                Notice(
                    id = ids.next("n"), kind = NoticeKind.Info, level = NoticeLevel.Warning,
                    title = "Folder settings not loaded · $project", body = UNTRUSTED_FOLDER_BODY,
                    sessionId = session.id, ts = now,
                ),
            )
        }
        val opening = if (group != null) {
            stories.fanOutRun(session, prompt, fanOutOutcome(group.index, group.size))
        } else {
            stories.opening(session, prompt)
        }
        launchTurn(sim, opening, alreadyRunning = true)
        Result.success(session)
    }

    override suspend fun takeover(machineId: String, sessionId: String): Result<Session> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        val s = sim.session
        when {
            s.control == Control.Managed -> Result.success(s)
            !s.capabilities.takeover -> fail(
                ErrorCodes.NOT_CONTROLLABLE,
                "This session is open in Claude Desktop. Continue it there, or resume it from Baton once it ends.",
            )
            s.control == Control.Observed -> {
                latency(900)
                // The terminal keeps running its own copy, so taking over forks the conversation.
                val native = if (s.agent == Agent.Claude) ids.uuid() else ids.thread()
                val now = now()
                val fork = s.copy(
                    id = "${s.agent.wire}:$native",
                    nativeId = native,
                    status = SessionStatus.Idle,
                    control = Control.Managed,
                    origin = Origin.Baton,
                    createdAt = now,
                    updatedAt = now,
                    turnStartedAt = null,
                    waitingFor = null,
                    pendingApprovals = 0,
                    capabilities = managedCaps(s.agent),
                    resumeCommand = resumeCommand(s.agent, native),
                    mode = s.mode ?: DemoAgents.defaultMode(s.agent),
                )
                val copy = Sim(
                    machineId = machineId,
                    session = fork,
                    items = (sim.older + sim.items).map { it.copy(streaming = null) }.toMutableList(),
                    older = emptyList(),
                    unread = false,
                    slot = null,
                    rng = Random(rng.nextLong()),
                    prefix = native.take(4) + "L",
                )
                sims[copy.key] = copy
                copy.loaded = transcripts.containsKey(copy.key)
                addItem(copy, ItemKind.System, text = "Taken over from the terminal. The terminal session keeps its own copy.")
                publishSessions()
                emit(RepoEvent.SessionStatusChanged(entry(copy), previous = null))
                Result.success(fork)
            }
            else -> {
                latency(800)
                // History: resume in place.
                val previous = sim.session
                sim.session = s.copy(
                    status = SessionStatus.Idle,
                    control = Control.Managed,
                    origin = Origin.Baton,
                    updatedAt = now(),
                    capabilities = managedCaps(s.agent, worktree = s.worktree != null),
                    mode = s.mode ?: DemoAgents.defaultMode(s.agent),
                )
                addItem(sim, ItemKind.System, text = "Resumed from Baton")
                publishSessions()
                emit(RepoEvent.SessionStatusChanged(entry(sim), previous))
                Result.success(sim.session)
            }
        }
    }

    override suspend fun setMode(machineId: String, sessionId: String, mode: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.setMode) return@withContext notControllable(sim)
        val option = DemoAgents.modes(sim.session.agent).firstOrNull { it.id == mode }
            ?: return@withContext fail(ErrorCodes.BAD_REQUEST, "Unknown mode \"$mode\".")
        latency(200)
        if (sim.session.mode != mode) {
            sim.session = sim.session.copy(mode = mode)
            addItem(sim, ItemKind.System, text = "Mode changed to ${option.label}")
            publishSessions()
        }
        Result.success(Unit)
    }

    override suspend fun setEffort(machineId: String, sessionId: String, effort: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.setEffort) return@withContext notControllable(sim)
        val level = effort.trim()
        if (level !in DemoAgents.efforts(sim.session.agent)) {
            return@withContext fail(ErrorCodes.BAD_REQUEST, "${sim.session.agent.displayName} has no \"$level\" effort.")
        }
        latency(200)
        if (sim.session.effort != level) {
            sim.session = sim.session.copy(effort = level)
            addItem(sim, ItemKind.System, text = "Effort set to ${DemoAgents.effortLabel(level)} · applies from the next turn")
            publishSessions()
        }
        Result.success(Unit)
    }

    override suspend fun setUltracode(machineId: String, sessionId: String, enabled: Boolean): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.ultracode) {
            return@withContext if (sim.session.agent == Agent.Codex) {
                fail(ErrorCodes.UNSUPPORTED, "Ultracode is a Claude feature.")
            } else {
                notControllable(sim)
            }
        }
        latency(200)
        if ((sim.session.ultracode == true) != enabled) {
            sim.session = sim.session.copy(ultracode = enabled)
            addItem(
                sim,
                ItemKind.System,
                text = if (enabled) "Ultracode on · Claude splits big tasks across sub-agents from the next turn" else "Ultracode off",
            )
            publishSessions()
        }
        Result.success(Unit)
    }

    override suspend fun discardWorktree(machineId: String, sessionId: String, deleteBranch: Boolean): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        val worktree = sim.session.worktree
        if (worktree == null || !sim.session.capabilities.discardWorktree) {
            return@withContext fail(ErrorCodes.BAD_REQUEST, "This session has no worktree to discard.")
        }
        latency(900)
        if (sim.session.status == SessionStatus.Running || sim.session.status == SessionStatus.Waiting) {
            haltTurn(sim, note = null)
        }
        sim.pendingMessages.clear()
        sim.followUp = null
        val previous = sim.session
        sim.session = previous.copy(
            status = SessionStatus.Ended,
            control = Control.History,
            turnStartedAt = null,
            waitingFor = null,
            pendingApprovals = 0,
            updatedAt = now(),
            worktree = null,
            capabilities = DISCARDED_CAPS,
        )
        addItem(
            sim,
            ItemKind.System,
            text = if (deleteBranch) {
                "Worktree removed and branch ${worktree.branch} deleted"
            } else {
                "Worktree removed · branch ${worktree.branch} kept"
            },
        )
        publishSessions()
        if (previous.status != SessionStatus.Ended) emit(RepoEvent.SessionStatusChanged(entry(sim), previous))
        Result.success(Unit)
    }

    override suspend fun startFanOut(prompt: String, targets: List<FanOutTarget>, isolate: Boolean): Result<FanOutResult> {
        val groupId = withContext(dispatcher) { ids.uuid() }
        return runFanOut(prompt, targets, isolate, newGroupId = { groupId }) { machineId, params -> startSession(machineId, params) }
    }

    override suspend fun setModel(machineId: String, sessionId: String, model: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.setModel) return@withContext notControllable(sim)
        val option = DemoAgents.models(sim.session.agent).firstOrNull { it.id == model }
            ?: return@withContext fail(ErrorCodes.BAD_REQUEST, "Unknown model \"$model\".")
        latency(200)
        if (sim.session.model != model) {
            sim.session = sim.session.copy(model = model)
            addItem(sim, ItemKind.System, text = "Model changed to ${option.label}")
            publishSessions()
        }
        Result.success(Unit)
    }

    override suspend fun stop(machineId: String, sessionId: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.stop) return@withContext notControllable(sim)
        latency(400)
        if (sim.session.status == SessionStatus.Running || sim.session.status == SessionStatus.Waiting) {
            haltTurn(sim, note = null)
        }
        sim.pendingMessages.clear()
        sim.followUp = null
        val previous = sim.session
        sim.session = sim.session.copy(
            status = SessionStatus.Ended,
            control = Control.History,
            turnStartedAt = null,
            waitingFor = null,
            pendingApprovals = 0,
            updatedAt = now(),
            capabilities = historyCaps(worktree = sim.session.worktree != null),
        )
        addItem(sim, ItemKind.System, text = "Session stopped from Baton")
        publishSessions()
        emit(RepoEvent.SessionStatusChanged(entry(sim), previous))
        Result.success(Unit)
    }

    override suspend fun rename(machineId: String, sessionId: String, title: String): Result<Unit> = withContext(dispatcher) {
        val sim = sims[key(machineId, sessionId)] ?: return@withContext notFound()
        if (!sim.session.capabilities.rename) return@withContext notControllable(sim)
        val clean = title.trim()
        if (clean.isEmpty()) return@withContext fail(ErrorCodes.BAD_REQUEST, "The title can't be empty.")
        latency(150)
        sim.session = sim.session.copy(title = clean.take(120))
        publishSessions()
        Result.success(Unit)
    }

    override suspend fun respond(
        machineId: String,
        approvalId: String,
        decision: String,
        message: String?,
        answers: Map<String, String>?,
    ): Result<Unit> = withContext(dispatcher) {
        val key = key(machineId, approvalId)
        val ask = pending[key] ?: return@withContext fail(ErrorCodes.NOT_FOUND, "This request was already answered.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        val approval = ask.approval
        if (decision !in approval.decisions) {
            return@withContext fail(ErrorCodes.BAD_REQUEST, "That option isn't available for this request.")
        }
        if (approval.kind == ApprovalKind.Question && decision == Decision.ALLOW && answers.isNullOrEmpty()) {
            return@withContext fail(ErrorCodes.BAD_REQUEST, "Pick an answer first.")
        }
        latency(260)
        if (pending[key] == null) return@withContext fail(ErrorCodes.NOT_FOUND, "This request was already answered.")
        resolve(key, Answer(decision, message?.trim()?.ifEmpty { null }, answers, by = "phone"))
        Result.success(Unit)
    }

    override suspend fun projects(machineId: String): Result<List<Project>> = withContext(dispatcher) {
        machineState(machineId) ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        latency(250)
        val machineSessions = sims.values.filter { it.machineId == machineId }.map { it.session }
        val now = now()
        val projects = demoProjects(machineId).mapIndexed { i, (path, name, agents) ->
            val here = machineSessions.filter { (it.worktree?.repoPath ?: it.cwd) == path }
            Project(
                path = path,
                name = name,
                lastUsed = here.maxOfOrNull { it.updatedAt } ?: (now - (i + 2) * 86_400_000L),
                agents = (agents + here.map { it.agent.wire }).distinct(),
                sessionCount = here.size,
                trusted = demoTrusted(path),
            )
        }
        Result.success(projects.sortedByDescending { it.lastUsed })
    }

    override suspend fun listDir(machineId: String, path: String?): Result<FsListResult> = withContext(dispatcher) {
        val machine = machineState(machineId) ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        latency(200)
        val tree = demoTree(machineId)
        val target = (path?.trimEnd('/')?.ifEmpty { "/" }) ?: homeOf(machineId)
        val parent = target.substringBeforeLast('/', "").ifEmpty { null }
        val known = tree[target]
        val entries = when {
            known != null -> known
            parent != null && tree[parent]?.any { it.path == target } == true -> emptyList()
            else -> return@withContext fail(ErrorCodes.NOT_FOUND, "There's no folder at $target on ${machine.displayName}.")
        }
        Result.success(FsListResult(path = target, parent = parent, entries = entries.sortedBy { it.name.lowercase() }))
    }

    override suspend fun setAwayMode(machineId: String, mode: AwayMode): Result<BridgeSettings> = withContext(dispatcher) {
        val machine = machineState(machineId) ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        latency(300)
        val settings = (machine.settings ?: BridgeSettings()).copy(awayMode = mode)
        updateMachine(machineId) {
            it.copy(settings = settings, info = it.info?.copy(away = mode != AwayMode.Off))
        }
        Result.success(settings)
    }

    override suspend fun setCodexSharedServer(machineId: String, enabled: Boolean): Result<BridgeSettings> = withContext(dispatcher) {
        val machine = machineState(machineId) ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        latency(450)
        val settings = (machine.settings ?: BridgeSettings()).copy(codexSharedServer = enabled)
        updateMachine(machineId) { it.copy(settings = settings) }
        Result.success(settings)
    }

    override suspend fun setHooksInstalled(machineId: String, installed: Boolean): Result<MachineInfo> = withContext(dispatcher) {
        val machine = machineState(machineId) ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        offlineError(machineId)?.let { return@withContext Result.failure(it) }
        val info = machine.info ?: return@withContext fail(ErrorCodes.INTERNAL, "No details from ${machine.displayName} yet.")
        latency(900)
        val updated = info.copy(hooksInstalled = installed)
        updateMachine(machineId) { it.copy(info = updated) }
        Result.success(updated)
    }

    override suspend fun pair(link: PairingLink): Result<PairedMachine> = pairingOff()

    override suspend fun probeFingerprint(host: String, port: Int): Result<String> = pairingOff()

    override suspend fun pairManual(host: String, port: Int, code: String, fingerprint: String): Result<PairedMachine> = pairingOff()

    override suspend fun renameMachine(machineId: String, name: String): Result<Unit> = withContext(dispatcher) {
        val machine = machineState(machineId)
            ?: return@withContext fail(ErrorCodes.NOT_FOUND, "That computer isn't paired anymore.")
        val clean = MachineNames.clean(name)
        // "" restores the host name, as the bridge does.
        val newName = clean.ifEmpty { MachineNames.fromHostname(machine.info?.hostname ?: machine.displayName) }
        latency(150)
        if (machine.online) {
            // machine.rename: the computer takes the name, every phone sees it.
            updateMachine(machineId) {
                it.copy(machine = it.machine.copy(name = newName), info = it.info?.copy(name = newName), nameSyncPending = false)
            }
        } else {
            updateMachine(machineId) { it.copy(machine = it.machine.copy(name = newName), nameSyncPending = true) }
        }
        _inbox.value = _inbox.value.map { if (it.machineId == machineId) it.copy(machineName = newName) else it }
        if (machine.online) Result.success(Unit) else fail(BatonException.SAVED_ON_PHONE, MachineNames.SAVED_ON_PHONE_MESSAGE)
    }

    override suspend fun forgetMachine(machineId: String) = withContext(dispatcher) {
        if (machineState(machineId) == null) return@withContext
        latency(200)
        sims.values.filter { it.machineId == machineId }.forEach { sim ->
            sim.turn?.cancel()
            sim.turn = null
            sim.queue = null
        }
        pending.values.filter { it.machineId == machineId }.map { it.key }.forEach { resolve(it, Answer("cancelled", by = "cancelled")) }
        sims.keys.filter { it.startsWith("$machineId/") }.forEach { key ->
            sims.remove(key)
            transcripts[key]?.value = TranscriptState(loading = false, error = "This computer was removed from Baton.")
        }
        _machines.value = _machines.value.filterNot { it.id == machineId }
        _inbox.value = _inbox.value.filterNot { it.machineId == machineId }
        publishSessions()
        publishApprovals()
        emit(RepoEvent.MachineForgotten(machineId))
    }

    override fun reconnectAll() {
        scope.launch {
            // Online links are healthy; only a fresh latency sample changes.
            _machines.value = _machines.value.map { m ->
                if (m.online) m.copy(latencyMs = ((m.latencyMs ?: 20L) + rng.nextLong(-2, 3)).coerceAtLeast(3)) else m
            }
            val offline = _machines.value.filter { it.link == LinkState.Offline || it.link == LinkState.Error }
            if (offline.isEmpty()) return@launch
            offline.forEach { m -> setLink(m.id, LinkState.Connecting, error = null) }
            delay(scaled(1_800))
            offline.forEach { m -> setLink(m.id, LinkState.Offline, error = "Not reachable. Asleep or off the network?") }
        }
    }

    override fun markInboxRead() {
        scope.launch { _inbox.value = _inbox.value.map { if (it.read) it else it.copy(read = true) } }
    }

    override fun markInboxRead(keys: Collection<String>) {
        val wanted = keys.toHashSet()
        if (wanted.isEmpty()) return
        scope.launch { _inbox.value = _inbox.value.map { if (it.read || it.key !in wanted) it else it.copy(read = true) } }
    }

    override fun markSeen(machineId: String, sessionId: String) {
        scope.launch {
            val sim = sims[key(machineId, sessionId)] ?: return@launch
            if (sim.unread) {
                sim.unread = false
                publishSessions()
            }
        }
    }

    override fun setActive(active: Boolean) {
        this.active.value = active
    }

    // =========================================================================== director

    private suspend fun play(seededPending: List<Resume>) {
        for (sim in sims.values.toList()) {
            val slot = sim.slot ?: continue
            when (slot) {
                Slot.Haptics, Slot.Onboarding, Slot.Temporal, Slot.Offline ->
                    launchTurn(sim, stories.continuation(slot, sim.session), alreadyRunning = true)
                Slot.Ultracode -> sim.seededWorkflow?.let { seeded ->
                    launchTurn(sim, stories.ultracodeContinuation(sim.session, seeded), alreadyRunning = true)
                }
                Slot.Roadmap -> scope.launch {
                    pace(ROADMAP_ANSWER_MS)
                    if (sim.session.status == SessionStatus.Waiting && sim.turn == null && sims[sim.key] === sim) {
                        launchTurn(sim, stories.roadmapAnswered(sim.session))
                    }
                }
                else -> Unit
            }
        }
        for (resume in seededPending) {
            launchTurn(resume.sim, emptyList(), alreadyRunning = true, resume = resume)
        }
        var round = 0
        while (true) {
            pace(AMBIENT_MIN_MS + rng.nextLong(AMBIENT_JITTER_MS))
            round++
            ambient(round)
        }
    }

    /** Occasional life on the computers: turns typed in a terminal or the desktop app. */
    private fun ambient(round: Int) {
        val running = sims.values.count { it.session.status == SessionStatus.Running }
        if (running >= MAX_RUNNING || pending.size >= MAX_PENDING) return
        fun idle(slot: Slot) = sims.values.firstOrNull {
            it.slot == slot && it.turn == null && it.session.control == Control.Observed &&
                (it.session.status == SessionStatus.Idle || it.session.status == SessionStatus.Error) && machineOnline(it.machineId)
        }
        when (round % 3) {
            1 -> idle(Slot.Onboarding)?.let { sim ->
                launchTurn(sim, stories.terminalTurn(sim.ambientRuns++, sim.session))
            }
            2 -> idle(Slot.Roadmap)?.let { sim ->
                launchTurn(sim, stories.desktopTurn(sim.ambientRuns++, sim.session))
            }
            else -> if (!spawnedTerminalSession && machineOnline(DemoIds.DEVBOX) &&
                machineState(DemoIds.DEVBOX)?.settings?.codexSharedServer == true
            ) {
                spawnedTerminalSession = true
                spawnTerminalCodex()
            } else {
                idle(Slot.Onboarding)?.let { sim -> launchTurn(sim, stories.terminalTurn(sim.ambientRuns++, sim.session)) }
            }
        }
    }

    /** `codex` started in a terminal on devbox attaches to the shared server: fully controllable. */
    private fun spawnTerminalCodex() {
        val native = ids.thread()
        val now = now()
        val cwd = "${DemoIds.DEVBOX_HOME}/ci-templates"
        val session = Session(
            id = "${Agent.Codex.wire}:$native",
            agent = Agent.Codex,
            nativeId = native,
            title = "Bump Node to 22 in CI images",
            cwd = cwd,
            projectName = "ci-templates",
            gitBranch = "chore/node-22",
            status = SessionStatus.Running,
            control = Control.Managed,
            origin = Origin.Cli,
            model = "gpt-5.5-codex",
            mode = "on-request",
            effort = DemoAgents.defaultEffort(Agent.Codex),
            createdAt = now,
            updatedAt = now,
            turnStartedAt = now,
            usage = Usage(inputTokens = 0, outputTokens = 0, contextPercent = 1.0),
            capabilities = managedCaps(Agent.Codex),
            resumeCommand = resumeCommand(Agent.Codex, native),
        )
        val sim = Sim(DemoIds.DEVBOX, session, mutableListOf(), emptyList(), false, null, Random(rng.nextLong()), native.take(4) + "L")
        sims[sim.key] = sim
        sim.loaded = transcripts.containsKey(sim.key)
        publishSessions()
        emit(RepoEvent.SessionStatusChanged(entry(sim), previous = null))
        addNotice(
            DemoIds.DEVBOX,
            Notice(
                id = ids.next("n"), kind = NoticeKind.SessionStarted, level = NoticeLevel.Info,
                title = "Codex started in a terminal · ci-templates", body = session.title,
                sessionId = session.id, ts = now,
            ),
        )
        launchTurn(sim, stories.terminalCodexOpening(session), alreadyRunning = true)
    }

    // =========================================================================== turn engine

    /** A turn that starts out waiting on a request seeded with the world. */
    private class Resume(
        val sim: Sim,
        val ask: PendingAsk,
        val toolItemId: String?,
        val tool: ToolCall?,
        val next: (Answer) -> Branch,
    )

    private fun startReply(sim: Sim, message: String) {
        val handler = sim.followUp
        sim.followUp = null
        val beats = handler?.invoke(message) ?: stories.reply(sim.session, message)
        launchTurn(sim, beats)
    }

    private fun launchTurn(sim: Sim, beats: List<Beat>, alreadyRunning: Boolean = false, resume: Resume? = null) {
        sim.turn?.cancel()
        val queue = ArrayDeque(beats)
        sim.queue = queue
        sim.turnNo++
        if (!alreadyRunning && beats.firstOrNull() !is Beat.UserAtComputer) markRunning(sim)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                var failure: String? = null
                if (resume != null) {
                    val answer = resume.ask.deferred.await()
                    afterAnswer(sim, askSpecOf(resume.ask.approval), resume.toolItemId, resume.tool, DEFAULT_TOOL_MS, answer)
                    applyBranch(queue, resume.next(answer))
                }
                while (queue.isNotEmpty()) {
                    val beat = queue.removeFirst()
                    if (beat is Beat.Fail) {
                        failure = beat.text
                        break
                    }
                    perform(sim, beat, queue)
                    pace(gap(sim))
                }
                if (sim.turn === self) {
                    sim.turn = null
                    sim.queue = null
                    finishTurn(sim, failure)
                }
            } finally {
                if (sim.turn === self) {
                    sim.turn = null
                    sim.queue = null
                }
            }
        }
        sim.turn = job
        job.start()
    }

    private fun applyBranch(queue: ArrayDeque<Beat>, branch: Branch) {
        when (branch) {
            Branch.Continue -> Unit
            is Branch.Insert -> branch.beats.asReversed().forEach(queue::addFirst)
            is Branch.Replace -> {
                queue.clear()
                queue.addAll(branch.beats)
            }
        }
    }

    private suspend fun perform(sim: Sim, beat: Beat, queue: ArrayDeque<Beat>) {
        when (beat) {
            is Beat.Think -> think(sim, beat)
            is Beat.Say -> say(sim, beat.text)
            is Beat.Use -> use(sim, beat.tool, beat.ms)
            is Beat.Gate -> gate(sim, beat, queue)
            is Beat.Ask -> ask(sim, beat, queue)
            is Beat.Todos -> todos(sim, beat)
            is Beat.Note -> addItem(sim, ItemKind.System, text = beat.text)
            is Beat.Pause -> pace(beat.ms)
            is Beat.UserAtComputer -> {
                addItem(sim, ItemKind.User, text = beat.text)
                if (sim.session.status != SessionStatus.Running) markRunning(sim)
            }
            is Beat.Mode -> {
                sim.session = sim.session.copy(mode = beat.mode)
                addItem(sim, ItemKind.System, text = beat.note)
                publishSessions()
            }
            is Beat.Expect -> sim.followUp = beat.handler
            is Beat.Orchestrate -> orchestrate(sim, beat)
            is Beat.Fail -> Unit // handled by the turn loop
        }
    }

    /**
     * Plays a workflow: the 'workflow' item's orchestration follows the script, step by step, and the session's last
     * activity follows the busiest agent. Script moments get the real time they happened (the story can pause).
     */
    private suspend fun orchestrate(sim: Sim, beat: Beat.Orchestrate) {
        val script = beat.script
        val startedAt = beat.startedAt ?: now()
        val happened = HashMap<Long, Long>()
        val timeOf = { offset: Long -> happened[offset] ?: (startedAt + offset) }
        var elapsed = beat.fromMs.coerceIn(0, script.durationMs)
        val itemId = beat.itemId?.takeIf { id -> sim.items.any { it.id == id } }
            ?: addItem(sim, ItemKind.Tool, tool = Tools(sim.session.agent).workflow(beat.title, script.at(elapsed, timeOf), ToolStatus.Running)).id
        sim.session = sim.session.copy(lastActivity = script.headline(elapsed))
        publishSessions()
        for (point in script.changePoints) {
            if (point <= elapsed) continue
            pace(point - elapsed)
            elapsed = point
            happened[point] = now()
            val orchestration = script.at(elapsed, timeOf)
            updateItem(sim, itemId) { item -> item.copy(tool = item.tool?.copy(orchestration = orchestration)) }
            sim.session = sim.session.copy(lastActivity = script.headline(elapsed))
            publishSessions()
        }
        val final = script.at(script.durationMs, timeOf)
        updateItem(sim, itemId) { item ->
            item.copy(
                tool = item.tool?.copy(
                    status = if (final.status == OrchestrationStatus.Failed) ToolStatus.Error else ToolStatus.Ok,
                    output = script.summary,
                    durationMs = (final.endedAt ?: now()) - (final.startedAt ?: startedAt),
                    orchestration = final,
                ),
            )
        }
        addUsage(sim, input = (script.agents.sumOf { it.tokens } / 20).toInt(), output = 900)
        publishSessions()
    }

    private suspend fun think(sim: Sim, beat: Beat.Think) {
        val item = addItem(sim, ItemKind.Reasoning, text = "", streaming = true)
        streamText(sim, item.id, beat.text, tick = false)
        pace((beat.ms - beat.text.length * 12L).coerceAtLeast(300))
        updateItem(sim, item.id) { it.copy(streaming = null) }
    }

    private suspend fun say(sim: Sim, text: String) {
        val item = addItem(sim, ItemKind.Assistant, text = "", streaming = true)
        streamText(sim, item.id, text, tick = true)
        updateItem(sim, item.id) { it.copy(text = text, streaming = null) }
        sim.session = sim.session.copy(lastActivity = plainLine(text))
        addUsage(sim, output = text.length / 4)
        publishSessions()
    }

    private suspend fun streamText(sim: Sim, itemId: String, text: String, tick: Boolean) {
        val tokens = TOKEN.findAll(text).map { it.value }.toList()
        val leading = text.takeWhile { it.isWhitespace() }
        val built = StringBuilder(leading)
        var i = 0
        while (i < tokens.size) {
            repeat(1 + sim.rng.nextInt(3)) { if (i < tokens.size) built.append(tokens[i++]) }
            val snapshot = built.toString()
            updateItem(sim, itemId) { it.copy(text = snapshot) }
            if (tick) streamingTick(sim)
            pace(40L + sim.rng.nextLong(56))
        }
    }

    private suspend fun use(sim: Sim, tool: ToolCall, ms: Long) {
        val started = now()
        val running = tool.copy(
            status = ToolStatus.Running,
            output = null,
            exitCode = null,
            durationMs = null,
            orchestration = tool.orchestration?.retimed(started, endedAt = null),
        )
        val item = addItem(sim, ItemKind.Tool, tool = running)
        sim.session = sim.session.copy(lastActivity = tool.title.take(200))
        publishSessions()
        runTool(sim, item.id, tool, ms, started)
    }

    private suspend fun runTool(sim: Sim, itemId: String, tool: ToolCall, ms: Long, started: Long = now()) {
        val output = tool.output
        val lines = output?.lines().orEmpty()
        if (tool.kind == ToolKind.Shell && lines.size > 2) {
            val step = (ms / lines.size).coerceIn(40, 1_500)
            val built = StringBuilder()
            lines.forEachIndexed { index, line ->
                pace(step)
                if (index > 0) built.append('\n')
                built.append(line)
                val snapshot = built.toString()
                updateItem(sim, itemId) { it.copy(tool = it.tool?.copy(output = snapshot)) }
            }
        } else {
            pace(ms)
        }
        val finished = tool.copy(durationMs = ms, orchestration = tool.orchestration?.retimed(started, endedAt = now()))
        updateItem(sim, itemId) { it.copy(tool = finished) }
        addUsage(sim, input = 600 + (output?.length ?: 200) / 3)
        publishSessions()
    }

    private suspend fun todos(sim: Sim, beat: Beat.Todos) {
        addItem(sim, ItemKind.Tool, tool = Tools(sim.session.agent).todos(beat.todos))
        val done = beat.todos.count { it.status == TodoStatus.Completed }
        val current = beat.todos.firstOrNull { it.status == TodoStatus.InProgress }?.text
        sim.session = sim.session.copy(progress = SessionProgress(done = done, total = beat.todos.size, current = current))
        publishSessions()
    }

    private suspend fun gate(sim: Sim, beat: Beat.Gate, queue: ArrayDeque<Beat>) {
        if (!needsApproval(sim, beat.tool, beat.risk)) {
            use(sim, beat.tool, beat.ms)
            return
        }
        val spec = askFor(beat.tool, sim.session.agent, sim.session.projectName, beat.risk, beat.reason)
        ask(sim, Beat.Ask(spec, beat.tool, beat.ms) { a -> if (a.allowed) Branch.Continue else Branch.Replace(beat.onDeny) }, queue)
    }

    private suspend fun ask(sim: Sim, beat: Beat.Ask, queue: ArrayDeque<Beat>) {
        val toolItem = beat.tool?.let {
            addItem(sim, ItemKind.Tool, tool = it.copy(status = ToolStatus.Pending, output = null, exitCode = null, durationMs = null))
        }
        val answer: Answer
        if (beat.spec.source == ApprovalSource.Hook && !hooksRelay(sim.machineId)) {
            // Shown only in the terminal; answered there after a while.
            setStatus(sim, SessionStatus.Waiting, waitingFor = beat.spec.waitingFor)
            pace(LOCAL_PROMPT_MS)
            answer = Answer(Decision.ALLOW, by = "local")
        } else {
            val approval = approvalFrom(sim, beat.spec, now(), expiresIn = if (beat.spec.source == ApprovalSource.Hook) HOOK_TIMEOUT_MS else null)
            val pendingAsk = PendingAsk(sim.machineId, approval)
            pending[pendingAsk.key] = pendingAsk
            refreshPendingCount(sim)
            setStatus(sim, SessionStatus.Waiting, waitingFor = beat.spec.waitingFor)
            publishApprovals()
            emit(RepoEvent.ApprovalRequested(approvalEntry(pendingAsk)))
            val localTimer = beat.localAfterMs?.let { after ->
                scope.launch {
                    pace(after)
                    resolve(pendingAsk.key, Answer(Decision.ALLOW, by = "local"))
                }
            }
            answer = try {
                pendingAsk.deferred.await()
            } finally {
                localTimer?.cancel()
            }
        }
        afterAnswer(sim, beat.spec, toolItem?.id, beat.tool, beat.toolMs, answer)
        applyBranch(queue, beat.next(answer))
    }

    /** Back to work after an answer: side effects of "always", then the guarded tool runs or is denied. */
    private suspend fun afterAnswer(sim: Sim, spec: AskSpec, toolItemId: String?, tool: ToolCall?, toolMs: Long, answer: Answer) {
        setStatus(sim, SessionStatus.Running)
        if (answer.always) {
            when (spec.kind) {
                ApprovalKind.Edit -> if (sim.session.agent == Agent.Claude && sim.session.mode == "default") {
                    sim.session = sim.session.copy(mode = "acceptEdits")
                    addItem(sim, ItemKind.System, text = "Auto-edit is on for this session")
                    publishSessions()
                } else {
                    sim.autoEdits = true
                    addItem(sim, ItemKind.System, text = spec.alwaysLabel ?: "File changes allowed for this session")
                }
                ApprovalKind.Command -> {
                    sim.alwaysAllowed += commandPrefix(spec.summary)
                    addItem(sim, ItemKind.System, text = spec.alwaysLabel ?: "Command allowed for this session")
                }
                ApprovalKind.Tool, ApprovalKind.Permissions -> {
                    sim.alwaysAllowed += spec.kind.name
                    addItem(sim, ItemKind.System, text = spec.alwaysLabel ?: "Allowed for this session")
                }
                ApprovalKind.Question, ApprovalKind.Plan -> Unit
            }
        }
        if (toolItemId == null || tool == null) {
            if (!answer.allowed && answer.message != null) addItem(sim, ItemKind.User, text = answer.message)
            return
        }
        if (answer.allowed) {
            updateItem(sim, toolItemId) { it.copy(tool = it.tool?.copy(status = ToolStatus.Running)) }
            sim.session = sim.session.copy(lastActivity = tool.title.take(200))
            publishSessions()
            runTool(sim, toolItemId, tool, toolMs)
        } else {
            val why = answer.message?.let { "Denied from Baton: $it" } ?: if (answer.by == "phone") "Denied from Baton" else "Denied"
            updateItem(sim, toolItemId) { it.copy(tool = it.tool?.copy(status = ToolStatus.Denied, output = why)) }
        }
    }

    private fun needsApproval(sim: Sim, tool: ToolCall, risk: Risk): Boolean {
        val s = sim.session
        val edit = tool.kind == ToolKind.Edit || tool.kind == ToolKind.Write
        val command = tool.kind == ToolKind.Shell
        if (!edit && !command) return false
        if (command && commandPrefix(tool.input ?: tool.title) in sim.alwaysAllowed) return false
        return if (s.agent == Agent.Claude) {
            when (s.mode) {
                "bypassPermissions", "plan" -> false
                "acceptEdits" -> command && risk != Risk.Low
                else -> edit || (command && risk != Risk.Low)
            }
        } else {
            when (s.mode) {
                "never" -> false
                "untrusted" -> (edit && !sim.autoEdits) || (command && risk != Risk.Low)
                else -> command && risk == Risk.High
            }
        }
    }

    private fun markRunning(sim: Sim) {
        val now = now()
        val previous = sim.session
        sim.session = sim.session.copy(
            status = SessionStatus.Running,
            turnStartedAt = now,
            waitingFor = null,
            updatedAt = now,
        )
        publishSessions()
        if (previous.status != SessionStatus.Running) emit(RepoEvent.SessionStatusChanged(entry(sim), previous))
    }

    private fun setStatus(sim: Sim, status: SessionStatus, waitingFor: String? = null) {
        val previous = sim.session
        if (previous.status == status && previous.waitingFor == waitingFor) return
        sim.session = previous.copy(
            status = status,
            waitingFor = if (status == SessionStatus.Waiting) waitingFor else null,
            turnStartedAt = when (status) {
                SessionStatus.Running, SessionStatus.Waiting -> previous.turnStartedAt ?: now()
                else -> null
            },
            updatedAt = if (previous.status != status) now() else previous.updatedAt,
        )
        publishSessions()
        if (previous.status != status) emit(RepoEvent.SessionStatusChanged(entry(sim), previous))
    }

    private fun finishTurn(sim: Sim, failure: String?) {
        settleStreaming(sim)
        if (failure != null) addItem(sim, ItemKind.Error, text = failure)
        val previous = sim.session
        val now = now()
        sim.session = previous.copy(
            status = if (failure != null) SessionStatus.Error else SessionStatus.Idle,
            turnStartedAt = null,
            waitingFor = null,
            pendingApprovals = 0,
            updatedAt = now,
            lastActivity = failure?.take(200) ?: previous.lastActivity,
        )
        sim.unread = !watched(sim.key)
        publishSessions()
        emit(RepoEvent.SessionStatusChanged(entry(sim), previous))
        val s = sim.session
        val lastSaid = sim.items.lastOrNull { it.kind == ItemKind.Assistant }?.text
        addNotice(
            sim.machineId,
            Notice(
                id = ids.next("n"),
                kind = if (failure != null) NoticeKind.Error else NoticeKind.TurnComplete,
                level = if (failure != null) NoticeLevel.Error else NoticeLevel.Success,
                title = "${s.agent.displayName} ${if (failure != null) "failed" else "finished"} · ${s.projectName}",
                body = failure ?: lastSaid?.let(::plainLine),
                sessionId = s.id,
                ts = now,
            ),
        )
        sim.pendingMessages.removeFirstOrNull()?.let { startReply(sim, it) }
    }

    /** Stops the running turn: cancels its approvals and settles half-finished items. */
    private fun haltTurn(sim: Sim, note: String?) {
        sim.turn?.cancel()
        sim.turn = null
        sim.queue = null
        pending.values.filter { it.machineId == sim.machineId && it.approval.sessionId == sim.session.id }
            .map { it.key }
            .forEach { resolve(it, Answer("cancelled", by = "cancelled")) }
        settleStreaming(sim)
        val stoppedAt = now()
        sim.items.replaceAll { item ->
            val tool = item.tool
            if (tool != null && (tool.status == ToolStatus.Running || tool.status == ToolStatus.Pending)) {
                item.copy(
                    tool = tool.copy(
                        status = ToolStatus.Error,
                        output = listOfNotNull(tool.output, "Interrupted").joinToString("\n"),
                        orchestration = tool.orchestration?.cancelled(stoppedAt),
                    ),
                )
            } else {
                item
            }
        }
        publishTranscript(sim)
        if (note != null) addItem(sim, ItemKind.System, text = note)
    }

    private fun settleStreaming(sim: Sim) {
        var changed = false
        sim.items.replaceAll { if (it.streaming == true) { changed = true; it.copy(streaming = null) } else it }
        if (changed) publishTranscript(sim)
    }

    private fun resolve(key: String, answer: Answer) {
        val ask = pending.remove(key) ?: return
        publishApprovals()
        emit(RepoEvent.ApprovalResolved(ask.machineId, ask.approval.id, answer.decision, answer.by))
        sims[key(ask.machineId, ask.approval.sessionId)]?.let(::refreshPendingCount)
        ask.deferred.complete(answer)
    }

    private fun refreshPendingCount(sim: Sim) {
        val count = pending.values.count { it.machineId == sim.machineId && it.approval.sessionId == sim.session.id }
        if (sim.session.pendingApprovals != count) {
            sim.session = sim.session.copy(pendingApprovals = count)
            publishSessions()
        }
    }

    /** Terminal permission prompts reach the phone when the hooks are installed and you're away. */
    private fun hooksRelay(machineId: String): Boolean {
        val m = machineState(machineId) ?: return false
        val info = m.info ?: return false
        return m.online && info.hooksInstalled && info.away
    }

    // =========================================================================== transcript

    private suspend fun load(key: String) {
        val state = transcripts[key] ?: return
        val sim = sims[key]
        if (sim == null) {
            if (state.value.loading) state.value = TranscriptState(loading = false, error = "This session isn't available anymore.")
            return
        }
        if (!sim.loaded) {
            delay(scaled(TRANSCRIPT_LOAD_MS))
            sim.loaded = true
        }
        publishTranscript(sim)
    }

    private fun addItem(
        sim: Sim,
        kind: ItemKind,
        text: String? = null,
        tool: ToolCall? = null,
        streaming: Boolean? = null,
        via: MessageVia? = null,
        from: String? = null,
    ): TranscriptItem {
        val item = TranscriptItem(
            id = "${sim.prefix}${(++sim.seq).toString().padStart(3, '0')}",
            kind = kind,
            ts = now(),
            text = text,
            streaming = streaming,
            tool = tool,
            turnId = if (sim.turn != null) "${sim.prefix}t${sim.turnNo}" else null,
            via = via,
            from = from,
        )
        sim.items += item
        publishTranscript(sim)
        return item
    }

    private inline fun updateItem(sim: Sim, id: String, change: (TranscriptItem) -> TranscriptItem) {
        val index = sim.items.indexOfLast { it.id == id }
        if (index < 0) return
        sim.items[index] = change(sim.items[index])
        publishTranscript(sim)
    }

    private fun publishTranscript(sim: Sim) {
        if (!sim.loaded) return
        val flow = transcripts[sim.key] ?: return
        flow.value = TranscriptState(
            loading = false,
            items = sim.items.toList(),
            hasMore = sim.older.isNotEmpty(),
            loadingMore = sim.loadingMore,
        )
    }

    private fun watched(key: String): Boolean = (watchers[key]?.get() ?: 0) > 0

    private fun streamingTick(sim: Sim) {
        if (!watched(sim.key)) return
        val now = now()
        if (now - sim.lastTick < STREAMING_TICK_MS) return
        sim.lastTick = now
        emit(RepoEvent.StreamingTick(sim.machineId, sim.session.id))
    }

    // =========================================================================== publishing

    private fun entry(sim: Sim) = SessionEntry(
        machineId = sim.machineId,
        machineName = machineName(sim.machineId),
        session = sim.session,
        online = machineOnline(sim.machineId),
        unread = sim.unread,
    )

    private fun approvalEntry(ask: PendingAsk) = ApprovalEntry(
        machineId = ask.machineId,
        machineName = machineName(ask.machineId),
        approval = ask.approval,
        session = sims[key(ask.machineId, ask.approval.sessionId)]?.session,
    )

    private fun publishSessions() {
        _sessions.value = sims.values.map(::entry).sortedByDescending { it.session.updatedAt }
    }

    private fun publishApprovals() {
        _approvals.value = pending.values
            .filter { machineOnline(it.machineId) }
            .map(::approvalEntry)
            .sortedBy { it.approval.createdAt }
    }

    private fun addNotice(machineId: String, notice: Notice, read: Boolean = false, announce: Boolean = true) {
        _inbox.value = (listOf(InboxEntry(machineId, machineName(machineId), notice, read)) + _inbox.value).take(INBOX_LIMIT)
        if (announce) emit(RepoEvent.NoticeReceived(machineId, machineName(machineId), notice))
    }

    private fun emit(event: RepoEvent) {
        if (!_events.tryEmit(event)) log.fine("Demo event dropped: $event")
    }

    private fun updateMachine(machineId: String, change: (MachineState) -> MachineState) {
        _machines.value = _machines.value.map { if (it.id == machineId) change(it) else it }
        publishSessions()
        publishApprovals()
    }

    private fun setLink(machineId: String, link: LinkState, error: String?) {
        val before = machineState(machineId) ?: return
        if (before.link == link) return
        updateMachine(machineId) { it.copy(link = link, error = error) }
        emit(RepoEvent.LinkChanged(machineId, before.displayName, before.link, link))
    }

    // =========================================================================== helpers

    private fun approvalFrom(sim: Sim, spec: AskSpec, createdAt: Long, expiresIn: Long? = null) = Approval(
        id = ids.next("ap"),
        sessionId = sim.session.id,
        agent = sim.session.agent,
        kind = spec.kind,
        title = spec.title,
        summary = spec.summary,
        detail = spec.detail,
        diff = spec.diff,
        cwd = sim.session.cwd,
        reason = spec.reason,
        risk = spec.risk,
        questions = spec.questions,
        decisions = spec.decisions,
        alwaysLabel = spec.alwaysLabel,
        createdAt = createdAt,
        expiresAt = expiresIn?.let { createdAt + it },
        source = spec.source,
    )

    private fun askSpecOf(a: Approval) = AskSpec(
        kind = a.kind,
        title = a.title,
        summary = a.summary,
        detail = a.detail,
        diff = a.diff,
        reason = a.reason,
        risk = a.risk,
        questions = a.questions,
        decisions = a.decisions,
        alwaysLabel = a.alwaysLabel,
        source = a.source,
        waitingFor = "",
    )

    private fun addUsage(sim: Sim, input: Int = 0, output: Int = 0) {
        val u = sim.session.usage ?: Usage()
        val inTokens = (u.inputTokens ?: 0) + input
        val outTokens = (u.outputTokens ?: 0) + output
        sim.session = sim.session.copy(
            usage = u.copy(
                inputTokens = inTokens,
                outputTokens = outTokens,
                costUsd = u.costUsd?.let { it + input * 0.000003 + output * 0.000015 },
                contextPercent = ((u.contextPercent ?: 1.0) + (input + output) / 2_000.0).coerceAtMost(92.0),
            ),
        )
    }

    private fun branchFor(machineId: String, cwd: String): String? =
        sims.values.filter { it.machineId == machineId && it.session.cwd == cwd }.maxByOrNull { it.session.updatedAt }?.session?.gitBranch
            ?: if (demoProjects(machineId).any { it.first == cwd }) "main" else null

    private fun machineState(machineId: String): MachineState? = _machines.value.firstOrNull { it.id == machineId }
    private fun machineName(machineId: String): String = machineState(machineId)?.displayName.orEmpty()
    private fun machineOnline(machineId: String): Boolean = machineState(machineId)?.online == true

    private fun offlineError(machineId: String): BatonException? {
        val m = machineState(machineId) ?: return BatonException(ErrorCodes.NOT_FOUND, "That computer isn't paired.")
        return if (m.online) null else BatonException(ErrorCodes.TIMEOUT, "${m.displayName} is offline. Baton will reconnect when it's back.")
    }

    private fun <T> notControllable(sim: Sim): Result<T> = fail(
        ErrorCodes.NOT_CONTROLLABLE,
        when (sim.session.control) {
            Control.Observed -> "This session runs on the computer. Take it over to control it from Baton."
            Control.History -> "This session has ended. Resume it to continue."
            Control.Managed -> "This session can't do that."
        },
    )

    private fun <T> notFound(): Result<T> = fail(ErrorCodes.NOT_FOUND, "This session isn't available anymore.")

    private suspend fun <T> pairingOff(): Result<T> {
        delay(scaled(600))
        return fail(ErrorCodes.UNSUPPORTED, PAIRING_OFF_MESSAGE)
    }

    private fun gap(sim: Sim): Long = 350L + sim.rng.nextLong(900)

    /** Story time: scaled, and paused while the repository is inactive. */
    private suspend fun pace(ms: Long) {
        if (ms > 0) delay(scaled(ms))
        if (!active.value) active.first { it }
    }

    /** Request latency: scaled, but not paused (a notification action may run in the background). */
    private suspend fun latency(ms: Long) = delay(scaled(ms))

    private fun scaled(ms: Long): Long = (ms / timeScale).toLong().coerceAtLeast(1)

    private fun now(): Long = System.currentTimeMillis()

    private fun key(machineId: String, id: String) = "$machineId/$id"

    companion object {
        const val DEFAULT_SEED = 7L
        const val PAIRING_OFF_MESSAGE = "Pairing is off in demo mode. Turn off the demo in Settings to pair your own computer."

        /** Who nudges come from (the bridge's sender name). */
        const val NUDGE_SENDER = "Baton"

        /** The bridge's notice for a Claude session started in a folder Claude Code doesn't trust. */
        const val UNTRUSTED_FOLDER_BODY =
            "This folder isn't trusted in Claude Code on this computer, so its own .claude settings (hooks, permission rules, " +
                "environment, CLAUDE.md) were not loaded. Open the folder in Claude Code on the computer and trust it to use them."

        private val log: Logger = Logger.getLogger("BatonDemo")
        private val TOKEN = Regex("\\S+\\s*")

        private const val INBOX_LIMIT = 200
        private const val STREAMING_TICK_MS = 90L
        private const val TRANSCRIPT_LOAD_MS = 280L
        private const val DEFAULT_TOOL_MS = 1_400L
        private const val LOCAL_PROMPT_MS = 40_000L
        private const val HOOK_TIMEOUT_MS = 10 * 60_000L
        private const val ROADMAP_ANSWER_MS = 95_000L
        private const val AMBIENT_MIN_MS = 150_000L
        private const val AMBIENT_JITTER_MS = 90_000L
        private const val MAX_RUNNING = 3
        private const val MAX_PENDING = 4

        private fun <T> fail(code: String, message: String): Result<T> = Result.failure(BatonException(code, message))

        /** First line of markdown as plain text, for previews. */
        fun plainLine(markdown: String): String =
            markdown.lineSequence()
                .map { it.trim().removePrefix("#").trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("```") }
                .orEmpty()
                .replace(Regex("[*_`]"), "")
                .take(200)
    }
}
