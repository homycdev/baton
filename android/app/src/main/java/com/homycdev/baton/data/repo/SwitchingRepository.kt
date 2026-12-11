package com.homycdev.baton.data.repo

import android.util.Log
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.FsListResult
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The repository the UI sees: the demo repository while [AppSettings.demoMode] is on, the real one
 * otherwise. Flows follow the current delegate; one-shot calls go to whichever is current. The real
 * repository is suspended (no sockets) during the demo; the demo is discarded when it ends.
 */
internal class SwitchingRepository(
    private val real: BatonRepositoryImpl,
    settings: StateFlow<AppSettings>,
    settingsLoaded: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val demoFactory: (CoroutineScope) -> BatonRepository,
) : BatonRepository {

    private val lock = Any()
    private var demo: BatonRepository? = null
    private var demoScope: CoroutineScope? = null
    private var active = true
    private val current = MutableStateFlow<BatonRepository>(real)

    override val machines: StateFlow<List<MachineState>> =
        current.flatMapLatest { it.machines }.stateIn(scope, SharingStarted.Eagerly, real.machines.value)
    override val sessions: StateFlow<List<SessionEntry>> =
        current.flatMapLatest { it.sessions }.stateIn(scope, SharingStarted.Eagerly, real.sessions.value)
    override val approvals: StateFlow<List<ApprovalEntry>> =
        current.flatMapLatest { it.approvals }.stateIn(scope, SharingStarted.Eagerly, real.approvals.value)
    override val inbox: StateFlow<List<InboxEntry>> =
        current.flatMapLatest { it.inbox }.stateIn(scope, SharingStarted.Eagerly, real.inbox.value)
    override val events: SharedFlow<RepoEvent> =
        current.flatMapLatest { it.events }.shareIn(scope, SharingStarted.Eagerly)

    init {
        scope.launch(Dispatchers.Default) {
            settingsLoaded.first { it }
            settings.map { it.demoMode }.distinctUntilChanged().collect { demoMode -> switchTo(demoMode) }
        }
    }

    private fun switchTo(demoMode: Boolean) {
        val target: BatonRepository
        val retired: CoroutineScope?
        synchronized(lock) {
            if (demoMode) {
                target = demo ?: createDemo() ?: real
                retired = null
            } else {
                target = real
                retired = demoScope
                demo = null
                demoScope = null
            }
            if (target !== real) target.setActive(active)
        }
        real.setSuspended(target !== real)
        current.value = target
        retired?.cancel()
    }

    /** Called with [lock] held. Null (stay on the real repository) if the demo can't be built. */
    private fun createDemo(): BatonRepository? {
        val child = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)
        return try {
            demoFactory(child).also {
                demo = it
                demoScope = child
            }
        } catch (e: Exception) {
            Log.e(TAG, "Demo mode is unavailable", e)
            child.cancel()
            null
        } catch (e: NotImplementedError) {
            Log.e(TAG, "Demo mode is unavailable in this build", e)
            child.cancel()
            null
        }
    }

    private val delegate: BatonRepository get() = current.value

    override fun session(machineId: String, sessionId: String): Flow<SessionEntry?> =
        current.flatMapLatest { it.session(machineId, sessionId) }

    override fun transcript(machineId: String, sessionId: String): Flow<TranscriptState> =
        current.flatMapLatest { it.transcript(machineId, sessionId) }

    override suspend fun loadOlder(machineId: String, sessionId: String) = delegate.loadOlder(machineId, sessionId)

    override suspend fun send(machineId: String, sessionId: String, text: String): Result<Unit> =
        delegate.send(machineId, sessionId, text)

    override suspend fun interrupt(machineId: String, sessionId: String): Result<Unit> =
        delegate.interrupt(machineId, sessionId)

    override suspend fun startSession(machineId: String, params: StartParams): Result<Session> =
        delegate.startSession(machineId, params)

    override suspend fun takeover(machineId: String, sessionId: String): Result<Session> =
        delegate.takeover(machineId, sessionId)

    override suspend fun setMode(machineId: String, sessionId: String, mode: String): Result<Unit> =
        delegate.setMode(machineId, sessionId, mode)

    override suspend fun setModel(machineId: String, sessionId: String, model: String): Result<Unit> =
        delegate.setModel(machineId, sessionId, model)

    override suspend fun setEffort(machineId: String, sessionId: String, effort: String): Result<Unit> =
        delegate.setEffort(machineId, sessionId, effort)

    override suspend fun setUltracode(machineId: String, sessionId: String, enabled: Boolean): Result<Unit> =
        delegate.setUltracode(machineId, sessionId, enabled)

    override suspend fun discardWorktree(machineId: String, sessionId: String, deleteBranch: Boolean): Result<Unit> =
        delegate.discardWorktree(machineId, sessionId, deleteBranch)

    override suspend fun startFanOut(prompt: String, targets: List<FanOutTarget>, isolate: Boolean): Result<FanOutResult> =
        delegate.startFanOut(prompt, targets, isolate)

    override suspend fun stop(machineId: String, sessionId: String): Result<Unit> =
        delegate.stop(machineId, sessionId)

    override suspend fun rename(machineId: String, sessionId: String, title: String): Result<Unit> =
        delegate.rename(machineId, sessionId, title)

    override suspend fun respond(
        machineId: String,
        approvalId: String,
        decision: String,
        message: String?,
        answers: Map<String, String>?,
    ): Result<Unit> = delegate.respond(machineId, approvalId, decision, message, answers)

    override suspend fun projects(machineId: String): Result<List<Project>> = delegate.projects(machineId)

    override suspend fun listDir(machineId: String, path: String?): Result<FsListResult> =
        delegate.listDir(machineId, path)

    override suspend fun setAwayMode(machineId: String, mode: AwayMode): Result<BridgeSettings> =
        delegate.setAwayMode(machineId, mode)

    override suspend fun setCodexSharedServer(machineId: String, enabled: Boolean): Result<BridgeSettings> =
        delegate.setCodexSharedServer(machineId, enabled)

    override suspend fun setHooksInstalled(machineId: String, installed: Boolean): Result<MachineInfo> =
        delegate.setHooksInstalled(machineId, installed)

    // Pairing always talks to real computers, even while the demo is on screen.
    override suspend fun pair(link: PairingLink): Result<PairedMachine> = real.pair(link)

    override fun pairedComputer(machineId: String): PairedMachine? = real.pairedComputer(machineId)

    override suspend fun probeFingerprint(host: String, port: Int): Result<String> =
        real.probeFingerprint(host, port)

    override suspend fun pairManual(host: String, port: Int, code: String, fingerprint: String): Result<PairedMachine> =
        real.pairManual(host, port, code, fingerprint)

    override suspend fun renameMachine(machineId: String, name: String): Result<Unit> = delegate.renameMachine(machineId, name)

    override suspend fun forgetMachine(machineId: String) = delegate.forgetMachine(machineId)

    override fun reconnectAll() = delegate.reconnectAll()

    override fun markInboxRead() = delegate.markInboxRead()

    override fun markInboxRead(keys: Collection<String>) = delegate.markInboxRead(keys)

    override fun markSeen(machineId: String, sessionId: String) = delegate.markSeen(machineId, sessionId)

    override fun setActive(active: Boolean) {
        val demoNow = synchronized(lock) {
            this.active = active
            demo
        }
        real.setActive(active)
        demoNow?.setActive(active)
    }

    private companion object {
        const val TAG = "BatonRepository"
    }
}
