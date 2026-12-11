package com.homycdev.baton.ui.screens.session

import android.content.ClipData
import android.content.Context
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import com.homycdev.baton.AppContainer
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.ModelOption
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.InFlightRequests
import com.homycdev.baton.ui.components.respondToApproval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Everything the Session screen can ask the computer to do, with the UI side effects (haptics,
 * snackbars, biometric confirmation) in one place.
 *
 * Requests run in [sessionRequestScope], so leaving the screen right after a tap doesn't cancel
 * them; their outcome is shown through [scope] (the screen's composition) while it is alive.
 */
@Stable
internal class SessionActions(
    private val container: AppContainer,
    private val context: Context,
    private val clipboard: Clipboard,
    private val scope: CoroutineScope,
    private val snackbar: SnackbarHostState,
    val machineId: String,
    val sessionId: String,
) {
    /** Navigate to another session (the fork created by Take over / Resume). */
    var openSession: (machineId: String, sessionId: String) -> Unit = { _, _ -> }

    /** Called right before a message is sent, so the transcript scrolls to it. */
    var onUserMessage: () -> Unit = {}

    /** The transcript as it is now (to tell a message's echo from older messages). */
    var currentItems: () -> List<TranscriptItem> = { emptyList() }

    /** Puts text back into the composer (editing a message that couldn't be sent). */
    var restoreDraft: (String) -> Unit = {}

    var stopping by mutableStateOf(false)
        private set

    /** Take over / Resume is on its way; also after the screen was recreated meanwhile (see [deliverTakeovers]). */
    val takingOver: Boolean get() = Takeovers.isRunning(takeoverKey)

    private val takeoverKey = "$machineId/$sessionId"
    var busyApprovals by mutableStateOf(emptySet<String>())
        private set
    var ultracodeBusy by mutableStateOf(false)
        private set
    var discarding by mutableStateOf(false)
        private set

    /** Messages on their way (optimistic bubbles, audit m7). */
    var pending by mutableStateOf<List<PendingMessage>>(emptyList())
        private set

    private var stoppingTimeout: Job? = null
    private var nextPendingId = 1L
    private val sendLock = Mutex()

    private val repository get() = container.repository
    private val haptics get() = container.haptics

    /** Runs [block] in the request scope; [ui] runs afterwards on the screen's scope if it is still alive. */
    private fun <T> request(block: suspend () -> Result<T>, ui: (Result<T>) -> Unit) {
        sessionRequestScope.launch {
            val result = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            if (scope.isActive) scope.launch { ui(result) }
        }
    }

    fun message(text: String, duration: SnackbarDuration = SnackbarDuration.Short) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text, withDismissAction = true, duration = duration)
        }
    }

    private fun fail(e: Throwable) = message(friendlyError(e))

    // ------------------------------------------------------------------------------ messages

    /** Sends [text] right away and shows it as a pending bubble until the computer echoes it. */
    fun send(text: String, nudge: Boolean = false) {
        val message = PendingMessage(
            id = nextPendingId++,
            text = text,
            createdAt = System.currentTimeMillis(),
            state = PendingState.Sending,
            knownUserIds = PendingMessages.userIds(currentItems()),
            nudge = nudge,
        )
        pending = pending + message
        onUserMessage()
        deliver(message)
    }

    private fun deliver(message: PendingMessage) {
        request(
            block = { sendLock.withLock { repository.send(machineId, sessionId, message.text) } },
            ui = { result ->
                result
                    .onSuccess { update(message.id) { it.copy(state = PendingState.Sent, error = null) } }
                    .onFailure { e ->
                        haptics.play(HapticSignature.Alarm)
                        update(message.id) { it.copy(state = PendingState.Failed, error = friendlyError(e)) }
                    }
            },
        )
    }

    private fun update(id: Long, change: (PendingMessage) -> PendingMessage) {
        pending = pending.map { if (it.id == id) change(it) else it }
    }

    fun retryPending(message: PendingMessage) {
        haptics.play(HapticSignature.Press)
        val again = message.copy(state = PendingState.Sending, error = null, knownUserIds = PendingMessages.userIds(currentItems()))
        pending = pending.map { if (it.id == message.id) again else it }
        onUserMessage()
        deliver(again)
    }

    fun editPending(message: PendingMessage) {
        pending = pending.filterNot { it.id == message.id }
        restoreDraft(message.text)
    }

    /** Drops pending bubbles whose message is now in the transcript. */
    fun reconcile(items: List<TranscriptItem>) {
        val next = PendingMessages.reconcile(pending, items)
        if (next !== pending) pending = next
    }

    // ------------------------------------------------------------------------------ turn control

    fun interrupt() {
        haptics.play(HapticSignature.Press)
        stopping = true
        stoppingTimeout?.cancel()
        stoppingTimeout = scope.launch {
            val result = repository.interrupt(machineId, sessionId)
            result.onFailure {
                stopping = false
                fail(it)
            }
            if (result.isSuccess) {
                delay(15_000)
                stopping = false
            }
        }
    }

    /** The session left `running`: the stop (if any) went through. */
    fun clearStopping() {
        stoppingTimeout?.cancel()
        stoppingTimeout = null
        stopping = false
    }

    // ------------------------------------------------------------------------------ settings

    fun setMode(choice: ModeChoice, agentName: String) {
        scope.launch {
            if (choice.fullAuto) {
                val confirmed = SecureConfirm.confirm(
                    context,
                    title = "Switch to ${choice.label}?",
                    subtitle = "$agentName will run commands and change files without asking first.",
                )
                if (!confirmed) return@launch
            }
            haptics.play(HapticSignature.Tick)
            request(block = { repository.setMode(machineId, sessionId, choice.id) }, ui = { r -> r.onFailure(::fail) })
        }
    }

    fun setModel(model: ModelOption) {
        haptics.play(HapticSignature.Tick)
        request(block = { repository.setModel(machineId, sessionId, model.id) }, ui = { r -> r.onFailure(::fail) })
    }

    fun setEffort(effort: String) {
        haptics.play(HapticSignature.Tick)
        request(
            block = { repository.setEffort(machineId, sessionId, effort) },
            ui = { r ->
                r.onSuccess { message("Effort: ${SessionText.effortLabel(effort)} from the next turn") }
                    .onFailure(::fail)
            },
        )
    }

    fun setUltracode(enabled: Boolean) {
        if (ultracodeBusy) return
        ultracodeBusy = true
        request(
            block = { repository.setUltracode(machineId, sessionId, enabled) },
            ui = { r ->
                ultracodeBusy = false
                r.onSuccess {
                    if (enabled) {
                        haptics.play(HapticSignature.Spark)
                        message("Ultracode on: Claude splits big tasks across agents from the next turn. Uses more tokens.", SnackbarDuration.Long)
                    } else {
                        message("Ultracode off")
                    }
                }.onFailure(::fail)
            },
        )
    }

    fun rename(title: String) {
        request(block = { repository.rename(machineId, sessionId, title) }, ui = { r -> r.onFailure(::fail) })
    }

    fun stop() {
        haptics.play(HapticSignature.Press)
        request(
            block = { repository.stop(machineId, sessionId) },
            ui = { r -> r.onSuccess { message("Session stopped") }.onFailure(::fail) },
        )
    }

    /** Fan-out cleanup: stop the run and delete its worktree (and its branch when [deleteBranch]). */
    fun discardWorktree(deleteBranch: Boolean, branch: String) {
        if (discarding) return
        discarding = true
        haptics.play(HapticSignature.Press)
        request(
            block = { repository.discardWorktree(machineId, sessionId, deleteBranch) },
            ui = { r ->
                discarding = false
                r.onSuccess {
                    haptics.play(HapticSignature.Deny)
                    message(if (deleteBranch) "Worktree and branch $branch deleted" else "Worktree deleted · branch $branch kept")
                }.onFailure { e ->
                    // A branch that can't be deleted still loses its worktree: the bridge says why.
                    val code = (e as? BatonException)?.code
                    if (code == ErrorCodes.CONFLICT && !e.message.isNullOrBlank()) message(e.message!!, SnackbarDuration.Long) else fail(e)
                }
            },
        )
    }

    /**
     * Take over an observed session or resume a history one (may fork into a new session id). Runs in
     * [sessionRequestScope] and reports through [deliverTakeovers], so a fork made while the screen is recreated
     * (rotation, a theme or font change) still opens.
     */
    fun takeover() {
        if (!Takeovers.begin(takeoverKey)) return
        haptics.play(HapticSignature.Press)
        val key = takeoverKey
        sessionRequestScope.launch {
            var outcome: Result<String> = Result.failure(IllegalStateException("Couldn't take over the session."))
            try {
                outcome = repository.takeover(machineId, sessionId).map { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outcome = Result.failure(e)
            } finally {
                Takeovers.finish(key, TakeoverOutcome(outcome))
            }
        }
    }

    /** Shows the outcome of Take over / Resume, also one that arrived while the screen was recreated. Run while shown. */
    suspend fun deliverTakeovers() {
        snapshotFlow { Takeovers.outcome(takeoverKey) }.collect {
            val outcome = Takeovers.claim(takeoverKey) ?: return@collect
            Takeovers.clear(takeoverKey)
            outcome.result
                .onSuccess { id ->
                    haptics.play(HapticSignature.Spark)
                    if (id != sessionId) openSession(machineId, id) else message("You're in control now")
                }
                .onFailure(::fail)
        }
    }

    /** The screen left for good: an outcome that still arrives has nobody to show it to. */
    fun forgetTakeover() = Takeovers.clear(takeoverKey)

    fun copy(text: String, label: String, confirmation: String) {
        scope.launch {
            try {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text)))
                haptics.play(HapticSignature.Tick)
                message(confirmation)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                message("Couldn't copy to the clipboard")
            }
        }
    }

    /** Loads the previous page of the transcript; returns when the request is done. */
    suspend fun loadOlder() {
        repository.loadOlder(machineId, sessionId)
    }

    fun reconnect() {
        haptics.play(HapticSignature.Tick)
        repository.reconnectAll()
    }

    // ------------------------------------------------------------------------------ approvals

    fun respond(entry: ApprovalEntry, decision: String, message: String?, answers: Map<String, String>?) {
        if (entry.key in busyApprovals) return
        busyApprovals = busyApprovals + entry.key
        request(
            block = { respondToApproval(context, container, entry, decision, message, answers) },
            ui = { result ->
                // On success the key stays busy until the approval leaves the list (see [retainBusy]),
                // so the card doesn't flash back for a frame.
                result.onFailure { e ->
                    busyApprovals = busyApprovals - entry.key
                    when ((e as? BatonException)?.code) {
                        "cancelled" -> Unit
                        ErrorCodes.NOT_FOUND -> this@SessionActions.message("Already answered on the computer, or it expired.")
                        else -> fail(e)
                    }
                }
            },
        )
    }

    /** Forget in-flight markers for approvals that are no longer pending. */
    fun retainBusy(pendingKeys: Set<String>) {
        if (busyApprovals.isEmpty()) return
        val kept = busyApprovals.filterTo(HashSet()) { it in pendingKeys }
        if (kept.size != busyApprovals.size) busyApprovals = kept
    }
}

/** How Take over / Resume ended: the id of the session in control now (the fork, or the same one), or why not. */
internal class TakeoverOutcome(val result: Result<String>)

/** Take over / Resume requests in flight, per session ("machineId/sessionId"); see [SessionActions.takeover]. */
internal val Takeovers = InFlightRequests<TakeoverOutcome>()
