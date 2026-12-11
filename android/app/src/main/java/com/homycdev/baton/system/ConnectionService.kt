package com.homycdev.baton.system

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.homycdev.baton.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground service (type connectedDevice) that keeps the bridge connections alive while Baton is
 * in the background, and owns the ongoing status notification. On Android 16+ that notification
 * is a promoted Live Update while agents are working (status-bar chip "3/7", "2 busy" or a timer;
 * a segmented ProgressStyle for a single plan). Requests waiting for the user are never promoted:
 * they have their own notifications, and the status notification stays quiet then. "Unpin" on the
 * Live Update demotes it until another session starts working. Updates are throttled, a user
 * dismissal is respected until something new happens, and the service stops itself when it isn't
 * wanted.
 */
class ConnectionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var inForeground = false
    private var disabled = false
    private var latest: Notification? = null
    private var shown: StatusPresentation? = null
    private var dismissedAt: StatusPresentation? = null

    /** The running sessions whose Live Update the user unpinned; null when nothing is unpinned. */
    private var unpinned: Set<SessionRef>? = null
    private var lastInput: Pair<StatusPresentation, StatusOptions>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _running.value = true
        val container = SystemIntegration.containerOrNull(this)
        if (container == null) {
            disabled = true
            return
        }
        scope.launch { renderStatus(container) }
        scope.launch { dismissals.collect { dismissedAt = shown } }
        scope.launch {
            unpins.collect {
                unpinned = (lastInput?.first ?: shown)?.running ?: emptySet()
                lastInput?.let { (p, opts) -> render(p, opts) }
            }
        }
        scope.launch {
            SystemIntegration.serviceWanted.collectLatest { wanted ->
                // Debounced: right after a cold start (sticky restart) settings and machines are still loading.
                if (!wanted) {
                    delay(STOP_DEBOUNCE_MS)
                    stopNow()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService() must be answered with startForeground(), even when stopping.
        val foreground = enterForeground()
        if (!foreground || disabled) {
            stopNow()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // connectedDevice has no time limit; defensive in case the platform ever imposes one.
        stopNow()
    }

    override fun onDestroy() {
        scope.cancel()
        _running.value = false
        super.onDestroy()
    }

    private fun enterForeground(): Boolean {
        val notification = latest ?: BatonNotifications.status(this, PLACEHOLDER, promote = false, demo = false)
        return try {
            ServiceCompat.startForeground(
                this,
                BatonNotifications.ID_STATUS,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
            )
            inForeground = true
            true
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (background start), missing prerequisites…
            Log.w(TAG, "Couldn't enter the foreground", e)
            false
        }
    }

    private suspend fun renderStatus(container: AppContainer) {
        val options = container.settings.settings
            .map { StatusOptions(liveUpdates = it.liveUpdates, demo = it.demoMode) }
            .distinctUntilChanged()
        SystemIntegration.repositories(container)
            .flatMapLatest { repo ->
                combine(repo.machines, repo.sessions, repo.approvals) { m, s, a ->
                    StatusSummary.presentation(StatusSummary.snapshot(m, s, a))
                }
            }
            .combine(options) { presentation, opts -> presentation to opts }
            .distinctUntilChanged()
            .conflate()
            .collect { (presentation, opts) ->
                render(presentation, opts)
                delay(MIN_UPDATE_INTERVAL_MS)
            }
    }

    private fun render(p: StatusPresentation, opts: StatusOptions) {
        lastInput = p to opts
        // Nothing running any more: the next session that starts gets its Live Update again.
        if (p.running.isEmpty()) unpinned = null
        val promote = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
            StatusSummary.shouldPromote(p, opts.liveUpdates, unpinned)
        if (promote) unpinned = null
        val notification = BatonNotifications.status(this, p, promote, opts.demo)
        latest = notification
        dismissedAt?.let { before ->
            // The user swiped the status away: stay out of sight until something new happens.
            if (!escalated(before, p)) return
            dismissedAt = null
        }
        shown = p
        if (inForeground) BatonNotifications.post(this, null, BatonNotifications.ID_STATUS, notification)
    }

    private fun escalated(before: StatusPresentation, now: StatusPresentation): Boolean =
        now.needsYou > before.needsYou || now.working > before.working || (now.active && !before.active)

    private fun stopNow() {
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf()
    }

    private data class StatusOptions(val liveUpdates: Boolean, val demo: Boolean)

    companion object {
        private const val TAG = "ConnectionService"
        private const val STOP_DEBOUNCE_MS = 3_000L

        /** Live Updates and the status bar don't need more than this; also stays under rate limits. */
        private const val MIN_UPDATE_INTERVAL_MS = 1_500L

        private val PLACEHOLDER = StatusPresentation(
            title = "Baton",
            publicTitle = "Baton",
            text = "Keeping your computers connected",
            chip = null,
            active = false,
            chronometerBase = null,
            progress = null,
            focus = null,
            needsYou = 0,
            working = 0,
        )

        private val _running = MutableStateFlow(false)

        /** True between onCreate and onDestroy. */
        internal val running: StateFlow<Boolean> = _running.asStateFlow()

        private val dismissals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        private val unpins = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        /** Only succeeds while Baton is visible (or otherwise exempt from background-start limits). */
        internal fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, ConnectionService::class.java))
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Background connection not started", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Background connection not allowed", e)
            false
        }

        internal fun onStatusDismissed() {
            dismissals.tryEmit(Unit)
        }

        /** "Unpin" on the Live Update: keep the status notification, without the status-bar chip, for these sessions. */
        internal fun onUnpin() {
            unpins.tryEmit(Unit)
        }
    }
}
