@file:Suppress("unused")

package com.homycdev.baton.data.protocol

import android.net.Uri
import com.homycdev.baton.data.repo.MachineNames
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/*
 * Baton wire protocol v1 — mirrors docs/PROTOCOL.md and bridge/src/protocol.ts exactly.
 *
 * Forward compatibility: every enum-typed property has a default so that unknown values decode to
 * the default (BatonJson uses coerceInputValues = true); lists of enum-ish values are Strings.
 */

const val PROTOCOL_VERSION = 1
const val DEFAULT_PORT = 22866

val BatonJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
    isLenient = true
}

// -------------------------------------------------------------------------------------- enums

@Serializable
enum class Agent(val wire: String) {
    @SerialName("claude") Claude("claude"),
    @SerialName("codex") Codex("codex");

    val displayName: String get() = if (this == Claude) "Claude" else "Codex"
}

@Serializable
enum class SessionStatus {
    @SerialName("running") Running,
    @SerialName("waiting") Waiting,
    @SerialName("idle") Idle,
    @SerialName("error") Error,
    @SerialName("ended") Ended,
}

@Serializable
enum class Control {
    @SerialName("managed") Managed,
    @SerialName("observed") Observed,
    @SerialName("history") History,
}

@Serializable
enum class Origin {
    @SerialName("baton") Baton,
    @SerialName("cli") Cli,
    @SerialName("desktop") Desktop,
    @SerialName("ide") Ide,
    @SerialName("exec") Exec,
    @SerialName("unknown") Unknown,
}

@Serializable
enum class ItemKind {
    @SerialName("user") User,
    @SerialName("assistant") Assistant,
    @SerialName("reasoning") Reasoning,
    @SerialName("tool") Tool,
    @SerialName("system") System,
    @SerialName("error") Error,
}

@Serializable
enum class ToolKind {
    @SerialName("shell") Shell,
    @SerialName("edit") Edit,
    @SerialName("write") Write,
    @SerialName("read") Read,
    @SerialName("search") Search,
    @SerialName("web") Web,
    @SerialName("task") Task,
    @SerialName("todo") Todo,
    @SerialName("mcp") Mcp,
    @SerialName("plan") Plan,
    @SerialName("workflow") Workflow,
    @SerialName("other") Other,
}

@Serializable
enum class ToolStatus {
    @SerialName("pending") Pending,
    @SerialName("running") Running,
    @SerialName("ok") Ok,
    @SerialName("error") Error,
    @SerialName("denied") Denied,
}

@Serializable
enum class TodoStatus {
    @SerialName("pending") Pending,
    @SerialName("in_progress") InProgress,
    @SerialName("completed") Completed,
}

@Serializable
enum class ApprovalKind {
    @SerialName("command") Command,
    @SerialName("edit") Edit,
    @SerialName("tool") Tool,
    @SerialName("question") Question,
    @SerialName("plan") Plan,
    @SerialName("permissions") Permissions,
}

/** Decision values as sent on the wire. */
object Decision {
    const val ALLOW = "allow"
    const val ALLOW_ALWAYS = "allowAlways"
    const val DENY = "deny"
}

@Serializable
enum class Risk {
    @SerialName("low") Low,
    @SerialName("medium") Medium,
    @SerialName("high") High,
}

@Serializable
enum class ApprovalSource {
    @SerialName("managed") Managed,
    @SerialName("hook") Hook,
}

@Serializable
enum class NoticeKind {
    @SerialName("turn_complete") TurnComplete,
    @SerialName("needs_input") NeedsInput,
    @SerialName("error") Error,
    @SerialName("session_started") SessionStarted,
    @SerialName("session_ended") SessionEnded,
    @SerialName("info") Info,
}

@Serializable
enum class NoticeLevel {
    @SerialName("info") Info,
    @SerialName("success") Success,
    @SerialName("warning") Warning,
    @SerialName("error") Error,
}

@Serializable
enum class OsKind {
    @SerialName("macos") MacOs,
    @SerialName("linux") Linux,
    @SerialName("windows") Windows,
}

@Serializable
enum class AwayMode(val wire: String) {
    @SerialName("auto") Auto("auto"),
    @SerialName("on") On("on"),
    @SerialName("off") Off("off"),
}

// -------------------------------------------------------------------------------------- models

@Serializable
data class SessionCapabilities(
    val send: Boolean = false,
    val interrupt: Boolean = false,
    val setMode: Boolean = false,
    val setModel: Boolean = false,
    val takeover: Boolean = false,
    val rename: Boolean = false,
    val stop: Boolean = false,
    /** `session.send` delivers a labelled note ("from Baton") into this observed session. UI: "Nudge". */
    val nudge: Boolean = false,
    /** `session.setEffort` works (PROTOCOL §3). */
    val setEffort: Boolean = false,
    /** `session.setUltracode` works: Claude multi-agent orchestration. */
    val ultracode: Boolean = false,
    /** A fan-out run with a worktree that `session.discardWorktree` can remove (PROTOCOL §6). */
    val discardWorktree: Boolean = false,
)

@Serializable
data class Usage(
    val inputTokens: WireLong? = null,
    val outputTokens: WireLong? = null,
    val costUsd: Double? = null,
    val contextPercent: Double? = null,
)

@Serializable
data class Session(
    val id: String,
    val agent: Agent = Agent.Claude,
    val nativeId: String = "",
    val title: String = "",
    val cwd: String = "",
    val projectName: String = "",
    val gitBranch: String? = null,
    val status: SessionStatus = SessionStatus.Ended,
    val control: Control = Control.History,
    val origin: Origin = Origin.Unknown,
    val model: String? = null,
    val mode: String? = null,
    val createdAt: WireLong = 0,
    val updatedAt: WireLong = 0,
    val turnStartedAt: WireLong? = null,
    val lastActivity: String? = null,
    val pendingApprovals: WireInt = 0,
    val usage: Usage? = null,
    val capabilities: SessionCapabilities = SessionCapabilities(),
    val resumeCommand: String? = null,
    /** What a waiting session waits for, e.g. "permission prompt". */
    val waitingFor: String? = null,
    /** Latest plan/todo progress ("3/7"); `current` = in-progress step text. */
    val progress: SessionProgress? = null,
    /** Current reasoning effort, when known. */
    val effort: String? = null,
    /** Claude: multi-agent orchestration ("ultracode") is on for this session. */
    val ultracode: Boolean? = null,
    /** The fan-out run this session belongs to (PROTOCOL §6). */
    val group: SessionGroup? = null,
    /** Isolated git worktree of a fan-out run. */
    val worktree: Worktree? = null,
)

@Serializable
data class SessionGroup(
    val id: String,
    val label: String? = null,
    val index: WireInt = 0,
    val size: WireInt = 1,
)

@Serializable
data class Worktree(
    val path: String = "",
    val branch: String = "",
    val baseBranch: String? = null,
    val repoPath: String = "",
)

@Serializable
data class SessionProgress(
    val done: WireInt = 0,
    val total: WireInt = 0,
    val current: String? = null,
)

@Serializable
data class TodoEntry(
    val text: String = "",
    val status: TodoStatus = TodoStatus.Pending,
)

@Serializable
data class ToolCall(
    val name: String = "",
    val kind: ToolKind = ToolKind.Other,
    val title: String = "",
    val status: ToolStatus = ToolStatus.Pending,
    val input: String? = null,
    val output: String? = null,
    val exitCode: WireInt? = null,
    val diff: String? = null,
    val path: String? = null,
    val todos: List<TodoEntry>? = null,
    val durationMs: WireLong? = null,
    /** Kind Workflow (a multi-agent run) or Task (one sub-agent). */
    val orchestration: Orchestration? = null,
)

@Serializable
enum class OrchestrationStatus {
    @SerialName("running") Running,
    @SerialName("completed") Completed,
    @SerialName("failed") Failed,
    @SerialName("cancelled") Cancelled,
}

@Serializable
enum class PhaseStatus {
    @SerialName("pending") Pending,
    @SerialName("running") Running,
    @SerialName("done") Done,
}

@Serializable
enum class AgentRunStatus {
    @SerialName("queued") Queued,
    @SerialName("running") Running,
    @SerialName("done") Done,
    @SerialName("failed") Failed,
    @SerialName("skipped") Skipped,
}

@Serializable
data class OrchestrationPhase(
    val title: String = "",
    val status: PhaseStatus = PhaseStatus.Pending,
    val done: WireInt = 0,
    val total: WireInt = 0,
)

@Serializable
data class OrchestrationAgent(
    val id: String,
    val label: String = "",
    val phase: String? = null,
    val status: AgentRunStatus = AgentRunStatus.Queued,
    val startedAt: WireLong? = null,
    val endedAt: WireLong? = null,
    /** Latest tool title or text, ≤ 120 chars. */
    val activity: String? = null,
    val tokens: WireLong? = null,
)

@Serializable
data class Orchestration(
    val name: String? = null,
    val status: OrchestrationStatus = OrchestrationStatus.Running,
    val phases: List<OrchestrationPhase> = emptyList(),
    val agents: List<OrchestrationAgent> = emptyList(),
    val agentsDone: WireInt = 0,
    val agentsTotal: WireInt = 0,
    val startedAt: WireLong? = null,
    val endedAt: WireLong? = null,
)

@Serializable
data class TranscriptItem(
    val id: String,
    val kind: ItemKind = ItemKind.System,
    val ts: WireLong = 0,
    val text: String? = null,
    val streaming: Boolean? = null,
    val tool: ToolCall? = null,
    val turnId: String? = null,
    /** User items: sent from Baton as a nudge, or queued while the agent was busy. */
    val via: MessageVia? = null,
    /** Nudge sender name, e.g. "Baton". */
    val from: String? = null,
)

@Serializable
enum class MessageVia {
    @SerialName("nudge") Nudge,
    @SerialName("queued") Queued,
}

@Serializable
data class QuestionOption(
    val label: String = "",
    val description: String? = null,
)

@Serializable
data class ApprovalQuestion(
    val id: String,
    val question: String = "",
    val header: String? = null,
    val multiSelect: Boolean = false,
    val options: List<QuestionOption> = emptyList(),
)

@Serializable
data class Approval(
    val id: String,
    val sessionId: String,
    val agent: Agent = Agent.Claude,
    val kind: ApprovalKind = ApprovalKind.Tool,
    val title: String = "",
    val summary: String = "",
    val detail: String? = null,
    val diff: String? = null,
    val cwd: String? = null,
    val reason: String? = null,
    val risk: Risk = Risk.Medium,
    val questions: List<ApprovalQuestion>? = null,
    /** Subset of [Decision] constants. */
    val decisions: List<String> = listOf(Decision.ALLOW, Decision.DENY),
    /** What `allowAlways` does, e.g. "Always allow Bash(npm test:*) in this project". */
    val alwaysLabel: String? = null,
    val createdAt: WireLong = 0,
    val expiresAt: WireLong? = null,
    val source: ApprovalSource = ApprovalSource.Managed,
)

@Serializable
data class Notice(
    val id: String,
    val kind: NoticeKind = NoticeKind.Info,
    val level: NoticeLevel = NoticeLevel.Info,
    val title: String = "",
    val body: String? = null,
    val sessionId: String? = null,
    val ts: WireLong = 0,
)

@Serializable
data class ModelOption(
    val id: String,
    val label: String = "",
    val description: String? = null,
    val isDefault: Boolean? = null,
)

@Serializable
data class ModeOption(
    val id: String,
    val label: String = "",
    val description: String? = null,
    val isDefault: Boolean? = null,
)

@Serializable
data class AgentInfo(
    val available: Boolean = false,
    val version: String? = null,
    val error: String? = null,
    val models: List<ModelOption> = emptyList(),
    val modes: List<ModeOption> = emptyList(),
    val efforts: List<String>? = null,
    val defaultEffort: String? = null,
    /** Supports `session.setUltracode` and `session.start {ultracode}`. */
    val ultracode: Boolean = false,
)

@Serializable
data class MachineAgents(
    val claude: AgentInfo = AgentInfo(),
    val codex: AgentInfo = AgentInfo(),
) {
    operator fun get(agent: Agent): AgentInfo = if (agent == Agent.Claude) claude else codex
}

@Serializable
data class MachineInfo(
    val id: String,
    val name: String = "",
    val hostname: String = "",
    val os: OsKind = OsKind.MacOs,
    val arch: String = "",
    val bridgeVersion: String = "",
    val protocol: WireInt = PROTOCOL_VERSION,
    val agents: MachineAgents = MachineAgents(),
    val away: Boolean = false,
    val hooksInstalled: Boolean = false,
    /**
     * Where the bridge can be reached, best first (LAN, Tailscale 100.x and MagicDNS, `.local`).
     * Merged into the paired computer so one that joins Tailscale after pairing stays reachable over
     * mobile data. Empty from bridges that predate it.
     */
    @Serializable(with = HostListSerializer::class)
    val hosts: List<String> = emptyList(),
)

@Serializable
data class BridgeSettings(
    val awayMode: AwayMode = AwayMode.Auto,
    val awayIdleSeconds: WireInt = 120,
    /** Opt-in "Codex terminal control" (shared app-server that new `codex` terminal sessions attach to). */
    val codexSharedServer: Boolean = false,
)

@Serializable
data class HelloResult(
    val protocol: WireInt = PROTOCOL_VERSION,
    val machine: MachineInfo,
    val settings: BridgeSettings = BridgeSettings(),
    @Serializable(with = SessionListSerializer::class) val sessions: List<Session> = emptyList(),
    @Serializable(with = ApprovalListSerializer::class) val approvals: List<Approval> = emptyList(),
    val serverTime: WireLong = 0,
)

@Serializable
data class Project(
    val path: String,
    val name: String = "",
    val lastUsed: WireLong = 0,
    val agents: List<String> = emptyList(),
    val sessionCount: WireInt = 0,
    /** Claude Code workspace trust (false: project settings and hooks are not loaded for phone-started sessions). */
    val trusted: Boolean? = null,
)

@Serializable
data class FsEntry(
    val name: String,
    val path: String,
    val isDir: Boolean = true,
    val isProject: Boolean = false,
    val trusted: Boolean? = null,
)

// -------------------------------------------------------------------------------------- params

@Serializable
data class ClientInfo(
    val name: String,
    val version: String,
    val platform: String = "android",
    val device: String,
)

@Serializable data class HelloParams(val protocol: Int = PROTOCOL_VERSION, val client: ClientInfo)
@Serializable data class SessionIdParams(val sessionId: String)
@Serializable data class SubscribeParams(val sessionId: String, val limit: Int? = null)
@Serializable data class HistoryParams(val sessionId: String, val cursor: String, val limit: Int? = null)
@Serializable data class SendParams(val sessionId: String, val text: String)
@Serializable
data class StartParams(
    val agent: Agent,
    val cwd: String,
    val prompt: String,
    val model: String? = null,
    val mode: String? = null,
    val effort: String? = null,
    val ultracode: Boolean? = null,
    val group: SessionGroup? = null,
    /** "worktree" or "none" (PROTOCOL §6). */
    val isolate: String? = null,
)
@Serializable data class SetEffortParams(val sessionId: String, val effort: String)
@Serializable data class SetUltracodeParams(val sessionId: String, val enabled: Boolean)
@Serializable data class DiscardWorktreeParams(val sessionId: String, val deleteBranch: Boolean)
@Serializable data class MachineRenameParams(val name: String)
@Serializable data class SetModeParams(val sessionId: String, val mode: String)
@Serializable data class SetModelParams(val sessionId: String, val model: String)
@Serializable data class RenameParams(val sessionId: String, val title: String)
@Serializable
data class ApprovalRespondParams(
    val approvalId: String,
    val decision: String,
    val message: String? = null,
    val answers: Map<String, String>? = null,
)
@Serializable data class FsListParams(val path: String? = null)
@Serializable
data class SettingsUpdateParams(
    val awayMode: AwayMode? = null,
    val codexSharedServer: Boolean? = null,
)

// -------------------------------------------------------------------------------------- results

@Serializable data class PingResult(val now: WireLong = 0)
@Serializable data class SessionsResult(
    @Serializable(with = SessionListSerializer::class) val sessions: List<Session> = emptyList(),
)
@Serializable
data class SubscribeResult(
    val session: Session,
    @Serializable(with = TranscriptItemListSerializer::class) val items: List<TranscriptItem> = emptyList(),
    val cursor: String? = null,
)
@Serializable data class HistoryResult(
    @Serializable(with = TranscriptItemListSerializer::class) val items: List<TranscriptItem> = emptyList(),
    val cursor: String? = null,
)
@Serializable data class SessionResult(val session: Session)
@Serializable data class ProjectsResult(
    @Serializable(with = ProjectListSerializer::class) val projects: List<Project> = emptyList(),
)
@Serializable data class FsListResult(val path: String, val parent: String? = null, val entries: List<FsEntry> = emptyList())
@Serializable data class SettingsResult(val settings: BridgeSettings)
@Serializable data class MachineResult(val machine: MachineInfo)

// -------------------------------------------------------------------------------------- events

object Events {
    const val SESSION_UPDATED = "session.updated"
    const val SESSION_REMOVED = "session.removed"
    const val ITEM_ADDED = "item.added"
    const val ITEM_UPDATED = "item.updated"
    const val ITEM_DELTA = "item.delta"
    const val APPROVAL_REQUESTED = "approval.requested"
    const val APPROVAL_RESOLVED = "approval.resolved"
    const val NOTICE = "notice"
    const val SETTINGS_UPDATED = "settings.updated"
    const val MACHINE_UPDATED = "machine.updated"
}

@Serializable data class SessionUpdatedEvent(val session: Session)
@Serializable data class SessionRemovedEvent(val sessionId: String)
@Serializable data class ItemEvent(val sessionId: String, val item: TranscriptItem)
@Serializable
data class ItemDeltaEvent(
    val sessionId: String,
    val itemId: String,
    /** "text" or "output". */
    val field: String = "text",
    val text: String = "",
)
@Serializable data class ApprovalRequestedEvent(val approval: Approval)
@Serializable
data class ApprovalResolvedEvent(
    val approvalId: String,
    val sessionId: String,
    /** allow | allowAlways | deny | cancelled */
    val decision: String = "cancelled",
    /** phone | local | timeout | cancelled */
    val resolvedBy: String = "cancelled",
)
@Serializable data class SettingsUpdatedEvent(val settings: BridgeSettings)
@Serializable data class MachineUpdatedEvent(val machine: MachineInfo)

// -------------------------------------------------------------------------------------- frames

object Methods {
    const val HELLO = "hello"
    const val PING = "ping"
    const val SESSIONS_LIST = "sessions.list"
    const val SESSION_SUBSCRIBE = "session.subscribe"
    const val SESSION_UNSUBSCRIBE = "session.unsubscribe"
    const val SESSION_HISTORY = "session.history"
    const val SESSION_SEND = "session.send"
    const val SESSION_INTERRUPT = "session.interrupt"
    const val SESSION_START = "session.start"
    const val SESSION_TAKEOVER = "session.takeover"
    const val SESSION_SET_MODE = "session.setMode"
    const val SESSION_SET_MODEL = "session.setModel"
    const val SESSION_STOP = "session.stop"
    const val SESSION_RENAME = "session.rename"
    const val SESSION_SET_EFFORT = "session.setEffort"
    const val SESSION_SET_ULTRACODE = "session.setUltracode"
    const val SESSION_DISCARD_WORKTREE = "session.discardWorktree"
    const val MACHINE_RENAME = "machine.rename"
    const val APPROVAL_RESPOND = "approval.respond"
    const val PROJECTS_LIST = "projects.list"
    const val FS_LIST = "fs.list"
    const val SETTINGS_UPDATE = "settings.update"
    const val HOOKS_INSTALL = "hooks.install"
    const val HOOKS_UNINSTALL = "hooks.uninstall"
}

@Serializable
data class RequestFrame(
    val type: String = "req",
    val id: String,
    val method: String,
    val params: JsonElement = JsonObject(emptyMap()),
)

@Serializable
data class ErrorBody(
    val code: String = "internal",
    val message: String = "",
)

/** Raw incoming frame; decode `result` / `data` with the specific serializer. */
@Serializable
data class IncomingFrame(
    val type: String,
    val id: String? = null,
    val ok: Boolean? = null,
    val result: JsonElement? = null,
    val error: ErrorBody? = null,
    val event: String? = null,
    val seq: WireLong? = null,
    val data: JsonElement? = null,
)

/** Error codes from docs/PROTOCOL.md §2. */
object ErrorCodes {
    const val BAD_REQUEST = "bad_request"
    const val UNAUTHORIZED = "unauthorized"
    const val NOT_FOUND = "not_found"
    const val NOT_CONTROLLABLE = "not_controllable"
    const val UNSUPPORTED = "unsupported"
    const val AGENT_UNAVAILABLE = "agent_unavailable"
    const val CONFLICT = "conflict"
    const val TIMEOUT = "timeout"
    const val INTERNAL = "internal"
}

// -------------------------------------------------------------------------------------- pairing

@Serializable
data class PairDevice(
    val name: String,
    val model: String,
    val platform: String = "android",
    val appVersion: String,
)

@Serializable data class PairRequest(val code: String, val device: PairDevice)
@Serializable data class PairResponse(val token: String, val deviceId: String, val machine: MachineInfo)
@Serializable data class PairError(val error: String = "unknown")

/**
 * `baton://pair?v=1&id=<machineId>&name=<name>&code=<code>&fp=<sha256 hex>&port=22866&hosts=<h1>,<h2>`
 */
data class PairingLink(
    val version: Int,
    val machineId: String,
    val name: String,
    val code: String,
    val fingerprint: String,
    val port: Int,
    val hosts: List<String>,
) {
    companion object {
        fun parse(raw: String): PairingLink? = runCatching {
            val uri = Uri.parse(raw.trim())
            if (uri.scheme != "baton" || uri.host != "pair") return null
            val hosts = uri.getQueryParameter("hosts").orEmpty()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val fp = uri.getQueryParameter("fp").orEmpty().lowercase().replace(":", "")
            val code = uri.getQueryParameter("code").orEmpty()
            val id = uri.getQueryParameter("id").orEmpty()
            if (hosts.isEmpty() || fp.length != 64 || code.isEmpty() || id.isEmpty()) return null
            PairingLink(
                version = uri.getQueryParameter("v")?.toIntOrNull() ?: 1,
                machineId = id,
                // Shown on the review screen and in messages, so made safe to show (no controls, no bidi tricks, ≤ 64).
                name = MachineNames.forDisplay(uri.getQueryParameter("name").orEmpty())
                    .ifEmpty { MachineNames.forDisplay(hosts.first()) },
                code = code,
                fingerprint = fp,
                port = uri.getQueryParameter("port")?.toIntOrNull() ?: DEFAULT_PORT,
                hosts = hosts,
            )
        }.getOrNull()
    }
}
