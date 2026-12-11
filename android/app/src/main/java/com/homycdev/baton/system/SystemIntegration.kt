package com.homycdev.baton.system

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.homycdev.baton.AppContainer
import com.homycdev.baton.BatonApp
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.store.JsonListFile
import com.homycdev.baton.data.store.PersistedHistory
import com.homycdev.baton.ui.screens.fanout.FanOutStore
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import java.io.File

/**
 * Wires Baton into Android: notification channels, app visibility, the background connection
 * (foreground service + Live Update), notifications for repository events and the Quick
 * Settings tile.
 *
 * Connection policy:
 * * App visible → repository active; the foreground service is started (allowed only while
 *   visible) when "Background connection" is on and at least one computer is paired, so it is
 *   already running when the user leaves.
 * * App in the background → stays active while that service runs (or while a notification
 *   action / reply is being sent); otherwise deactivates after a short grace period.
 * * Demo mode keeps the background simulation for 10 minutes at most, so fake agents don't
 *   buzz a pocket indefinitely.
 */
object SystemIntegration {
    private const val TAG = "SystemIntegration"
    private const val HISTORY_DIR = "baton_history"
    private const val DECISIONS_FILE = "decisions.json"
    private const val FAN_OUTS_FILE = "fanouts_announced.json"
    private const val DECISIONS_SAVE_MS = 500L
    private const val BACKGROUND_GRACE_MS = 15_000L
    private const val DEMO_BACKGROUND_LIMIT_MS = 10 * 60_000L
    private const val TILE_DEBOUNCE_MS = 400L

    @Volatile
    private var container: AppContainer? = null

    @Volatile
    private var appContext: Context? = null

    /** App-lifetime scope on the main thread for system work (notifications, receivers). */
    internal val scope: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unexpected failure in system integration", e) },
    )

    /** Reads and writes of the history kept on this phone. */
    private val io: CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Unexpected storage failure", e) },
    )

    @Volatile
    internal var notifier: EventNotifier? = null
        private set

    /** Last value passed to [BatonRepository.setActive]. */
    @Volatile
    internal var repositoryActive: Boolean = false
        private set

    private val leases = MutableStateFlow(0)
    private val paused = MutableStateFlow(false)
    private val demoBackgroundExpired = MutableStateFlow(false)
    private val _serviceWanted = MutableStateFlow(false)

    /** Whether the background-connection service should be running (it stops itself otherwise). */
    internal val serviceWanted: StateFlow<Boolean> = _serviceWanted.asStateFlow()

    /**
     * Called once from BatonApp.onCreate: creates notification channels, observes app visibility
     * (foreground → repository active; background → keep active via ConnectionService when the
     * background-connection setting is on, else deactivate), posts notifications for repository
     * events and keeps the Live Update / foreground-service notification current.
     */
    fun start(app: Application, container: AppContainer) {
        if (this.container != null) return
        this.container = container
        this.appContext = app
        BatonNotifications.createChannels(app)
        // The Inbox's answered requests survive restarts (app-private, never backed up).
        DecisionLog.attach(historyFile(app, DECISIONS_FILE, DecisionRecord.serializer(), DECISIONS_SAVE_MS), io)
        scope.launch { observeProcessVisibility() }
        scope.launch { computeServiceWanted(container) }
        scope.launch { demoBackgroundTimer(container) }
        scope.launch { driveConnection(app, container) }
        notifier = EventNotifier(
            context = app,
            container = container,
            scope = scope,
            repositories = repositories(container),
            fanOutDecided = fanOutChoices(app),
            fanOutHistory = historyFile(app, FAN_OUTS_FILE, NotifiedFanOut.serializer(), 0),
        ).also { it.start() }
        scope.launch { refreshTileOnChange(app, container) }
    }

    private fun <T> historyFile(
        app: Application,
        name: String,
        serializer: KSerializer<T>,
        minIntervalMs: Long,
    ): PersistedHistory<T> =
        PersistedHistory(JsonListFile({ File(File(app.noBackupFilesDir, HISTORY_DIR), name) }, serializer), io, minIntervalMs)

    /** Fan-outs where the user kept a run or dismissed the fan-out (null until known): nothing left to announce. */
    private fun fanOutChoices(app: Application): StateFlow<Set<String>?> =
        FanOutStore.get(app).memory
            .map { memory -> memory?.choices?.keys }
            .stateIn(scope, SharingStarted.Eagerly, null)

    // ------------------------------------------------------------------------------- shared helpers

    /** The container, also when a component starts before [start] ran (it never should). */
    internal fun containerOrNull(context: Context): AppContainer? =
        container ?: (context.applicationContext as? BatonApp)?.let { app ->
            try {
                app.container
            } catch (e: UninitializedPropertyAccessException) {
                null
            }
        }

    /**
     * The repository to observe. Re-read whenever demo mode flips, in case the container swaps
     * implementations instead of delegating.
     */
    internal fun repositories(container: AppContainer): Flow<BatonRepository> =
        container.settings.settings
            .map { it.demoMode }
            .distinctUntilChanged()
            .map { container.repository }
            .distinctUntilChanged()

    internal fun machineName(machineId: String): String =
        container?.repository?.machines?.value?.firstOrNull { it.id == machineId }?.displayName.orEmpty()

    /** Keeps the repository connected while [block] runs (notification actions in the background). */
    internal suspend fun <T> withRepositoryActive(block: suspend () -> T): T {
        leases.update { it + 1 }
        try {
            return block()
        } finally {
            leases.update { it - 1 }
        }
    }

    /**
     * "Pause alerts" on the status notification: no background connection until Baton is opened again (or "Resume"
     * on the notice that says so).
     */
    internal fun pauseBackgroundConnection(context: Context) {
        paused.value = true
        BatonNotifications.post(context, null, BatonNotifications.ID_PAUSED, BatonNotifications.paused(context))
    }

    /**
     * "Resume" on the paused notice. A notification action may start the foreground service from the background;
     * if Android refuses anyway, it starts the next time Baton is opened.
     */
    internal fun resumeBackgroundConnection(context: Context) {
        paused.value = false
        BatonNotifications.cancel(context, null, BatonNotifications.ID_PAUSED)
        val c = container ?: return
        val wanted = c.settings.settings.value.backgroundConnection && c.repository.machines.value.isNotEmpty()
        if (wanted && !ConnectionService.running.value) ConnectionService.start(context)
    }

    internal fun onApprovalDismissed(key: String) {
        scope.launch { notifier?.onDismissed(key) }
    }

    // ------------------------------------------------------------------------------- policy

    private fun observeProcessVisibility() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    paused.value = false
                    // Opening Baton resumes; the notice may also be left over from before a restart.
                    appContext?.let { BatonNotifications.cancel(it, null, BatonNotifications.ID_PAUSED) }
                    ForegroundState.setAppVisible(true)
                }

                override fun onStop(owner: LifecycleOwner) {
                    ForegroundState.setAppVisible(false)
                }
            },
        )
    }

    private suspend fun computeServiceWanted(container: AppContainer) {
        combine(
            container.settings.settings,
            repositories(container).flatMapLatest { it.machines }.map { it.size }.distinctUntilChanged(),
            paused,
            demoBackgroundExpired,
        ) { settings, paired, isPaused, demoExpired ->
            settings.backgroundConnection && paired > 0 && !isPaused && !(settings.demoMode && demoExpired)
        }
            .distinctUntilChanged()
            .collect { _serviceWanted.value = it }
    }

    private suspend fun demoBackgroundTimer(container: AppContainer) {
        combine(ForegroundState.appVisible, container.settings.settings.map { it.demoMode }) { visible, demo -> !visible && demo }
            .distinctUntilChanged()
            .collectLatest { demoInBackground ->
                demoBackgroundExpired.value = false
                if (demoInBackground) {
                    delay(DEMO_BACKGROUND_LIMIT_MS)
                    demoBackgroundExpired.value = true
                }
            }
    }

    private data class ConnectionInputs(
        val visible: Boolean,
        val wanted: Boolean,
        val serviceRunning: Boolean,
        val leased: Boolean,
        val repository: BatonRepository,
    )

    private suspend fun driveConnection(app: Application, container: AppContainer) {
        var previous: BatonRepository? = null
        combine(
            ForegroundState.appVisible,
            serviceWanted,
            ConnectionService.running,
            leases.map { it > 0 }.distinctUntilChanged(),
            repositories(container),
        ) { visible, wanted, running, leased, repo -> ConnectionInputs(visible, wanted, running, leased, repo) }
            .distinctUntilChanged()
            .collectLatest { input ->
                val repo = input.repository
                previous?.takeIf { it !== repo }?.setActive(false)
                previous = repo
                when {
                    input.visible -> {
                        setActive(repo, true)
                        if (input.wanted && !input.serviceRunning) ConnectionService.start(app)
                    }
                    input.wanted && input.serviceRunning -> setActive(repo, true)
                    input.leased -> setActive(repo, true)
                    else -> {
                        delay(BACKGROUND_GRACE_MS)
                        setActive(repo, false)
                    }
                }
            }
    }

    private fun setActive(repo: BatonRepository, active: Boolean) {
        repositoryActive = active
        repo.setActive(active)
    }

    // ------------------------------------------------------------------------------- tile

    private suspend fun refreshTileOnChange(app: Application, container: AppContainer) {
        repositories(container)
            .flatMapLatest { repo ->
                combine(repo.machines, repo.sessions, repo.approvals) { m, s, a ->
                    StatusSummary.tile(StatusSummary.snapshot(m, s, a))
                }
            }
            .distinctUntilChanged()
            .debounce(TILE_DEBOUNCE_MS)
            .collect { BatonTileService.requestRefresh(app) }
    }
}
