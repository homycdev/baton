package com.homycdev.baton.ui.screens.pair

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.settings.AppSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where a pairing attempt is. */
internal sealed interface PairPhase {
    data object Idle : PairPhase

    /** Manual step 1: connecting to read the certificate fingerprint. */
    data class Probing(val host: String, val port: Int) : PairPhase

    /** Manual step 2: the user compares [fingerprint] with the one the computer shows. */
    data class Confirm(val host: String, val port: Int, val code: String, val fingerprint: String) : PairPhase

    data class Pairing(val name: String?, val host: String?) : PairPhase

    data class Success(val machine: PairedMachine) : PairPhase

    data class Failed(val problem: PairProblem, val manual: Boolean) : PairPhase
}

/**
 * One pairing attempt, kept outside the composition so rotating the phone neither cancels an
 * in-flight pairing nor re-sends a one-time code.
 */
internal class PairFlow(
    private val repo: BatonRepository,
    private val settings: AppSettingsStore,
    private val scope: CoroutineScope,
) {
    private val _phase = MutableStateFlow<PairPhase>(PairPhase.Idle)
    val phase: StateFlow<PairPhase> = _phase.asStateFlow()

    /** The screen's initial deep link has been handled (survives rotation with this object). */
    var initialLinkHandled = false

    /** The last phase the screen reacted to (haptics), so rotation doesn't replay it. */
    var announced: PairPhase? = null

    /** Set once the screen called onDone for a success. */
    var finished = false

    private var job: Job? = null
    private var lastAttempt: (() -> Unit)? = null

    /** Re-runs the last scan/link or manual probe (after a network problem). */
    fun retry() {
        lastAttempt?.invoke() ?: reset()
    }

    fun pairLink(link: PairingLink) {
        lastAttempt = { pairLink(link) }
        val host = link.hosts.firstOrNull()
        launchStep(manual = false, host = host) {
            prepareForRealPairing()
            _phase.value = PairPhase.Pairing(link.name, host)
            repo.pair(link).fold(
                onSuccess = { succeed(it) },
                onFailure = { PairPhase.Failed(describePairingError(it, host), manual = false) },
            )
        }
    }

    fun probe(host: String, port: Int, code: String) {
        lastAttempt = { probe(host, port, code) }
        launchStep(manual = true, host = host) {
            prepareForRealPairing()
            _phase.value = PairPhase.Probing(host, port)
            repo.probeFingerprint(host, port).fold(
                onSuccess = { PairPhase.Confirm(host, port, code, it) },
                onFailure = { PairPhase.Failed(describePairingError(it, host), manual = true) },
            )
        }
    }

    fun confirmFingerprint() {
        val confirm = _phase.value as? PairPhase.Confirm ?: return
        launchStep(manual = true, host = confirm.host) {
            _phase.value = PairPhase.Pairing(null, confirm.host)
            repo.pairManual(confirm.host, confirm.port, confirm.code, confirm.fingerprint).fold(
                onSuccess = { succeed(it) },
                onFailure = { PairPhase.Failed(describePairingError(it, confirm.host), manual = true) },
            )
        }
    }

    fun fail(problem: PairProblem, manual: Boolean) {
        job?.cancel()
        _phase.value = PairPhase.Failed(problem, manual)
    }

    fun reset() {
        job?.cancel()
        _phase.value = PairPhase.Idle
    }

    fun close() {
        scope.cancel()
    }

    private fun launchStep(manual: Boolean, host: String?, block: suspend () -> PairPhase) {
        job?.cancel()
        job = scope.launch {
            _phase.value = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PairPhase.Failed(describePairingError(e, host), manual)
            }
        }
    }

    private suspend fun succeed(machine: PairedMachine): PairPhase {
        // Pairing a computer finishes onboarding (the onboarding "Pair a computer" path ends here).
        settings.update { if (it.onboardingDone) it else it.copy(onboardingDone = true) }
        return PairPhase.Success(machine)
    }

    /**
     * Pairing a real computer leaves demo mode, so the new computer shows up instead of samples.
     * The repository swaps to the real computers just after the setting changes: wait for that
     * (bounded) so the pairing call never reaches the demo data.
     */
    private suspend fun prepareForRealPairing() {
        if (!settings.settings.value.demoMode) return
        val demoMachines = repo.machines.value
        settings.update { it.copy(demoMode = false) }
        withTimeoutOrNull(2_000) { settings.settings.first { !it.demoMode } }
        if (demoMachines.isNotEmpty()) {
            withTimeoutOrNull(1_500) { repo.machines.first { it != demoMachines } }
        } else {
            delay(250)
        }
    }
}

/** Holds the pairing flows of open Pair screens (keyed per screen instance). */
internal class PairFlows : ViewModel() {
    private val flows = HashMap<String, PairFlow>()

    fun get(id: String, repo: BatonRepository, settings: AppSettingsStore): PairFlow = flows.getOrPut(id) {
        val parent = viewModelScope.coroutineContext[Job]
        PairFlow(repo, settings, CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(parent)))
    }

    fun release(id: String) {
        flows.remove(id)?.close()
    }
}
