package com.homycdev.baton.system

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.homycdev.baton.R
import com.homycdev.baton.ui.nav.IntentRoutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

/**
 * Quick Settings tile: a glanceable "1 needs you" / "2 working" / "All quiet". Active (highlighted)
 * while something waits for the user. A tap opens the waiting session when there is exactly one,
 * otherwise the Inbox (or Computers when nothing is paired). Declared with ACTIVE_TILE, so it only
 * listens while shown or when [requestRefresh] asks for an update. Its add / remove callbacks tell
 * [QuickSettingsTile] whether it is in Quick Settings (Settings offers to add it otherwise).
 */
class BatonTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listening: Job? = null
    private var model: TileModel? = null

    override fun onTileAdded() {
        super.onTileAdded()
        QuickSettingsTile.markAdded(this, true)
    }

    override fun onTileRemoved() {
        QuickSettingsTile.markAdded(this, false)
        super.onTileRemoved()
    }

    override fun onStartListening() {
        super.onStartListening()
        // Only a tile in Quick Settings is ever shown.
        QuickSettingsTile.markAdded(this, true)
        val container = SystemIntegration.containerOrNull(this) ?: return
        listening?.cancel()
        listening = scope.launch {
            SystemIntegration.repositories(container)
                .flatMapLatest { repo ->
                    combine(repo.machines, repo.sessions, repo.approvals) { m, s, a ->
                        StatusSummary.tile(StatusSummary.snapshot(m, s, a))
                    }
                }
                .distinctUntilChanged()
                .collect(::render)
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        // An active tile may be clicked without having listened first: read the state fresh.
        val current = currentModel() ?: model
        if (isLocked) unlockAndRun { open(current) } else open(current)
    }

    private fun currentModel(): TileModel? {
        val repo = SystemIntegration.containerOrNull(this)?.repository ?: return null
        return StatusSummary.tile(StatusSummary.snapshot(repo.machines.value, repo.sessions.value, repo.approvals.value))
    }

    private fun render(m: TileModel) {
        model = m
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_label)
        tile.state = if (m.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.contentDescription = m.description
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = m.subtitle
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) tile.stateDescription = m.subtitle
        try {
            tile.updateTile()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Tile update failed", e)
        }
    }

    // The Intent form runs before Android 14 only; from 14 on (where it throws) the PendingIntent form is used.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun open(m: TileModel?) {
        val session = m?.session
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending: PendingIntent = when {
                    m?.target == TileTarget.Session && session != null ->
                        IntentRoutes.sessionPendingIntent(this, session.machineId, session.sessionId)
                    m?.target == TileTarget.Machines -> IntentRoutes.tabPendingIntent(this, IntentRoutes.TAB_MACHINES)
                    else -> IntentRoutes.tabPendingIntent(this, IntentRoutes.TAB_INBOX)
                }
                startActivityAndCollapse(pending)
            } else {
                val intent: Intent = when {
                    m?.target == TileTarget.Session && session != null ->
                        IntentRoutes.sessionIntent(this, session.machineId, session.sessionId)
                    m?.target == TileTarget.Machines -> IntentRoutes.tabIntent(this, IntentRoutes.TAB_MACHINES)
                    else -> IntentRoutes.tabIntent(this, IntentRoutes.TAB_INBOX)
                }
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't open Baton from the tile", e)
        }
    }

    companion object {
        private const val TAG = "BatonTileService"

        /** Asks the system to bind the tile so it can refresh (no-op when it isn't added). */
        internal fun requestRefresh(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, BatonTileService::class.java))
            } catch (e: RuntimeException) {
                // Not added to Quick Settings, or the system rejected the request: nothing to refresh.
            }
        }
    }
}
