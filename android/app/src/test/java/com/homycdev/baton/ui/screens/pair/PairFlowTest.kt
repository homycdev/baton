package com.homycdev.baton.ui.screens.pair

import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.repo.PairedMachine
import com.homycdev.baton.data.settings.AppSettings
import com.homycdev.baton.data.settings.AppSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.ConnectException

class PairFlowTest {

    private val link = PairingLink(
        version = 1, machineId = "m_1", name = "Studio", code = "ABCD-1234", fingerprint = "ab".repeat(32),
        port = 22866, hosts = listOf("192.168.1.20", "studio.local"),
    )
    private val paired = PairedMachine(
        id = "m_1", name = "Studio", hosts = link.hosts, port = 22866, fingerprint = link.fingerprint,
        token = "t", deviceId = "dev_1", pairedAt = 1,
    )

    @Test
    fun aFailedPairingKeepsTheDemo() {
        val settings = FakeSettings(AppSettings(demoMode = true, onboardingDone = true))
        val repo = FakeRepo(Result.failure(BatonException("unreachable", "Couldn't reach 192.168.1.20.")))
        val flow = PairFlow(repo, settings, CoroutineScope(Dispatchers.Unconfined))
        flow.pairLink(link)
        assertTrue(flow.phase.value is PairPhase.Failed)
        assertTrue("demo mode survives a failed attempt", settings.settings.value.demoMode)
        flow.reset()
        assertTrue(settings.settings.value.demoMode)
    }

    @Test
    fun aSuccessfulPairingLeavesTheDemoAndFinishesOnboarding() {
        val settings = FakeSettings(AppSettings(demoMode = true, onboardingDone = false))
        val flow = PairFlow(FakeRepo(Result.success(paired)), settings, CoroutineScope(Dispatchers.Unconfined))
        flow.pairLink(link)
        assertEquals(PairPhase.Success(paired), flow.phase.value)
        assertFalse(settings.settings.value.demoMode)
        assertTrue(settings.settings.value.onboardingDone)
    }

    @Test
    fun linksFromOutsideAreReviewedBeforeAnythingIsSent() {
        val repo = FakeRepo(Result.success(paired))
        val flow = PairFlow(repo, FakeSettings(AppSettings()), CoroutineScope(Dispatchers.Unconfined))
        flow.review(link, external = true)
        assertEquals(PairPhase.ReviewLink(link, external = true), flow.phase.value)
        assertEquals(0, repo.pairCalls)
        flow.confirmLink()
        assertEquals(1, repo.pairCalls)
        assertTrue(flow.phase.value is PairPhase.Success)
        // Confirming again does nothing once the review is over.
        flow.confirmLink()
        assertEquals(1, repo.pairCalls)
    }

    @Test
    fun cancellingAReviewSendsNothing() {
        val repo = FakeRepo(Result.success(paired))
        val flow = PairFlow(repo, FakeSettings(AppSettings(demoMode = true)), CoroutineScope(Dispatchers.Unconfined))
        flow.review(link, external = true)
        flow.reset()
        assertEquals(PairPhase.Idle, flow.phase.value)
        assertEquals(0, repo.pairCalls)
    }

    @Test
    fun anOfflinePhoneIsToldSo() {
        val flow = PairFlow(
            FakeRepo(Result.failure(ConnectException("connect failed"))),
            FakeSettings(AppSettings()),
            CoroutineScope(Dispatchers.Unconfined),
            phoneOnline = { false },
        )
        flow.pairLink(link)
        val failed = flow.phase.value as PairPhase.Failed
        assertEquals(PairProblemKind.PhoneOffline, failed.problem.kind)
    }

    // ------------------------------------------------------------------------------- fakes

    private class FakeRepo(private val result: Result<PairedMachine>) : BatonRepository by unsupported() {
        var pairCalls = 0
        override suspend fun pair(link: PairingLink): Result<PairedMachine> {
            pairCalls++
            return result
        }
    }

    private class FakeSettings(initial: AppSettings) : AppSettingsStore {
        private val state = MutableStateFlow(initial)
        override val settings: StateFlow<AppSettings> = state
        override val ready: StateFlow<Boolean> = MutableStateFlow(true)
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            state.value = transform(state.value)
        }
    }

    private companion object {
        /** Every repository call the flow shouldn't make fails loudly (and new interface members need no changes here). */
        fun unsupported(): BatonRepository = Proxy.newProxyInstance(
            BatonRepository::class.java.classLoader,
            arrayOf(BatonRepository::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as BatonRepository
    }
}
