package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.FsListResult
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.protocol.TranscriptItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import com.homycdev.baton.data.protocol.Agent

/*
 * The contract between the data layer and the UI. UI code depends only on this file, the protocol
 * models and AppSettings. Implemented by BatonRepositoryImpl.
 */

/** A computer paired with this phone (persisted; token kept encrypted at rest). */
data class PairedMachine(
    val id: String,
    val name: String,
    val hosts: List<String>,
    val port: Int,
    /** SHA-256 of the bridge's DER certificate, lowercase hex. */
    val fingerprint: String,
    val token: String,
    val deviceId: String,
    val pairedAt: Long,
    val lastHost: String? = null,
    val os: OsKind? = null,
    /**
     * Addresses the bridge reported after pairing (MachineInfo.hosts, e.g. Tailscale turned on
     * later), tried after [hosts]. Kept apart so learning never pushes out what pairing saved.
     */
    val learnedHosts: List<String> = emptyList(),
)

enum class LinkState { Connecting, Online, Offline, Unauthorized, Error }

data class MachineState(
    val machine: PairedMachine,
    val link: LinkState,
    /** From the last successful hello; kept while offline. */
    val info: MachineInfo? = null,
    val settings: BridgeSettings? = null,
    val latencyMs: Long? = null,
    /** Last time the link was online (epoch ms). */
    val lastSeen: Long? = null,
    val activeHost: String? = null,
    val error: String? = null,
    /**
     * The computer was renamed on this phone while it was offline; the name is sent to it (`machine.rename`) when it
     * is back. [displayName] already shows the new name.
     */
    val nameSyncPending: Boolean = false,
) {
    val id: String get() = machine.id
    val displayName: String get() = machine.name
    val online: Boolean get() = link == LinkState.Online
}

data class SessionEntry(
    val machineId: String,
    val machineName: String,
    val session: Session,
    /** Machine link is online (otherwise the session state is stale). */
    val online: Boolean,
    /**
     * A turn finished (status went running → idle/error) after the user last opened this session.
     * Cleared by [BatonRepository.markSeen]. Drives the "Done · 2m ago" triage state.
     */
    val unread: Boolean = false,
) {
    /** Globally unique key across machines. */
    val key: String get() = "$machineId/${session.id}"
}

/** One target of a fan-out: a computer, an agent and a folder (PROTOCOL §6). */
data class FanOutTarget(
    val machineId: String,
    val agent: Agent,
    val cwd: String,
    val model: String? = null,
    val mode: String? = null,
    val effort: String? = null,
    val ultracode: Boolean = false,
)

/** What happened to one fan-out target: the started session, or why it didn't start. */
data class FanOutRun(val target: FanOutTarget, val session: Session?, val error: String?)

data class FanOutResult(val groupId: String, val runs: List<FanOutRun>) {
    val started: List<FanOutRun> get() = runs.filter { it.session != null }
}

data class ApprovalEntry(
    val machineId: String,
    val machineName: String,
    val approval: Approval,
    val session: Session?,
) {
    val key: String get() = "$machineId/${approval.id}"
}

data class InboxEntry(
    val machineId: String,
    val machineName: String,
    val notice: Notice,
    val read: Boolean,
) {
    /** Unique across machines; what [BatonRepository.markInboxRead] takes. */
    val key: String get() = "$machineId/${notice.id}"
}

data class TranscriptState(
    val loading: Boolean = true,
    /** Oldest → newest. */
    val items: List<TranscriptItem> = emptyList(),
    val hasMore: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    /**
     * Why the last attempt to load earlier items ([BatonRepository.loadOlder]) failed, e.g. "Studio is offline.";
     * null while none failed. Cleared when the next attempt starts and when the transcript reloads.
     */
    val olderError: String? = null,
    /**
     * Non-null while [items] are a copy saved on this phone (at this time, phone clock) that the computer hasn't
     * refreshed yet: it is offline or still answering. Live data replaces the copy as soon as it arrives.
     */
    val savedAt: Long? = null,
)

/** One-shot events for haptics, snackbars and notifications. */
sealed interface RepoEvent {
    data class ApprovalRequested(val entry: ApprovalEntry) : RepoEvent
    data class ApprovalResolved(
        val machineId: String,
        val approvalId: String,
        val decision: String,
        val resolvedBy: String,
    ) : RepoEvent {
        companion object {
            /**
             * Client-side [decision] and [resolvedBy]: the request is no longer pending, but this phone can't know how it
             * ended. It was settled while the phone was disconnected (the next hello no longer lists it), or the
             * computer answered `not_found` ("already answered or expired"). Never shown as the agent withdrawing it.
             */
            const val UNKNOWN = "unknown"
        }
    }
    data class NoticeReceived(val machineId: String, val machineName: String, val notice: Notice) : RepoEvent
    data class LinkChanged(val machineId: String, val machineName: String, val from: LinkState, val to: LinkState) : RepoEvent
    /** Throttled (≤ 1 per 90 ms per session) while assistant text streams into a watched session. */
    data class StreamingTick(val machineId: String, val sessionId: String) : RepoEvent
    data class SessionStatusChanged(val entry: SessionEntry, val previous: Session?) : RepoEvent
    /** The computer was forgotten on this phone: drop what is kept about it. */
    data class MachineForgotten(val machineId: String) : RepoEvent

    /**
     * The computer revoked this phone: its chats, notices and answered requests kept on this phone were deleted (the
     * pairing stays, to pair again or forget). Drop what else is kept about it.
     */
    data class MachineDataDeleted(val machineId: String) : RepoEvent
}

class BatonException(val code: String, message: String) : Exception(message) {
    companion object {
        /**
         * Client-side code (not a bridge error): [BatonRepository.renameMachine] saved the name on this phone only,
         * because the computer is offline (sent when it's back) or its bridge is too old. Not an error for the user:
         * show the message as information.
         */
        const val SAVED_ON_PHONE = "saved_on_phone"

        /**
         * Client-side code: a pairing would give a computer that is already paired a different certificate. Baton never
         * swaps a paired computer's certificate (a pairing code or link from someone else could name any computer's
         * id); the user forgets the computer first, then pairs again.
         */
        const val ALREADY_PAIRED = "already_paired"
    }
}

interface BatonRepository {
    val machines: StateFlow<List<MachineState>>

    /** All sessions on all machines, newest activity first. */
    val sessions: StateFlow<List<SessionEntry>>

    /** Pending approvals on all online machines, oldest first. */
    val approvals: StateFlow<List<ApprovalEntry>>

    /**
     * Notices (newest first) with their read state, kept on this phone across restarts (the newest 500, none older
     * than 30 days; a forgotten computer's notices go with it).
     */
    val inbox: StateFlow<List<InboxEntry>>

    val events: SharedFlow<RepoEvent>

    fun session(machineId: String, sessionId: String): Flow<SessionEntry?>

    /**
     * Live transcript. Collecting subscribes (`session.subscribe`); when the last collector stops
     * (after a 5 s grace period) it unsubscribes. Survives reconnects (re-subscribes and reloads).
     * Until the computer answers (or while it is offline) it shows the copy saved on this phone when the session was
     * last open, if any ([TranscriptState.savedAt]).
     */
    fun transcript(machineId: String, sessionId: String): Flow<TranscriptState>

    /** Loads the page before the oldest loaded item; a failure shows as [TranscriptState.olderError]. */
    suspend fun loadOlder(machineId: String, sessionId: String)

    suspend fun send(machineId: String, sessionId: String, text: String): Result<Unit>
    suspend fun interrupt(machineId: String, sessionId: String): Result<Unit>
    suspend fun startSession(machineId: String, params: StartParams): Result<Session>
    suspend fun takeover(machineId: String, sessionId: String): Result<Session>
    suspend fun setMode(machineId: String, sessionId: String, mode: String): Result<Unit>
    suspend fun setModel(machineId: String, sessionId: String, model: String): Result<Unit>

    /** Change the reasoning effort (needs `capabilities.setEffort`); applies from the next turn. */
    suspend fun setEffort(machineId: String, sessionId: String, effort: String): Result<Unit>

    /** Turn Claude's multi-agent orchestration ("ultracode") on or off (needs `capabilities.ultracode`). */
    suspend fun setUltracode(machineId: String, sessionId: String, enabled: Boolean): Result<Unit>

    /**
     * Fan-out cleanup (PROTOCOL §6): stop the run, remove its worktree and, if [deleteBranch], its branch. Destructive:
     * the UI confirms first.
     */
    suspend fun discardWorktree(machineId: String, sessionId: String, deleteBranch: Boolean): Result<Unit>

    /**
     * Fan-out (PROTOCOL §6): start [prompt] on every target as one group. When [isolate] is on, runs that share a folder on
     * one computer each get their own git worktree. Never fails as a whole once started: each run reports its own error.
     * The runs are ordinary sessions with `group` set; [fanOutGroups] assembles them (also across computers).
     */
    suspend fun startFanOut(prompt: String, targets: List<FanOutTarget>, isolate: Boolean): Result<FanOutResult>
    suspend fun stop(machineId: String, sessionId: String): Result<Unit>
    suspend fun rename(machineId: String, sessionId: String, title: String): Result<Unit>

    suspend fun respond(
        machineId: String,
        approvalId: String,
        decision: String,
        message: String? = null,
        answers: Map<String, String>? = null,
    ): Result<Unit>

    suspend fun projects(machineId: String): Result<List<Project>>
    suspend fun listDir(machineId: String, path: String? = null): Result<FsListResult>
    suspend fun setAwayMode(machineId: String, mode: AwayMode): Result<BridgeSettings>

    /**
     * Opt-in "Codex terminal control" for a computer (BridgeSettings.codexSharedServer). Explain the
     * trade-offs before enabling (new `codex` terminal sessions attach to the bridge's shared server).
     */
    suspend fun setCodexSharedServer(machineId: String, enabled: Boolean): Result<BridgeSettings>

    /**
     * Turn "Approve from phone" on/off for a computer: installs/removes Baton's Claude Code hooks
     * there (`hooks.install` / `hooks.uninstall`). Only on explicit user action with an explanation.
     */
    suspend fun setHooksInstalled(machineId: String, installed: Boolean): Result<MachineInfo>

    /**
     * Pair from a scanned QR / deep link. Fails with [BatonException.ALREADY_PAIRED] before anything is sent when the
     * link names a computer that is paired with a different certificate, and when the computer that answers isn't the
     * one the link names.
     */
    suspend fun pair(link: PairingLink): Result<PairedMachine>

    /**
     * The computer paired with this phone under [machineId], if any: always the real pairings, also during the demo.
     * A pairing link names its computer, so the review screen can say that it would pair that one again.
     */
    fun pairedComputer(machineId: String): PairedMachine? = null

    /** Manual pairing step 1: connect and return the certificate fingerprint for the user to confirm. */
    suspend fun probeFingerprint(host: String, port: Int): Result<String>

    /**
     * Manual pairing step 2 (after the user confirmed [fingerprint]). Fails with [BatonException.ALREADY_PAIRED] when the
     * computer that answers is already paired with a different certificate.
     */
    suspend fun pairManual(host: String, port: Int, code: String, fingerprint: String): Result<PairedMachine>

    /**
     * Renames a computer for every phone (`machine.rename`; the name is cleaned like the bridge does, ≤ 64
     * characters). An empty name restores the computer's host name. While the computer is offline the name is kept
     * on this phone and sent when it's back ([MachineState.nameSyncPending]); the result is then a failure with code
     * [BatonException.SAVED_ON_PHONE] whose message says so: show it as information. The same code (without a later
     * send) when the computer's bridge is too old to rename. Other failures: unknown computer, or the bridge refused.
     */
    suspend fun renameMachine(machineId: String, name: String): Result<Unit>
    suspend fun forgetMachine(machineId: String)

    /** Reconnect every machine now (pull-to-refresh, network regained). */
    fun reconnectAll()

    /** Marks every notice read. */
    fun markInboxRead()

    /** Marks these notices ([InboxEntry.key]) read; the others keep their state. */
    fun markInboxRead(keys: Collection<String>)

    /** The user is looking at this session now (clears [SessionEntry.unread]); call while it is open. */
    fun markSeen(machineId: String, sessionId: String)

    /** Start/stop all network activity (driven by app visibility + background-connection setting). */
    fun setActive(active: Boolean)
}
