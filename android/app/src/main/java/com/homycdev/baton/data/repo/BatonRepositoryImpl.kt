package com.homycdev.baton.data.repo

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.homycdev.baton.data.net.ConnectionHost
import com.homycdev.baton.data.net.ERROR_OFFLINE
import com.homycdev.baton.data.net.EmptyParams
import com.homycdev.baton.data.net.Fingerprints
import com.homycdev.baton.data.net.HttpClients
import com.homycdev.baton.data.net.MachineConnection
import com.homycdev.baton.data.net.NearbyBridge
import com.homycdev.baton.data.net.NetworkMonitor
import com.homycdev.baton.data.net.NsdDiscovery
import com.homycdev.baton.data.net.PairingClient
import com.homycdev.baton.data.net.mergeLearnedHosts
import com.homycdev.baton.data.net.normalizeHost
import com.homycdev.baton.data.net.probeCertificateFingerprint
import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalRequestedEvent
import com.homycdev.baton.data.protocol.ApprovalResolvedEvent
import com.homycdev.baton.data.protocol.ApprovalRespondParams
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.BatonJson
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.ClientInfo
import com.homycdev.baton.data.protocol.DiscardWorktreeParams
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.Events
import com.homycdev.baton.data.protocol.FsListParams
import com.homycdev.baton.data.protocol.FsListResult
import com.homycdev.baton.data.protocol.HelloResult
import com.homycdev.baton.data.protocol.HistoryParams
import com.homycdev.baton.data.protocol.HistoryResult
import com.homycdev.baton.data.protocol.ItemDeltaEvent
import com.homycdev.baton.data.protocol.ItemEvent
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.protocol.MachineRenameParams
import com.homycdev.baton.data.protocol.MachineResult
import com.homycdev.baton.data.protocol.MachineUpdatedEvent
import com.homycdev.baton.data.protocol.Methods
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.PairDevice
import com.homycdev.baton.data.protocol.PairResponse
import com.homycdev.baton.data.protocol.PairingLink
import com.homycdev.baton.data.protocol.Project
import com.homycdev.baton.data.protocol.ProjectsResult
import com.homycdev.baton.data.protocol.RenameParams
import com.homycdev.baton.data.protocol.SendParams
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionIdParams
import com.homycdev.baton.data.protocol.SessionRemovedEvent
import com.homycdev.baton.data.protocol.SessionResult
import com.homycdev.baton.data.protocol.SessionUpdatedEvent
import com.homycdev.baton.data.protocol.SessionsResult
import com.homycdev.baton.data.protocol.SetModeParams
import com.homycdev.baton.data.protocol.SetModelParams
import com.homycdev.baton.data.protocol.SettingsResult
import com.homycdev.baton.data.protocol.SettingsUpdateParams
import com.homycdev.baton.data.protocol.SettingsUpdatedEvent
import com.homycdev.baton.data.protocol.SetEffortParams
import com.homycdev.baton.data.protocol.SetUltracodeParams
import com.homycdev.baton.data.protocol.StartParams
import com.homycdev.baton.data.protocol.SubscribeParams
import com.homycdev.baton.data.protocol.SubscribeResult
import com.homycdev.baton.data.store.JsonListFile
import com.homycdev.baton.data.store.MachineCacheStore
import com.homycdev.baton.data.store.MachineSnapshot
import com.homycdev.baton.data.store.PairedMachineStore
import com.homycdev.baton.data.store.PersistedHistory
import com.homycdev.baton.data.store.TranscriptCacheStore
import com.homycdev.baton.data.store.TranscriptCopy
import com.homycdev.baton.system.ForegroundState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File

/**
 * The real [BatonRepository]: one [MachineConnection] per paired computer, aggregated into the
 * flows the UI observes.
 *
 * Threading: all mutable state is confined to [serial] (a single-threaded view of
 * Dispatchers.Default). Frames are decoded on OkHttp threads and handed over in order; each batch
 * of frames ends with one [publish] (coalesced StateFlow updates, then one-shot events).
 *
 * Kept on this phone (app-private no-backup storage, written off the main thread): the Inbox's notices with their read
 * state ([InboxLimits]), and copies of the transcripts opened last ([TranscriptCacheStore]) so a session stays readable
 * while its computer is unreachable, also after a restart. A copy only fills a transcript that has no live data yet;
 * the computer's own transcript always replaces it.
 */
internal class BatonRepositoryImpl(
    context: Context,
    parentScope: CoroutineScope,
    startSuspended: Boolean = false,
    private val isWatching: (machineId: String, sessionId: String) -> Boolean = ForegroundState::isWatching,
) : BatonRepository, ConnectionHost {

    private val appContext = context.applicationContext
    private val serial: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(
        SupervisorJob(parentScope.coroutineContext[Job]) + serial +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unexpected repository error", e) },
    )

    private val store = PairedMachineStore(appContext)
    private val cache = MachineCacheStore(appContext)

    /** Disk writes of the Inbox and of transcript copies. */
    private val ioScope = CoroutineScope(
        SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unexpected storage error", e) },
    )

    /** First touched on an I/O thread (resolving noBackupFilesDir may hit the disk). */
    private val inboxHistory by lazy {
        PersistedHistory(
            JsonListFile(File(File(appContext.noBackupFilesDir, HISTORY_DIR), INBOX_FILE), StoredNotice.serializer()),
            ioScope,
            INBOX_SAVE_INTERVAL_MS,
        )
    }

    /** Only used on [transcriptIo], which also keeps saves and deletions in order. */
    private val transcriptCache by lazy { TranscriptCacheStore(File(appContext.noBackupFilesDir, TRANSCRIPTS_DIR)) }
    private val transcriptIo: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val clients by lazy { HttpClients() }
    private val pairing by lazy { PairingClient(clients) }
    private val device = DeviceIdentity(appContext)
    private val network = NetworkMonitor(appContext) { switched -> scope.launch { onNetworkChange(switched) } }
    private val nsd = NsdDiscovery(appContext, scope) { bridge -> scope.launch { onNearby(bridge) } }

    // ---- state confined to [serial]
    private val runtimes = LinkedHashMap<String, MachineRuntime>()
    private val unread = UnreadTracker()
    private val transcripts = HashMap<String, TranscriptHolder>()
    private val recentTranscripts = object : LinkedHashMap<String, TranscriptSource.MemoryCopy>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TranscriptSource.MemoryCopy>?): Boolean =
            size > MAX_CACHED_TRANSCRIPTS
    }

    /** When each transcript was last saved to disk (phone clock), so reopening it doesn't rewrite it every time. */
    private val transcriptSavedAt = HashMap<String, Long>()
    private val resolvedApprovals = object : LinkedHashMap<String, Unit>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean = size > 512
    }
    private val pendingEvents = ArrayList<RepoEvent>()

    /** Machine-level fields changed (latency, info, settings): rebuild [machines] only. */
    private var machinesDirty = false

    /** Something sessions/approvals depend on changed (link state, machine names, set of machines). */
    private var linksDirty = false
    private var sessionsDirty = false
    private var approvalsDirty = false
    private var requestedActive = true
    private var suspended = startSuspended
    private var loadedFromDisk = false

    /** The stored Inbox was read and shown: from now on changes are saved. */
    private var inboxRestored = false
    private var appliedWants = false
    private var nsdStopJob: Job? = null

    private val _machines = MutableStateFlow<List<MachineState>>(emptyList())
    private val _sessions = MutableStateFlow<List<SessionEntry>>(emptyList())
    private val sessionIndex = MutableStateFlow<Map<String, SessionEntry>>(emptyMap())
    private val _approvals = MutableStateFlow<List<ApprovalEntry>>(emptyList())
    private val _inbox = MutableStateFlow<List<InboxEntry>>(emptyList())
    private val _events = MutableSharedFlow<RepoEvent>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _loaded = MutableStateFlow(false)

    /** Paired computers and cached state are loaded (the splash screen waits for it). */
    val loaded: StateFlow<Boolean> = _loaded

    override val machines: StateFlow<List<MachineState>> = _machines
    override val sessions: StateFlow<List<SessionEntry>> = _sessions
    override val approvals: StateFlow<List<ApprovalEntry>> = _approvals
    override val inbox: StateFlow<List<InboxEntry>> = _inbox
    override val events: SharedFlow<RepoEvent> = _events

    override val networkAvailable: StateFlow<Boolean> get() = network.available

    init {
        scope.launch { loadInitial() }
    }

    // ==================================================================================== startup

    private suspend fun loadInitial() {
        network.start()
        // Read the Inbox meanwhile; no notice can arrive before the computers connect (below).
        val storedInbox = scope.async(Dispatchers.IO) { readInbox() }
        var pairingKnown = true
        val stored = try {
            store.load()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Couldn't load paired computers", e)
            pairingKnown = false
            emptyList()
        }
        for (loadedMachine in stored) {
            val runtime = MachineRuntime(loadedMachine.machine, loadedMachine.nameCustom)
            runtime.pendingName = loadedMachine.pendingName
            runtimes[runtime.id] = runtime
            cache.load(runtime.id)?.let { restoreSnapshot(runtime, it) }
        }
        restoreInbox(storedInbox.await(), pairingKnown)
        loadedFromDisk = true
        machinesDirty = true
        linksDirty = true
        applyActivity()
        publish()
        _loaded.value = true
    }

    private fun restoreSnapshot(rt: MachineRuntime, snapshot: MachineSnapshot) {
        rt.info = snapshot.info
        rt.settings = snapshot.settings
        rt.lastSeen = snapshot.lastSeen
        rt.activeHost = snapshot.activeHost
        snapshot.sessions.forEach { rt.sessions[it.id] = it }
        rt.sessionsFromCache = snapshot.sessions.isNotEmpty()
        rt.cacheSavedAt = snapshot.savedAt
        unread.restore(rt.id, snapshot.unread.filter { rt.sessions.containsKey(it) })
        rt.announced.addAll(snapshot.announcedApprovals)
    }

    // ==================================================================================== activity

    override fun setActive(active: Boolean) {
        scope.launch {
            requestedActive = active
            applyActivity()
            publish()
        }
    }

    /** Demo mode: close everything without forgetting the requested activity. */
    fun setSuspended(value: Boolean) {
        scope.launch {
            suspended = value
            applyActivity()
            publish()
        }
    }

    private val wantsConnections: Boolean get() = loadedFromDisk && requestedActive && !suspended

    private fun applyActivity() {
        val wants = wantsConnections
        for (rt in runtimes.values) rt.connection.setRepoWants(wants)
        updateNsd()
        // Going quiet (background / demo): persist the latest state now, the process may be killed.
        if (appliedWants && !wants) {
            runtimes.values.forEach { saveCacheSoon(it, immediately = true) }
            transcripts.values.forEach { saveTranscript(it, force = true) }
        }
        appliedWants = wants
    }

    private fun updateNsd() {
        val wanted = wantsConnections && runtimes.values.any {
            !it.connection.isReady && it.connection.publicState != LinkState.Unauthorized
        }
        if (wanted) {
            nsdStopJob?.cancel()
            nsdStopJob = null
            nsd.setEnabled(true)
        } else if (nsdStopJob == null) {
            nsdStopJob = scope.launch {
                delay(NSD_LINGER_MS)
                nsdStopJob = null
                nsd.setEnabled(false)
            }
        }
    }

    private fun onNetworkChange(switched: Boolean) {
        for (rt in runtimes.values) {
            if (switched) rt.connection.restartLink() else rt.connection.kick(reset = true)
        }
    }

    private fun onNearby(bridge: NearbyBridge) {
        val rt = runtimes[bridge.machineId] ?: return
        if (bridge.fingerprintPrefix.isNotEmpty() && !rt.paired.fingerprint.startsWith(bridge.fingerprintPrefix)) return
        if (!rt.connection.isReady) rt.connection.kick(reset = true)
    }

    override fun reconnectAll() {
        scope.launch {
            for (rt in runtimes.values) {
                if (rt.connection.isReady) resyncSessions(rt) else rt.connection.retryNow()
            }
            updateNsd()
            publish()
        }
    }

    // ==================================================================================== ConnectionHost

    override fun clientInfo(): ClientInfo = ClientInfo(
        name = "Baton for Android",
        version = device.appVersion,
        platform = "android",
        device = device.deviceName,
    )

    override fun candidateHosts(machine: PairedMachine): List<String> {
        val nearby = nsd.addressesFor(machine.id, machine.fingerprint)
        return (listOfNotNull(machine.lastHost) + machine.hosts + machine.learnedHosts + nearby)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * The computer revoked this phone (`baton devices revoke`, closed with 4001): what Baton kept from it on this phone
     * goes (the saved transcripts and session list, its Inbox notices, its answered requests), so a lost phone that the
     * owner revoked stops showing its conversations. The pairing itself stays: the computer's card says it removed this
     * phone, to pair again or forget it.
     */
    override fun onRevoked(machineId: String) {
        val rt = runtimes[machineId] ?: return
        rt.revoked = true
        for (approvalId in rt.approvals.keys) {
            emitResolved(rt, approvalId, RepoEvent.ApprovalResolved.UNKNOWN, RepoEvent.ApprovalResolved.UNKNOWN)
        }
        rt.approvals.clear()
        rt.announced.clear()
        rt.sessions.clear()
        rt.sessionsFromCache = false
        rt.saveJob?.cancel()
        rt.saveJob = null
        unread.forgetMachine(machineId)
        if (_inbox.value.any { it.machineId == machineId }) {
            _inbox.value = _inbox.value.filterNot { it.machineId == machineId }
            persistInbox()
        }
        for (holder in holdersOf(machineId)) {
            holder.buffer.replaceAll(emptyList(), null)
            holder.source.forget()
            holder.unsaved = false
            holder.dirty = true
        }
        recentTranscripts.keys.removeAll { it.startsWith("$machineId/") }
        transcriptSavedAt.keys.removeAll { it.startsWith("$machineId/") }
        pendingEvents += RepoEvent.MachineDataDeleted(machineId)
        sessionsDirty = true
        approvalsDirty = true
        machinesDirty = true
        linksDirty = true
        ioScope.launch {
            cache.delete(machineId)
            // After any copy still queued for that computer (same single-threaded dispatcher).
            withContext(transcriptIo) {
                try {
                    transcriptCache.deleteMachine(machineId)
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't delete saved transcripts of $machineId", e)
                }
            }
        }
        publish()
    }

    override fun onPublicState(machineId: String, from: LinkState, to: LinkState, error: String?, silent: Boolean) {
        val rt = runtimes[machineId] ?: return
        val now = System.currentTimeMillis()
        if (to == LinkState.Online || from == LinkState.Online) rt.lastSeen = now
        if (from == LinkState.Online && to != LinkState.Online) {
            rt.latencyMs = null
            saveCacheSoon(rt)
        }
        machinesDirty = true
        if (from != to) {
            linksDirty = true
            if (!silent) pendingEvents += RepoEvent.LinkChanged(machineId, rt.paired.name, from, to)
        }
        if (to != LinkState.Online) holdersOf(machineId).forEach { applyOfflineState(it, rt) }
        updateNsd()
        publish()
    }

    override fun onHello(machineId: String, host: String, hello: HelloResult) {
        val rt = runtimes[machineId] ?: return
        rt.helloInProgress = true
        try {
            rt.info = hello.machine
            rt.settings = hello.settings
            rt.activeHost = host
            rt.lastSeen = System.currentTimeMillis()
            followMachineInfo(rt, hello.machine, workingHost = host)
            replaceSessions(rt, hello.sessions)
            replaceApprovals(rt, hello.approvals)
            rt.hadLiveSnapshot = true
            rt.sessionsFromCache = false
            machinesDirty = true
            saveCacheSoon(rt)
        } finally {
            rt.helloInProgress = false
        }
    }

    override fun onLinkReady(machineId: String) {
        for (holder in holdersOf(machineId)) {
            holder.subscribing = false
            holder.buffered = null
            holder.subscribedGeneration = -1
            ensureSubscribed(holder)
        }
        runtimes[machineId]?.let(::pushPendingName)
        updateNsd()
    }

    override fun onLinkClosed(machineId: String) {
        val rt = runtimes[machineId] ?: return
        for (holder in holdersOf(machineId)) {
            holder.subscribing = false
            holder.buffered = null
            holder.subscribedGeneration = -1
            applyOfflineState(holder, rt)
        }
    }

    /**
     * Events were skipped (never expected: `seq` is per connection). Sessions, approvals and open
     * transcripts may all be stale, and only `hello` returns approvals: reconnect for a fresh
     * snapshot (hidden by the link's grace period).
     */
    override fun onSeqGap(machineId: String) {
        val rt = runtimes[machineId] ?: return
        Log.w(TAG, "Missed events from ${rt.paired.name}; reconnecting for a fresh snapshot")
        rt.connection.restartLink()
    }

    override fun onLatency(machineId: String, latencyMs: Long) {
        val rt = runtimes[machineId] ?: return
        rt.latencyMs = latencyMs
        rt.lastSeen = System.currentTimeMillis()
        machinesDirty = true
    }

    override fun afterBatch() = publish()

    override fun onEvent(machineId: String, name: String, payload: Any) {
        val rt = runtimes[machineId] ?: return
        when (payload) {
            is SessionUpdatedEvent -> upsertSession(rt, payload.session, inStreamOrder = true)
            is SessionRemovedEvent -> removeSession(rt, payload.sessionId)
            is ItemEvent -> onItemEvent(rt, name, payload.sessionId, payload)
            is ItemDeltaEvent -> onItemEvent(rt, name, payload.sessionId, payload)
            is ApprovalRequestedEvent -> addApproval(rt, payload.approval)
            is ApprovalResolvedEvent -> resolveApproval(rt, payload.approvalId, payload.decision, payload.resolvedBy)
            is Notice -> addNotice(rt, payload)
            is SettingsUpdatedEvent -> {
                rt.settings = payload.settings
                machinesDirty = true
                saveCacheSoon(rt)
            }
            is MachineUpdatedEvent -> {
                rt.info = payload.machine
                followMachineInfo(rt, payload.machine, workingHost = null)
                machinesDirty = true
                saveCacheSoon(rt)
            }
        }
    }

    // ==================================================================================== sessions

    private fun replaceSessions(rt: MachineRuntime, list: List<Session>) {
        val emitEvents = rt.hadLiveSnapshot
        val compareWithCache = rt.sessionsFromCache &&
            System.currentTimeMillis() - rt.cacheSavedAt < CACHE_STATUS_MAX_AGE_MS
        val previous = HashMap(rt.sessions)
        rt.sessions.clear()
        for (session in list) {
            rt.sessions[session.id] = session
            if (emitEvents || compareWithCache) trackStatus(rt, previous[session.id], session, emitEvents)
        }
        for (id in previous.keys) if (!rt.sessions.containsKey(id)) unread.forget(key(rt.id, id))
        sessionsDirty = true
        approvalsDirty = true
    }

    /** [inStreamOrder]: from the event stream (always newest); else a reply that may be older. */
    private fun upsertSession(rt: MachineRuntime, session: Session, inStreamOrder: Boolean) {
        val previous = rt.sessions[session.id]
        if (!inStreamOrder && previous != null && previous.updatedAt > session.updatedAt) return
        rt.sessions[session.id] = session
        trackStatus(rt, previous, session, emitEvent = true)
        sessionsDirty = true
        approvalsDirty = true
        saveCacheSoon(rt)
    }

    private fun patchSession(rt: MachineRuntime, sessionId: String, transform: (Session) -> Session) {
        val current = rt.sessions[sessionId] ?: return
        val patched = transform(current)
        if (patched == current) return
        rt.sessions[sessionId] = patched
        sessionsDirty = true
        approvalsDirty = true
    }

    private fun removeSession(rt: MachineRuntime, sessionId: String) {
        rt.sessions.remove(sessionId) ?: return
        val k = key(rt.id, sessionId)
        unread.forget(k)
        sessionsDirty = true
        approvalsDirty = true
        transcripts[k]?.let { holder ->
            holder.loading = false
            holder.error = "This session was removed on ${rt.paired.name}."
            holder.dirty = true
        }
        // Nothing left to read offline.
        recentTranscripts.remove(k)
        transcriptSavedAt.remove(k)
        val machineId = rt.id
        ioScope.launch(transcriptIo) { transcriptCache.delete(machineId, sessionId) }
        saveCacheSoon(rt)
    }

    private fun trackStatus(rt: MachineRuntime, previous: Session?, current: Session, emitEvent: Boolean) {
        val k = key(rt.id, current.id)
        if (unread.onStatus(k, previous?.status, current.status, isWatching(rt.id, current.id))) {
            sessionsDirty = true
        }
        if (emitEvent && (previous == null || previous.status != current.status)) {
            pendingEvents += RepoEvent.SessionStatusChanged(entryOf(rt, current), previous)
        }
    }

    private fun resyncSessions(rt: MachineRuntime) {
        rt.connection.callIfReady(
            Methods.SESSIONS_LIST,
            EmptyParams,
            SessionsResult.serializer(),
            MachineConnection.DEFAULT_TIMEOUT_MS,
            onResult = { result ->
                replaceSessions(rt, result.sessions)
                saveCacheSoon(rt)
            },
            onError = { e -> Log.w(TAG, "Resync of ${rt.paired.name} failed: ${e.message}") },
        )
    }

    private fun entryOf(rt: MachineRuntime, session: Session) = SessionEntry(
        machineId = rt.id,
        machineName = rt.paired.name,
        session = session,
        online = rt.helloInProgress || rt.connection.publicState == LinkState.Online,
        unread = unread.isUnread(key(rt.id, session.id)),
    )

    // ==================================================================================== approvals

    private fun replaceApprovals(rt: MachineRuntime, list: List<Approval>) {
        val previous = LinkedHashMap(rt.approvals)
        rt.approvals.clear()
        for (approval in list.sortedBy { it.createdAt }) rt.approvals[approval.id] = approval
        for (approval in rt.approvals.values) {
            if (!previous.containsKey(approval.id) && rt.announced.add(approval.id)) {
                pendingEvents += RepoEvent.ApprovalRequested(approvalEntryOf(rt, approval))
            }
        }
        // Settled while we were disconnected (answered on the computer, expired or withdrawn: the hello doesn't say).
        for (id in previous.keys) {
            if (!rt.approvals.containsKey(id)) emitResolved(rt, id, RepoEvent.ApprovalResolved.UNKNOWN, RepoEvent.ApprovalResolved.UNKNOWN)
        }
        rt.announced.retainAll(rt.approvals.keys)
        approvalsDirty = true
    }

    private fun addApproval(rt: MachineRuntime, approval: Approval) {
        val isNew = !rt.approvals.containsKey(approval.id)
        rt.approvals[approval.id] = approval
        approvalsDirty = true
        if (isNew && rt.announced.add(approval.id)) {
            pendingEvents += RepoEvent.ApprovalRequested(approvalEntryOf(rt, approval))
        }
    }

    private fun resolveApproval(rt: MachineRuntime, approvalId: String, decision: String, resolvedBy: String) {
        if (rt.approvals.remove(approvalId) != null) approvalsDirty = true
        rt.announced.remove(approvalId)
        emitResolved(rt, approvalId, decision, resolvedBy)
    }

    /** At most one ApprovalResolved per approval (the event and our own reply can both report it). */
    private fun emitResolved(rt: MachineRuntime, approvalId: String, decision: String, resolvedBy: String) {
        val k = key(rt.id, approvalId)
        if (resolvedApprovals.containsKey(k)) return
        resolvedApprovals[k] = Unit
        pendingEvents += RepoEvent.ApprovalResolved(rt.id, approvalId, decision, resolvedBy)
    }

    private fun approvalEntryOf(rt: MachineRuntime, approval: Approval) =
        ApprovalEntry(rt.id, rt.paired.name, approval, rt.sessions[approval.sessionId])

    // ==================================================================================== inbox

    /** Blocking (I/O thread). A failure leaves the file alone and keeps this run's notices in memory only. */
    private fun readInbox(): List<StoredNotice> = try {
        inboxHistory.load()
    } catch (e: Exception) {
        Log.e(TAG, "Couldn't read the Inbox", e)
        emptyList()
    }

    private fun restoreInbox(stored: List<StoredNotice>, pairingKnown: Boolean) {
        val now = System.currentTimeMillis()
        val restored = restoredInbox(
            stored = stored,
            now = now,
            names = runtimes.mapValues { it.value.paired.name },
            // Notices of computers forgotten meanwhile go. No computers at all may as well be an unreadable pairing
            // file (its store reads as empty then): keep the history for when they are paired again.
            paired = if (pairingKnown && runtimes.isNotEmpty()) runtimes.keys.toHashSet() else null,
        )
        val early = _inbox.value
        _inbox.value = early.fold(restored) { list, entry -> withNotice(list, entry, now) ?: list }
        inboxRestored = true
        if (early.isNotEmpty() || restored.size != stored.size) persistInbox()
    }

    /** Saves the Inbox soon, off this thread (coalesced); never before the stored one was read. */
    private fun persistInbox() {
        if (inboxRestored) inboxHistory.save(_inbox.value.map { it.toStored() })
    }

    private fun addNotice(rt: MachineRuntime, notice: Notice) {
        val now = System.currentTimeMillis()
        // A notice without a time sorts and ages by when it arrived.
        val dated = if (notice.ts > 0) notice else notice.copy(ts = now)
        val updated = withNotice(_inbox.value, InboxEntry(rt.id, rt.paired.name, dated, read = false), now) ?: return
        _inbox.value = updated
        persistInbox()
        pendingEvents += RepoEvent.NoticeReceived(rt.id, rt.paired.name, notice)
    }

    override fun markInboxRead() = markRead(null)

    override fun markInboxRead(keys: Collection<String>) {
        if (keys.isNotEmpty()) markRead(keys.toHashSet())
    }

    private fun markRead(keys: Set<String>?) {
        scope.launch {
            val list = _inbox.value
            val updated = markedRead(list, keys)
            if (updated !== list) {
                _inbox.value = updated
                persistInbox()
            }
        }
    }

    override fun markSeen(machineId: String, sessionId: String) {
        scope.launch {
            if (unread.markSeen(key(machineId, sessionId))) {
                sessionsDirty = true
                runtimes[machineId]?.let { saveCacheSoon(it) }
                publish()
            }
        }
    }

    // ==================================================================================== machine info

    /**
     * Keep the stored pairing in sync with what the bridge reports (name unless renamed, OS, good host,
     * and its addresses: a computer that joined Tailscale after pairing stays reachable off Wi-Fi).
     */
    private fun followMachineInfo(rt: MachineRuntime, info: MachineInfo, workingHost: String?) {
        var updated = rt.paired
        if (workingHost != null && updated.lastHost != workingHost) updated = updated.copy(lastHost = workingHost)
        if (updated.os != info.os) updated = updated.copy(os = info.os)
        val learned = mergeLearnedHosts(info.hosts, updated.learnedHosts, updated.hosts)
        if (learned != updated.learnedHosts) updated = updated.copy(learnedHosts = learned)
        if (!rt.nameCustom && info.name.isNotBlank() && updated.name != info.name) updated = updated.copy(name = info.name)
        if (updated == rt.paired) return
        val renamed = updated.name != rt.paired.name
        rt.paired = updated
        rt.connection.update(updated)
        machinesDirty = true
        if (renamed) {
            linksDirty = true
            renameInInbox(rt.id, updated.name)
        }
        val snapshot = updated
        val custom = rt.nameCustom
        scope.launch {
            try {
                store.update(snapshot.id) {
                    it.copy(
                        name = snapshot.name,
                        nameCustom = custom,
                        lastHost = snapshot.lastHost,
                        os = snapshot.os,
                        learnedHosts = snapshot.learnedHosts,
                    )
                }
            } catch (e: BatonException) {
                Log.w(TAG, "Couldn't persist ${snapshot.name}: ${e.message}")
            }
        }
    }

    private fun renameInInbox(machineId: String, name: String) {
        val list = _inbox.value
        if (list.any { it.machineId == machineId && it.machineName != name }) {
            _inbox.value = list.map { if (it.machineId == machineId) it.copy(machineName = name) else it }
            persistInbox()
        }
    }

    // ==================================================================================== publish

    private fun publish() {
        val structural = linksDirty
        if (machinesDirty || structural) {
            _machines.value = runtimes.values.map { it.toState() }
        }
        if (sessionsDirty || structural) {
            val list = ArrayList<SessionEntry>()
            for (rt in runtimes.values) {
                val online = rt.connection.publicState == LinkState.Online
                for (session in rt.sessions.values) {
                    list += SessionEntry(rt.id, rt.paired.name, session, online, unread.isUnread(key(rt.id, session.id)))
                }
            }
            list.sortWith(SESSION_ORDER)
            _sessions.value = list
            sessionIndex.value = list.associateBy { it.key }
        }
        if (approvalsDirty || sessionsDirty || structural) {
            val list = ArrayList<ApprovalEntry>()
            for (rt in runtimes.values) {
                if (rt.connection.publicState != LinkState.Online) continue
                for (approval in rt.approvals.values) list += approvalEntryOf(rt, approval)
            }
            list.sortWith(APPROVAL_ORDER)
            _approvals.value = list
        }
        machinesDirty = false
        linksDirty = false
        sessionsDirty = false
        approvalsDirty = false
        flushTranscripts()
        if (pendingEvents.isNotEmpty()) {
            val events = pendingEvents.toList()
            pendingEvents.clear()
            events.forEach { _events.tryEmit(it) }
        }
    }

    override fun session(machineId: String, sessionId: String): Flow<SessionEntry?> {
        val k = key(machineId, sessionId)
        return sessionIndex.map { it[k] }.distinctUntilChanged()
    }

    // ==================================================================================== transcripts

    override fun transcript(machineId: String, sessionId: String): Flow<TranscriptState> = sharedReference(
        context = serial,
        acquire = { acquire(machineId, sessionId) },
        release = ::release,
        content = { it.state },
    )

    private fun acquire(machineId: String, sessionId: String): TranscriptHolder {
        val k = key(machineId, sessionId)
        val holder = transcripts.getOrPut(k) {
            TranscriptHolder(machineId, sessionId).also { fresh ->
                val cached = recentTranscripts.remove(k)
                if (cached != null) fresh.source.seedFromMemory(fresh.buffer, cached) else loadSavedCopy(fresh)
            }
        }
        holder.refs++
        holder.releaseJob?.cancel()
        holder.releaseJob = null
        ensureSubscribed(holder)
        publishHolder(holder, force = true)
        return holder
    }

    private fun release(holder: TranscriptHolder) {
        holder.refs = (holder.refs - 1).coerceAtLeast(0)
        if (holder.refs > 0) return
        holder.releaseJob?.cancel()
        holder.releaseJob = scope.launch {
            delay(RELEASE_GRACE_MS)
            holder.releaseJob = null
            if (holder.refs == 0) teardownHolder(holder)
        }
    }

    private fun teardownHolder(holder: TranscriptHolder) {
        if (transcripts[holder.key] === holder) transcripts.remove(holder.key)
        holder.publishJob?.cancel()
        holder.publishJob = null
        holder.retryJob?.cancel()
        holder.retryJob = null
        val rt = runtimes[holder.machineId]
        if (rt != null && holder.subscribedGeneration == rt.connection.generation) {
            rt.connection.callIfReady(
                Methods.SESSION_UNSUBSCRIBE,
                encode(SessionIdParams(holder.sessionId)),
                JsonElement.serializer(),
                MachineConnection.DEFAULT_TIMEOUT_MS,
                onResult = {},
                onError = {},
            )
        }
        if (rt != null && !holder.buffer.isEmpty()) {
            recentTranscripts[holder.key] = holder.source.memoryCopy(holder.buffer, System.currentTimeMillis())
            saveTranscript(holder, force = true)
        }
    }

    // ---------------------------------------------------------------------------- saved copies (offline reading)

    /**
     * Fills a new transcript with the copy saved on this phone, if there is one, while the computer is asked for the
     * live one. Never over live data: the copy only lands on a transcript that has received nothing from the computer.
     */
    private fun loadSavedCopy(holder: TranscriptHolder) {
        if (runtimes[holder.machineId]?.revoked != false) return
        holder.diskLoadPending = true
        scope.launch {
            val copy = try {
                withContext(transcriptIo) { transcriptCache.load(holder.machineId, holder.sessionId) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Couldn't read a saved transcript", e)
                null
            }
            holder.diskLoadPending = false
            if (transcripts[holder.key] !== holder) return@launch
            val rt = runtimes[holder.machineId] ?: return@launch
            if (rt.revoked) return@launch // read before the copies were deleted: never shown
            if (copy != null && holder.source.seedFromDisk(holder.buffer, copy)) {
                holder.error = null
                holder.loading = holder.subscribing
            } else if (!holder.source.live && holder.buffer.isEmpty() && !holder.subscribing) {
                applyOfflineState(holder, rt) // no copy after all: say why there is nothing
            }
            holder.dirty = true
            publish()
        }
    }

    /**
     * Saves the transcript's live content for offline reading (off this thread, in order), when it changed since the
     * last save. Only data the computer sent is saved, never a copy that live data hasn't replaced. Without [force],
     * at most once a minute per session.
     */
    private fun saveTranscript(holder: TranscriptHolder, force: Boolean) {
        if (!holder.source.live || !holder.unsaved || holder.buffer.isEmpty()) return
        val rt = runtimes[holder.machineId] ?: return
        if (rt.revoked) return
        if (!rt.sessions.containsKey(holder.sessionId)) return // removed: nothing to read later
        val now = System.currentTimeMillis()
        val last = transcriptSavedAt[holder.key]
        if (!force && last != null && now - last in 0 until TRANSCRIPT_RESAVE_MS) return
        transcriptSavedAt[holder.key] = now
        holder.unsaved = false
        val copy = TranscriptCopy(
            machineId = holder.machineId,
            sessionId = holder.sessionId,
            savedAt = now,
            items = holder.buffer.snapshot(),
            cursor = holder.buffer.olderCursor,
        )
        ioScope.launch(transcriptIo) {
            try {
                transcriptCache.save(copy)
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't save a transcript copy", e)
            }
        }
    }

    private fun holdersOf(machineId: String): List<TranscriptHolder> =
        transcripts.values.filter { it.machineId == machineId }

    private fun ensureSubscribed(holder: TranscriptHolder) {
        if (holder.subscribing) return
        val rt = runtimes[holder.machineId]
        if (rt == null) {
            holder.loading = false
            holder.error = "This computer isn't paired anymore."
            holder.dirty = true
            return
        }
        val connection = rt.connection
        if (!connection.isReady) {
            applyOfflineState(holder, rt)
            return
        }
        if (holder.subscribedGeneration == connection.generation) return
        val generation = connection.generation
        holder.subscribing = true
        holder.buffered = ArrayList()
        holder.subscribedGeneration = generation
        if (holder.buffer.isEmpty()) {
            holder.loading = true
            holder.error = null
        }
        holder.dirty = true
        connection.callIfReady(
            Methods.SESSION_SUBSCRIBE,
            encode(SubscribeParams(holder.sessionId, TAIL_LIMIT)),
            SubscribeResult.serializer(),
            SUBSCRIBE_TIMEOUT_MS,
            onResult = { result -> onSubscribed(holder, rt, generation, result) },
            onError = { e -> onSubscribeFailed(holder, rt, generation, e) },
        )
    }

    private fun onSubscribed(holder: TranscriptHolder, rt: MachineRuntime, generation: Int, result: SubscribeResult) {
        if (transcripts[holder.key] !== holder || holder.subscribedGeneration != generation) return
        // Replaces a copy from an earlier run whole; merges into one from this run (TranscriptSource).
        holder.source.applyLive(holder.buffer, result.items, result.cursor)
        // Item events that raced the snapshot (the bridge subscribes before loading): upsert by id.
        holder.buffered?.forEach { (name, payload) -> applyItemEvent(holder, name, payload, tick = false) }
        holder.buffered = null
        holder.subscribing = false
        holder.loading = false
        holder.error = null
        holder.olderError = null
        holder.unsaved = true
        holder.dirty = true
        upsertSession(rt, result.session, inStreamOrder = true)
        saveTranscript(holder, force = false)
    }

    private fun onSubscribeFailed(holder: TranscriptHolder, rt: MachineRuntime, generation: Int, error: BatonException) {
        if (transcripts[holder.key] !== holder || holder.subscribedGeneration != generation) return
        holder.subscribing = false
        holder.buffered = null
        holder.subscribedGeneration = -1
        when (error.code) {
            ERROR_OFFLINE -> applyOfflineState(holder, rt)
            ErrorCodes.TIMEOUT -> {
                applyOfflineState(holder, rt)
                holder.retryJob?.cancel()
                holder.retryJob = scope.launch {
                    delay(SUBSCRIBE_RETRY_MS)
                    holder.retryJob = null
                    if (transcripts[holder.key] === holder) {
                        ensureSubscribed(holder)
                        publish()
                    }
                }
            }
            else -> {
                holder.loading = false
                // Over a saved copy too: it may be all that is left of the session.
                if (holder.buffer.isEmpty() || holder.source.savedAt != null) holder.error = error.message ?: "Couldn't load this session."
            }
        }
        holder.dirty = true
    }

    private fun applyOfflineState(holder: TranscriptHolder, rt: MachineRuntime) {
        when (rt.connection.publicState) {
            LinkState.Connecting, LinkState.Online -> if (holder.buffer.isEmpty()) {
                holder.loading = true
                holder.error = null
            }
            else -> {
                holder.loading = false
                if (holder.buffer.isEmpty()) {
                    if (holder.diskLoadPending) {
                        holder.loading = true // a saved copy is on its way
                    } else {
                        holder.error = offlineMessage(rt)
                    }
                }
            }
        }
        holder.dirty = true
    }

    private fun offlineMessage(rt: MachineRuntime): String = rt.connection.publicError ?: "${rt.paired.name} is offline."

    private fun onItemEvent(rt: MachineRuntime, name: String, sessionId: String, payload: Any) {
        val holder = transcripts[key(rt.id, sessionId)] ?: return
        if (holder.subscribing) {
            holder.buffered?.add(name to payload)
            return
        }
        if (holder.subscribedGeneration != rt.connection.generation) return
        applyItemEvent(holder, name, payload, tick = true)
    }

    private fun applyItemEvent(holder: TranscriptHolder, name: String, payload: Any, tick: Boolean) {
        holder.unsaved = true
        when (payload) {
            is ItemEvent -> holder.buffer.upsert(payload.item, isNew = name == Events.ITEM_ADDED)
            is ItemDeltaEvent -> {
                val result = holder.buffer.appendDelta(payload.itemId, payload.field, payload.text, System.currentTimeMillis())
                if (tick && result != TranscriptBuffer.DeltaResult.Ignored && payload.field == TranscriptBuffer.FIELD_TEXT) {
                    val kind = holder.buffer.kindOf(payload.itemId)
                    if (kind == ItemKind.Assistant || kind == ItemKind.Reasoning) streamingTick(holder)
                }
            }
        }
        holder.dirty = true
    }

    private fun streamingTick(holder: TranscriptHolder) {
        if (holder.refs == 0) return
        val now = System.nanoTime()
        if (now - holder.lastTickNs < TICK_INTERVAL_NS) return
        holder.lastTickNs = now
        pendingEvents += RepoEvent.StreamingTick(holder.machineId, holder.sessionId)
    }

    private fun flushTranscripts() {
        for (holder in transcripts.values) if (holder.dirty) publishHolder(holder, force = false)
    }

    /** Snapshots at most every ~33 ms per transcript (≈ 30 per second while streaming). */
    private fun publishHolder(holder: TranscriptHolder, force: Boolean) {
        val now = System.nanoTime()
        val elapsed = now - holder.lastPublishNs
        if (force || elapsed >= TRANSCRIPT_FRAME_NS) {
            holder.publishJob?.cancel()
            holder.publishJob = null
            holder.state.value = TranscriptState(
                loading = holder.loading,
                items = holder.buffer.snapshot(),
                // A trimmed copy has older items too, though only the computer can page to them.
                hasMore = holder.source.hasMore(holder.buffer),
                loadingMore = holder.loadingMore,
                error = holder.error,
                olderError = holder.olderError,
                savedAt = holder.source.savedAt,
            )
            holder.dirty = false
            holder.lastPublishNs = now
        } else if (holder.publishJob == null) {
            holder.publishJob = scope.launch {
                delay((TRANSCRIPT_FRAME_NS - elapsed) / 1_000_000L + 1)
                holder.publishJob = null
                if (holder.dirty) publishHolder(holder, force = true)
            }
        }
    }

    override suspend fun loadOlder(machineId: String, sessionId: String) {
        val done = CompletableDeferred<Unit>()
        withContext(serial) {
            val holder = transcripts[key(machineId, sessionId)]
            val rt = runtimes[machineId]
            if (holder == null || rt == null || holder.loadingMore || holder.subscribing) {
                done.complete(Unit)
                return@withContext
            }
            // A copy saved in an earlier run never pages with its own cursor (the computer may not know it anymore):
            // its earlier items come with the computer's transcript, which replaces the copy.
            val cursor = holder.source.pagingCursor(holder.buffer)
            if (cursor == null) {
                if (holder.source.olderNeedsComputer) {
                    if (rt.connection.isReady) ensureSubscribed(holder) else holder.olderError = offlineMessage(rt)
                    holder.dirty = true
                    publish()
                }
                done.complete(Unit)
                return@withContext
            }
            holder.loadingMore = true
            holder.olderError = null
            holder.dirty = true
            publish()
            val sent = rt.connection.callIfReady(
                Methods.SESSION_HISTORY,
                encode(HistoryParams(sessionId, cursor, HISTORY_PAGE)),
                HistoryResult.serializer(),
                MachineConnection.DEFAULT_TIMEOUT_MS,
                onResult = { result ->
                    // Ignore a page for a cursor that a reload has replaced meanwhile.
                    if (holder.buffer.olderCursor == cursor) {
                        holder.buffer.prependOlder(result.items, result.cursor)
                        holder.unsaved = true
                    }
                    holder.loadingMore = false
                    holder.olderError = null
                    holder.dirty = true
                    done.complete(Unit)
                },
                onError = { e ->
                    Log.w(TAG, "Loading older items failed: ${e.message}")
                    holder.loadingMore = false
                    holder.olderError = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "${rt.paired.name} didn't send them."
                    holder.dirty = true
                    done.complete(Unit)
                },
            )
            if (!sent) {
                holder.loadingMore = false
                holder.olderError = offlineMessage(rt)
                holder.dirty = true
                publish()
                done.complete(Unit)
            }
        }
        done.await()
    }

    // ==================================================================================== commands

    override suspend fun send(machineId: String, sessionId: String, text: String): Result<Unit> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.SESSION_SEND, encode(SendParams(sessionId, text)), JsonElement.serializer())
        }

    override suspend fun interrupt(machineId: String, sessionId: String): Result<Unit> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.SESSION_INTERRUPT, encode(SessionIdParams(sessionId)), JsonElement.serializer())
        }

    override suspend fun startSession(machineId: String, params: StartParams): Result<Session> =
        withMachine(machineId) { rt ->
            val result = rt.connection.call(
                Methods.SESSION_START,
                encode(params),
                SessionResult.serializer(),
                MachineConnection.LONG_TIMEOUT_MS,
            )
            withContext(serial) {
                upsertSession(rt, result.session, inStreamOrder = false)
                publish()
            }
            result.session
        }

    override suspend fun takeover(machineId: String, sessionId: String): Result<Session> =
        withMachine(machineId) { rt ->
            val result = rt.connection.call(
                Methods.SESSION_TAKEOVER,
                encode(SessionIdParams(sessionId)),
                SessionResult.serializer(),
                MachineConnection.LONG_TIMEOUT_MS,
            )
            withContext(serial) {
                upsertSession(rt, result.session, inStreamOrder = false)
                publish()
            }
            result.session
        }

    override suspend fun setMode(machineId: String, sessionId: String, mode: String): Result<Unit> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.SESSION_SET_MODE, encode(SetModeParams(sessionId, mode)), JsonElement.serializer())
            withContext(serial) {
                patchSession(rt, sessionId) { it.copy(mode = mode) }
                publish()
            }
        }

    override suspend fun setModel(machineId: String, sessionId: String, model: String): Result<Unit> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.SESSION_SET_MODEL, encode(SetModelParams(sessionId, model)), JsonElement.serializer())
            withContext(serial) {
                patchSession(rt, sessionId) { it.copy(model = model) }
                publish()
            }
        }

    override suspend fun setEffort(machineId: String, sessionId: String, effort: String): Result<Unit> =
        withMachine(machineId) { rt ->
            val level = effort.trim()
            if (level.isEmpty()) throw BatonException(ErrorCodes.BAD_REQUEST, "Pick an effort level.")
            newerBridgeCall(rt, "change the effort") {
                rt.connection.call(Methods.SESSION_SET_EFFORT, encode(SetEffortParams(sessionId, level)), JsonElement.serializer())
            }
            withContext(serial) {
                patchSession(rt, sessionId) { it.copy(effort = level) }
                publish()
            }
        }

    override suspend fun setUltracode(machineId: String, sessionId: String, enabled: Boolean): Result<Unit> =
        withMachine(machineId) { rt ->
            newerBridgeCall(rt, "turn Ultracode on or off") {
                rt.connection.call(
                    Methods.SESSION_SET_ULTRACODE,
                    encode(SetUltracodeParams(sessionId, enabled)),
                    JsonElement.serializer(),
                )
            }
            withContext(serial) {
                patchSession(rt, sessionId) { it.copy(ultracode = enabled) }
                publish()
            }
        }

    override suspend fun discardWorktree(machineId: String, sessionId: String, deleteBranch: Boolean): Result<Unit> =
        withMachine(machineId) { rt ->
            newerBridgeCall(rt, "discard worktrees") {
                rt.connection.call(
                    Methods.SESSION_DISCARD_WORKTREE,
                    encode(DiscardWorktreeParams(sessionId, deleteBranch)),
                    JsonElement.serializer(),
                    MachineConnection.LONG_TIMEOUT_MS,
                )
            }
            // The bridge's session.updated follows; until then don't offer the worktree again.
            withContext(serial) {
                patchSession(rt, sessionId) { s ->
                    s.copy(worktree = null, capabilities = s.capabilities.copy(discardWorktree = false))
                }
                saveCacheSoon(rt)
                publish()
            }
        }

    /** A call to a method newer bridges have: an "Unknown method" answer becomes "update Baton bridge to [feature]". */
    private suspend fun <T> newerBridgeCall(rt: MachineRuntime, feature: String, call: suspend () -> T): T = try {
        call()
    } catch (e: BatonException) {
        throw explainForOldBridge(e, rt.paired.name, feature)
    }

    override suspend fun startFanOut(prompt: String, targets: List<FanOutTarget>, isolate: Boolean): Result<FanOutResult> =
        runFanOut(prompt, targets, isolate) { machineId, params -> startSession(machineId, params) }

    override suspend fun stop(machineId: String, sessionId: String): Result<Unit> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.SESSION_STOP, encode(SessionIdParams(sessionId)), JsonElement.serializer())
        }

    override suspend fun rename(machineId: String, sessionId: String, title: String): Result<Unit> =
        withMachine(machineId) { rt ->
            val trimmed = title.trim().take(MAX_TITLE)
            if (trimmed.isEmpty()) throw BatonException(ErrorCodes.BAD_REQUEST, "The title can't be empty.")
            rt.connection.call(Methods.SESSION_RENAME, encode(RenameParams(sessionId, trimmed)), JsonElement.serializer())
            withContext(serial) {
                patchSession(rt, sessionId) { it.copy(title = trimmed) }
                publish()
            }
        }

    override suspend fun respond(
        machineId: String,
        approvalId: String,
        decision: String,
        message: String?,
        answers: Map<String, String>?,
    ): Result<Unit> = withMachine(machineId) { rt ->
        try {
            rt.connection.call(
                Methods.APPROVAL_RESPOND,
                encode(ApprovalRespondParams(approvalId, decision, message?.takeIf { it.isNotBlank() }, answers)),
                JsonElement.serializer(),
            )
        } catch (e: BatonException) {
            if (e.code == ErrorCodes.NOT_FOUND) {
                // Already answered elsewhere or expired (the bridge doesn't say which): drop the stale card.
                withContext(serial) {
                    resolveApproval(rt, approvalId, RepoEvent.ApprovalResolved.UNKNOWN, RepoEvent.ApprovalResolved.UNKNOWN)
                    publish()
                }
            }
            throw e
        }
        withContext(serial) {
            resolveApproval(rt, approvalId, decision, "phone")
            publish()
        }
    }

    override suspend fun projects(machineId: String): Result<List<Project>> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.PROJECTS_LIST, EmptyParams, ProjectsResult.serializer()).projects
        }

    override suspend fun listDir(machineId: String, path: String?): Result<FsListResult> =
        withMachine(machineId) { rt ->
            rt.connection.call(Methods.FS_LIST, encode(FsListParams(path)), FsListResult.serializer())
        }

    override suspend fun setAwayMode(machineId: String, mode: AwayMode): Result<BridgeSettings> =
        updateSettings(machineId, SettingsUpdateParams(awayMode = mode))

    override suspend fun setCodexSharedServer(machineId: String, enabled: Boolean): Result<BridgeSettings> =
        updateSettings(machineId, SettingsUpdateParams(codexSharedServer = enabled))

    private suspend fun updateSettings(machineId: String, params: SettingsUpdateParams): Result<BridgeSettings> =
        withMachine(machineId) { rt ->
            val result = rt.connection.call(Methods.SETTINGS_UPDATE, encode(params), SettingsResult.serializer())
            withContext(serial) {
                rt.settings = result.settings
                machinesDirty = true
                saveCacheSoon(rt)
                publish()
            }
            result.settings
        }

    override suspend fun setHooksInstalled(machineId: String, installed: Boolean): Result<MachineInfo> =
        withMachine(machineId) { rt ->
            val result = rt.connection.call(
                if (installed) Methods.HOOKS_INSTALL else Methods.HOOKS_UNINSTALL,
                EmptyParams,
                MachineResult.serializer(),
                HOOKS_TIMEOUT_MS,
            )
            withContext(serial) {
                rt.info = result.machine
                followMachineInfo(rt, result.machine, workingHost = null)
                machinesDirty = true
                saveCacheSoon(rt)
                publish()
            }
            result.machine
        }

    private suspend fun <T> withMachine(machineId: String, block: suspend (MachineRuntime) -> T): Result<T> =
        batonResult {
            val rt = withContext(serial) { runtimes[machineId] }
                ?: throw BatonException(ErrorCodes.NOT_FOUND, "That computer isn't paired anymore.")
            block(rt)
        }

    // ==================================================================================== pairing

    override suspend fun pair(link: PairingLink): Result<PairedMachine> = batonResult {
        // Anyone can write a link with a paired computer's id (ids are in every link and mDNS record): refuse to swap
        // its certificate before the one-time code is spent.
        withContext(serial) { runtimes[link.machineId]?.paired }?.let { requireTrusted(it, link.fingerprint) }
        val identity = withContext(Dispatchers.IO) { device.pairDevice() }
        val success = pairing.pair(link.hosts, link.port, link.fingerprint, link.code, identity, link.name)
        if (success.response.machine.id != link.machineId) {
            throw BatonException("bad_response", wrongComputerMessage(link.name))
        }
        addPairedMachine(
            response = success.response,
            hosts = link.hosts.map(::normalizeHost).filter { it.isNotEmpty() }.distinct(),
            port = link.port,
            fingerprint = Fingerprints.normalize(link.fingerprint),
            workingHost = success.host,
            fallbackName = link.name,
        )
    }

    override suspend fun probeFingerprint(host: String, port: Int): Result<String> = batonResult {
        probeCertificateFingerprint(host, port)
    }

    override suspend fun pairManual(host: String, port: Int, code: String, fingerprint: String): Result<PairedMachine> =
        batonResult {
            val target = normalizeHost(host)
            val identity = withContext(Dispatchers.IO) { device.pairDevice() }
            val success = pairing.pair(listOf(target), port, fingerprint, code, identity, null)
            addPairedMachine(
                response = success.response,
                hosts = listOf(target),
                port = port,
                fingerprint = Fingerprints.normalize(fingerprint),
                workingHost = success.host,
                fallbackName = target,
            )
        }

    private suspend fun addPairedMachine(
        response: PairResponse,
        hosts: List<String>,
        port: Int,
        fingerprint: String,
        workingHost: String,
        fallbackName: String,
    ): PairedMachine = withContext(serial) {
        val info = response.machine
        val existing = runtimes[info.id]
        // Re-pairing the same computer (new addresses, a new token) updates it in place; a different certificate never.
        existing?.let { requireTrusted(it.paired, fingerprint) }
        val customName = existing?.nameCustom == true
        val name = when {
            existing != null && customName -> existing.paired.name
            info.name.isNotBlank() -> info.name
            fallbackName.isNotBlank() -> fallbackName
            info.hostname.isNotBlank() -> info.hostname
            else -> workingHost
        }
        val pairedHosts = hosts.ifEmpty { listOf(workingHost) }
        val paired = PairedMachine(
            id = info.id,
            name = name,
            hosts = pairedHosts,
            port = port,
            fingerprint = fingerprint,
            token = response.token,
            deviceId = response.deviceId,
            pairedAt = existing?.paired?.pairedAt ?: System.currentTimeMillis(),
            lastHost = workingHost,
            os = info.os,
            // The pairing response lists the bridge's addresses too (e.g. Tailscale for a hand-typed LAN pairing).
            learnedHosts = mergeLearnedHosts(info.hosts, existing?.paired?.learnedHosts.orEmpty(), pairedHosts),
        )
        store.upsert(paired, customName, existing?.pendingName)
        // Re-read after the suspension: the set of machines may have changed meanwhile.
        val rt = runtimes[info.id]?.also {
            it.paired = paired
            it.revoked = false
            it.connection.update(paired)
        } ?: MachineRuntime(paired, nameCustom = customName).also { runtimes[it.id] = it }
        rt.info = info
        rt.connection.setRepoWants(wantsConnections)
        rt.connection.retryNow()
        machinesDirty = true
        linksDirty = true
        updateNsd()
        publish()
        paired
    }

    /** Throws [BatonException.ALREADY_PAIRED] unless [existing] already trusts the certificate [fingerprint]. */
    private fun requireTrusted(existing: PairedMachine, fingerprint: String) {
        if (!existing.trustsCertificate(fingerprint)) {
            throw BatonException(BatonException.ALREADY_PAIRED, alreadyPairedMessage(existing.name))
        }
    }

    override fun pairedComputer(machineId: String): PairedMachine? =
        _machines.value.firstOrNull { it.id == machineId }?.machine

    override suspend fun renameMachine(machineId: String, name: String): Result<Unit> = batonResult {
        val clean = MachineNames.clean(name)
        val rt = withContext(serial) { runtimes[machineId] }
            ?: throw BatonException(ErrorCodes.NOT_FOUND, "That computer isn't paired anymore.")
        if (withContext(serial) { rt.connection.isReady }) {
            val renamed = try {
                rt.connection.call(Methods.MACHINE_RENAME, encode(MachineRenameParams(clean)), MachineResult.serializer())
            } catch (e: BatonException) {
                when {
                    e.isUnknownMethod() -> {
                        val shown = withContext(serial) { keepNameOnPhone(rt, clean, sendLater = false) }
                        throw BatonException(BatonException.SAVED_ON_PHONE, savedOnPhoneOldBridge(shown))
                    }
                    e.isUnreachable() -> null // went offline meanwhile: keep it for the next connection
                    else -> throw e
                }
            }
            if (renamed != null) {
                withContext(serial) { adoptBridgeName(rt, renamed.machine) }
                return@batonResult
            }
        }
        withContext(serial) {
            keepNameOnPhone(rt, clean, sendLater = true)
            pushPendingName(rt) // still connected after a slow answer: try again now (else on the next connection)
        }
        throw BatonException(BatonException.SAVED_ON_PHONE, MachineNames.SAVED_ON_PHONE_MESSAGE)
    }

    /**
     * The name lives on this phone: the computer is offline ([sendLater]: send it on the next connection) or its
     * bridge can't rename. Returns the name shown now.
     */
    private fun keepNameOnPhone(rt: MachineRuntime, clean: String, sendLater: Boolean): String {
        if (runtimes[rt.id] !== rt) return rt.paired.name
        val shown = when {
            clean.isNotEmpty() -> clean
            // "" while offline: show the host name the bridge will restore.
            sendLater -> rt.info?.hostname?.takeIf { it.isNotBlank() }?.let(MachineNames::fromHostname) ?: rt.paired.name
            // "" on an old bridge: follow the computer's own name again (as before machine.rename).
            else -> rt.info?.name?.takeIf { it.isNotBlank() } ?: rt.paired.name
        }
        rt.nameCustom = sendLater || clean.isNotEmpty()
        rt.pendingName = if (sendLater) clean else null
        setPairedName(rt, shown)
        persistName(rt)
        publish()
        return shown
    }

    /** The bridge renamed the computer: follow its name from now on. */
    private fun adoptBridgeName(rt: MachineRuntime, info: MachineInfo) {
        if (runtimes[rt.id] !== rt) return
        rt.info = info
        rt.nameCustom = false
        rt.pendingName = null
        machinesDirty = true
        followMachineInfo(rt, info, workingHost = null)
        persistName(rt)
        saveCacheSoon(rt)
        publish()
    }

    /** A name saved on this phone while the computer was offline: send it now that the link is up. */
    private fun pushPendingName(rt: MachineRuntime) {
        val pending = rt.pendingName ?: return
        if (rt.renameInFlight) return
        rt.renameInFlight = true
        val sent = rt.connection.callIfReady(
            Methods.MACHINE_RENAME,
            encode(MachineRenameParams(pending)),
            MachineResult.serializer(),
            MachineConnection.DEFAULT_TIMEOUT_MS,
            onResult = { result ->
                rt.renameInFlight = false
                when (rt.pendingName) {
                    pending -> adoptBridgeName(rt, result.machine)
                    null -> Unit // renamed again online meanwhile; that answer wins
                    else -> pushPendingName(rt) // renamed again while this was in flight: send the newer name
                }
            },
            onError = { e ->
                rt.renameInFlight = false
                if (runtimes[rt.id] === rt && rt.pendingName == pending && !e.isUnreachable()) {
                    // Too old to rename, or the name was refused: it stays a name on this phone only.
                    Log.w(TAG, "${rt.paired.name} didn't take the new name: ${e.message}")
                    rt.pendingName = null
                    machinesDirty = true
                    persistName(rt)
                    publish()
                }
            },
        )
        if (!sent) rt.renameInFlight = false
    }

    private fun setPairedName(rt: MachineRuntime, name: String) {
        if (rt.paired.name != name) {
            rt.paired = rt.paired.copy(name = name)
            rt.connection.update(rt.paired)
            renameInInbox(rt.id, name)
            linksDirty = true
        }
        machinesDirty = true
    }

    private fun persistName(rt: MachineRuntime) {
        val id = rt.id
        val name = rt.paired.name
        val custom = rt.nameCustom
        val pending = rt.pendingName
        scope.launch {
            try {
                store.update(id) { it.copy(name = name, nameCustom = custom, pendingName = pending) }
            } catch (e: BatonException) {
                Log.w(TAG, "Couldn't save the name of $name: ${e.message}")
            }
        }
    }

    override suspend fun forgetMachine(machineId: String) {
        val removed = withContext(serial) {
            val rt = runtimes.remove(machineId) ?: return@withContext false
            rt.connection.dispose()
            rt.saveJob?.cancel()
            rt.saveJob = null
            for (approvalId in rt.approvals.keys) emitResolved(rt, approvalId, CANCELLED, CANCELLED)
            unread.forgetMachine(machineId)
            if (_inbox.value.any { it.machineId == machineId }) {
                _inbox.value = _inbox.value.filterNot { it.machineId == machineId }
                persistInbox()
            }
            for (holder in holdersOf(machineId)) {
                holder.loading = false
                holder.error = "This computer was removed from Baton."
                holder.source.forget()
                holder.dirty = true
            }
            recentTranscripts.keys.removeAll { it.startsWith("$machineId/") }
            transcriptSavedAt.keys.removeAll { it.startsWith("$machineId/") }
            pendingEvents += RepoEvent.MachineForgotten(machineId)
            machinesDirty = true
            linksDirty = true
            updateNsd()
            publish()
            true
        }
        if (!removed) return
        withContext(NonCancellable) {
            try {
                store.remove(machineId)
            } catch (e: BatonException) {
                Log.w(TAG, "Couldn't delete the pairing: ${e.message}")
            }
            cache.delete(machineId)
            // After any copy still queued for that computer (same single-threaded dispatcher).
            withContext(transcriptIo) {
                try {
                    transcriptCache.deleteMachine(machineId)
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't delete saved transcripts of $machineId", e)
                }
            }
        }
    }

    // ==================================================================================== cache

    private fun saveCacheSoon(rt: MachineRuntime, immediately: Boolean = false) {
        if (immediately) {
            rt.saveJob?.cancel()
            rt.saveJob = scope.launch { saveCache(rt) }
            return
        }
        if (rt.saveJob?.isActive == true) return
        rt.saveJob = scope.launch {
            delay(CACHE_SAVE_DELAY_MS)
            saveCache(rt)
        }
    }

    private suspend fun saveCache(rt: MachineRuntime) {
        if (runtimes[rt.id] !== rt) return
        val snapshot = MachineSnapshot(
            savedAt = System.currentTimeMillis(),
            info = rt.info,
            settings = rt.settings,
            sessions = rt.sessions.values.sortedByDescending { it.updatedAt }.take(MAX_CACHED_SESSIONS),
            lastSeen = rt.lastSeen,
            latencyMs = rt.latencyMs,
            activeHost = rt.activeHost,
            unread = unread.sessionIdsFor(rt.id),
            announcedApprovals = rt.announced.toList(),
        )
        rt.saveJob = null
        withContext(NonCancellable) { cache.save(rt.id, snapshot) }
    }

    // ==================================================================================== helpers

    private inline fun <reified T> encode(value: T): JsonElement = BatonJson.encodeToJsonElement(value)

    private suspend fun <T> batonResult(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: BatonException) {
        Result.failure(e)
    } catch (e: Exception) {
        Log.e(TAG, "Unexpected failure", e)
        Result.failure(BatonException(ErrorCodes.INTERNAL, e.message ?: "Something went wrong."))
    }

    private inner class MachineRuntime(var paired: PairedMachine, var nameCustom: Boolean) {
        val id: String = paired.id
        val connection = MachineConnection(paired, this@BatonRepositoryImpl, scope, serial, clients)
        var info: MachineInfo? = null
        var settings: BridgeSettings? = null
        var latencyMs: Long? = null
        var lastSeen: Long? = null
        var activeHost: String? = null
        val sessions = HashMap<String, Session>()
        val approvals = LinkedHashMap<String, Approval>()
        val announced = HashSet<String>()
        var sessionsFromCache = false
        var cacheSavedAt = 0L
        var hadLiveSnapshot = false
        var helloInProgress = false
        var saveJob: Job? = null

        /**
         * The computer revoked this phone ([onRevoked]): nothing about it is kept or saved on this phone until it is
         * paired again.
         */
        var revoked = false

        /** Renamed on this phone while offline: send with `machine.rename` on the next connection ("" = host name). */
        var pendingName: String? = null
        var renameInFlight = false

        fun toState() = MachineState(
            machine = paired,
            link = connection.publicState,
            info = info,
            settings = settings,
            latencyMs = if (connection.publicState == LinkState.Online) latencyMs else null,
            lastSeen = lastSeen,
            activeHost = activeHost,
            error = connection.publicError,
            nameSyncPending = pendingName != null,
        )
    }

    private class TranscriptHolder(val machineId: String, val sessionId: String) {
        val key = "$machineId/$sessionId"
        val buffer = TranscriptBuffer()
        val state = MutableStateFlow(TranscriptState())
        var refs = 0
        var releaseJob: Job? = null
        var retryJob: Job? = null
        var subscribedGeneration = -1
        var subscribing = false
        var buffered: MutableList<Pair<String, Any>>? = null
        var loading = true
        var loadingMore = false
        var error: String? = null
        var olderError: String? = null
        var dirty = true
        var lastPublishNs = 0L
        var publishJob: Job? = null
        var lastTickNs = 0L

        /** Saved copy or live data, and the rules between them. */
        val source = TranscriptSource()

        /** Live content changed since the last saved copy. */
        var unsaved = false

        /** The disk copy is being read. */
        var diskLoadPending = false
    }

    /** Who this phone is, for pairing and `hello`. */
    private class DeviceIdentity(private val context: Context) {
        val deviceName: String by lazy {
            val configured = try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: Exception) {
                null
            }
            configured?.trim()?.takeIf { it.isNotEmpty() } ?: Build.MODEL.orEmpty().ifBlank { "Android phone" }
        }

        val appVersion: String by lazy {
            try {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
            } catch (_: PackageManager.NameNotFoundException) {
                "0"
            }
        }

        fun pairDevice() = PairDevice(
            name = deviceName,
            model = Build.MODEL.orEmpty().ifBlank { "Android" },
            platform = "android",
            appVersion = appVersion,
        )
    }

    private companion object {
        const val TAG = "BatonRepository"
        const val CANCELLED = "cancelled"
        const val TAIL_LIMIT = 200
        const val HISTORY_PAGE = 100
        const val SUBSCRIBE_TIMEOUT_MS = 30_000L
        const val SUBSCRIBE_RETRY_MS = 5_000L
        const val HOOKS_TIMEOUT_MS = 30_000L
        const val RELEASE_GRACE_MS = 5_000L
        const val TRANSCRIPT_FRAME_NS = 33_000_000L
        const val TICK_INTERVAL_NS = 90_000_000L
        const val MAX_CACHED_TRANSCRIPTS = 6
        const val HISTORY_DIR = "baton_history"
        const val INBOX_FILE = "inbox.json"
        const val INBOX_SAVE_INTERVAL_MS = 1_000L
        const val TRANSCRIPTS_DIR = "baton_transcripts"
        const val TRANSCRIPT_RESAVE_MS = 60_000L
        const val MAX_CACHED_SESSIONS = 150
        const val MAX_TITLE = 200
        const val CACHE_SAVE_DELAY_MS = 4_000L
        const val CACHE_STATUS_MAX_AGE_MS = 24 * 60 * 60 * 1000L
        const val NSD_LINGER_MS = 20_000L

        fun key(machineId: String, id: String) = "$machineId/$id"

        val SESSION_ORDER: Comparator<SessionEntry> =
            compareByDescending<SessionEntry> { it.session.updatedAt }.thenBy { it.key }
        val APPROVAL_ORDER: Comparator<ApprovalEntry> =
            compareBy<ApprovalEntry> { it.approval.createdAt }.thenBy { it.key }
    }
}
