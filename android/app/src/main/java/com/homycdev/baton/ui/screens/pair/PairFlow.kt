package com.homycdev.baton.ui.screens.pair

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.repo.trustsCertificate
import com.homycdev.baton.data.settings.AppSettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Where a pairing attempt is. */
internal sealed interface PairPhase {
    data object Idle : PairPhase

    /**
     * A pairing link that didn't come from Baton's own scanner (another app, a web page, a pasted link): the user
     * checks the computer, its address and its fingerprint before anything is sent. [known]: the link names a computer
     * this phone already paired.
     */
    data class ReviewLink(val link: PairingLink, val external: Boolean, val known: KnownComputer? = null) : PairPhase

    /** Manual step 1: connecting to read the certificate fingerprint. */
    data class Probing(val host: String, val port: Int) : PairPhase

    /** Manual step 2: the user compares [fingerprint] with the one the computer shows. */
    data class Confirm(val host: String, val port: Int, val code: String, val fingerprint: String) : PairPhase

    data class Pairing(val name: String?, val host: String?) : PairPhase

    data class Success(val machine: PairedMachine) : PairPhase

    data class Failed(val problem: PairProblem, val manual: Boolean) : PairPhase
}

/**
 * The computer a pairing link names is already paired with this phone, as [name]. With [sameCertificate] pairing again
 * updates it in place (new addresses, a new sign-in); otherwise Baton refuses: it never swaps the certificate of a
 * paired computer (see [com.homycdev.baton.data.repo.BatonException.ALREADY_PAIRED]).
 */
internal data class KnownComputer(val name: String, val sameCertificate: Boolean)

/**
 * One pairing attempt, kept outside the composition so rotating the phone neither cancels an
 * in-flight pairing nor re-sends a one-time code.
 *
 * Pairing always talks to real computers (the repository routes it there even during the demo), so demo mode stays
 * as it is until a pairing succeeds: a failed or cancelled attempt changes nothing.
 */
internal class PairFlow(
    private val repo: BatonRepository,
    private val settings: AppSettingsStore,
    private val scope: CoroutineScope,
    /** Whether the phone has a network right now (an offline phone gets "This phone is offline", not network tips). */
    private val phoneOnline: () -> Boolean = { true },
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

    /** Show a link for review first: everything that isn't a scan with Baton's own scanner. */
    fun review(link: PairingLink, external: Boolean) {
        job?.cancel()
        lastAttempt = null
        val known = repo.pairedComputer(link.machineId)?.let { KnownComputer(it.name, it.trustsCertificate(link.fingerprint)) }
        _phase.value = PairPhase.ReviewLink(link, external, known)
    }

    /** The user checked the reviewed link: pair with it. */
    fun confirmLink() {
        val review = _phase.value as? PairPhase.ReviewLink ?: return
        pairLink(review.link)
    }

    fun pairLink(link: PairingLink) {
        lastAttempt = { pairLink(link) }
        val host = link.hosts.firstOrNull()
        launchStep(manual = false, host = host) {
            _phase.value = PairPhase.Pairing(link.name, host)
            repo.pair(link).fold(
                onSuccess = { succeed(it) },
                onFailure = { failed(it, host, manual = false) },
            )
        }
    }

    fun probe(host: String, port: Int, code: String) {
        lastAttempt = { probe(host, port, code) }
        launchStep(manual = true, host = host) {
            _phase.value = PairPhase.Probing(host, port)
            repo.probeFingerprint(host, port).fold(
                onSuccess = { PairPhase.Confirm(host, port, code, it) },
                onFailure = { failed(it, host, manual = true) },
            )
        }
    }

    fun confirmFingerprint() {
        val confirm = _phase.value as? PairPhase.Confirm ?: return
        launchStep(manual = true, host = confirm.host) {
            _phase.value = PairPhase.Pairing(null, confirm.host)
            repo.pairManual(confirm.host, confirm.port, confirm.code, confirm.fingerprint).fold(
                onSuccess = { succeed(it) },
                onFailure = { failed(it, confirm.host, manual = true) },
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

    private fun failed(error: Throwable, host: String?, manual: Boolean): PairPhase =
        PairPhase.Failed(describePairingError(error, host, phoneOffline = !phoneOnline()), manual)

    private fun launchStep(manual: Boolean, host: String?, block: suspend () -> PairPhase) {
        job?.cancel()
        job = scope.launch {
            _phase.value = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e, host, manual)
            }
        }
    }

    /**
     * Pairing a computer finishes onboarding (the onboarding "Pair a computer" path ends here) and leaves demo mode,
     * so the new computer shows up instead of the samples. Only now: a failed attempt keeps the demo.
     */
    private suspend fun succeed(machine: PairedMachine): PairPhase {
        settings.update { if (it.onboardingDone && !it.demoMode) it else it.copy(onboardingDone = true, demoMode = false) }
        return PairPhase.Success(machine)
    }
}

/** Holds the pairing flows of open Pair screens (keyed per screen instance). */
internal class PairFlows : ViewModel() {
    private val flows = HashMap<String, PairFlow>()

    fun get(id: String, repo: BatonRepository, settings: AppSettingsStore, phoneOnline: () -> Boolean = { true }): PairFlow =
        flows.getOrPut(id) {
            val parent = viewModelScope.coroutineContext[Job]
            PairFlow(repo, settings, CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(parent)), phoneOnline)
        }

    fun release(id: String) {
        flows.remove(id)?.close()
    }
}
