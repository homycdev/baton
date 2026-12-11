package com.homycdev.baton.ui.screens.session

import android.content.ClipData
import android.content.Context
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import com.homycdev.baton.AppContainer
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.ModelOption
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.security.SecureConfirm
import com.homycdev.baton.ui.components.respondToApproval
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Everything the Session screen can ask the computer to do, with the UI side effects (haptics,
 * snackbars, biometric confirmation) in one place. Runs in the screen's composition scope.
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

    var sending by mutableStateOf(false)
        private set
    var stopping by mutableStateOf(false)
        private set
    var takingOver by mutableStateOf(false)
        private set
    var busyApprovals by mutableStateOf(emptySet<String>())
        private set

    private var stoppingTimeout: Job? = null

    private val repository get() = container.repository
    private val haptics get() = container.haptics

    fun message(text: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text, withDismissAction = true, duration = SnackbarDuration.Short)
        }
    }

    private fun fail(e: Throwable) = message(friendlyError(e))

    fun send(text: String, restore: (String) -> Unit) {
        if (sending) return
        sending = true
        onUserMessage()
        scope.launch {
            val result = repository.send(machineId, sessionId, text)
            sending = false
            result.onFailure {
                restore(text)
                fail(it)
            }
        }
    }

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
            repository.setMode(machineId, sessionId, choice.id).onFailure(::fail)
        }
    }

    fun setModel(model: ModelOption) {
        haptics.play(HapticSignature.Tick)
        scope.launch { repository.setModel(machineId, sessionId, model.id).onFailure(::fail) }
    }

    fun rename(title: String) {
        scope.launch { repository.rename(machineId, sessionId, title).onFailure(::fail) }
    }

    fun stop() {
        haptics.play(HapticSignature.Press)
        scope.launch {
            repository.stop(machineId, sessionId)
                .onSuccess { message("Session stopped") }
                .onFailure(::fail)
        }
    }

    /** Take over an observed session or resume a history one (may fork into a new session id). */
    fun takeover() {
        if (takingOver) return
        takingOver = true
        haptics.play(HapticSignature.Press)
        scope.launch {
            val result = repository.takeover(machineId, sessionId)
            takingOver = false
            result
                .onSuccess { session ->
                    haptics.play(HapticSignature.Spark)
                    if (session.id != sessionId) openSession(machineId, session.id) else message("You're in control now")
                }
                .onFailure(::fail)
        }
    }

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

    private var loadingOlder: Job? = null

    fun loadOlder() {
        if (loadingOlder?.isActive == true) return
        loadingOlder = scope.launch {
            try {
                repository.loadOlder(machineId, sessionId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun reconnect() {
        haptics.play(HapticSignature.Tick)
        repository.reconnectAll()
    }

    fun respond(entry: ApprovalEntry, decision: String, message: String?, answers: Map<String, String>?) {
        if (entry.key in busyApprovals) return
        busyApprovals = busyApprovals + entry.key
        scope.launch {
            val result = respondToApproval(context, container, entry, decision, message, answers)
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
        }
    }

    /** Forget in-flight markers for approvals that are no longer pending. */
    fun retainBusy(pending: Set<String>) {
        if (busyApprovals.isEmpty()) return
        val kept = busyApprovals.filterTo(HashSet()) { it in pending }
        if (kept.size != busyApprovals.size) busyApprovals = kept
    }
}
