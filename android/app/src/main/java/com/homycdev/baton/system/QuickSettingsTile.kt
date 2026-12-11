package com.homycdev.baton.system

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.homycdev.baton.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What happened when Baton asked to add its Quick Settings tile. */
internal enum class TileAddResult { Added, AlreadyAdded, NotAdded, Unavailable }

/** Maps `StatusBarManager.TILE_ADD_REQUEST_*` codes (API 33). */
internal fun tileAddResult(code: Int): TileAddResult = when (code) {
    2 -> TileAddResult.Added // TILE_ADD_REQUEST_RESULT_TILE_ADDED
    1 -> TileAddResult.AlreadyAdded // TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
    0 -> TileAddResult.NotAdded // TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED
    else -> TileAddResult.Unavailable // TILE_ADD_REQUEST_ERROR_* (1000..1005)
}

/** A short line for the result, shown where the user asked. */
internal fun tileAddMessage(result: TileAddResult): String = when (result) {
    TileAddResult.Added -> "Added to Quick Settings"
    TileAddResult.AlreadyAdded -> "Already in your Quick Settings"
    TileAddResult.NotAdded -> "Not added. You can add it later in Settings."
    TileAddResult.Unavailable -> "Android couldn't add the tile. Edit your Quick Settings to add Baton."
}

/**
 * The Baton Quick Settings tile: asks Android to add it (the system "Add tile" dialog, Android 13+) and remembers
 * whether it is in the user's Quick Settings (from the request's answer and from the tile's own add / remove
 * callbacks), so Settings can say so.
 */
internal object QuickSettingsTile {
    private const val TAG = "QuickSettingsTile"
    private const val PREFS = "baton_system"
    private const val KEY_ADDED = "qs_tile_added"

    /** Android 13+ can show the "Add tile" dialog; older releases only have the Quick Settings editor. */
    val canRequest: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    private val _added = MutableStateFlow<Boolean?>(null)

    /** Whether the tile is in Quick Settings: null until known. */
    val added: StateFlow<Boolean?> = _added.asStateFlow()

    @Volatile
    private var loaded = false

    /** Reads the remembered state (once, off the main thread). */
    suspend fun load(context: Context) {
        if (loaded) return
        val stored = withContext(Dispatchers.IO) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.contains(KEY_ADDED)) prefs.getBoolean(KEY_ADDED, false) else null
        }
        loaded = true
        if (_added.value == null) _added.value = stored
    }

    /** The tile was added, removed or shown: remember it (written off the main thread). */
    fun markAdded(context: Context, isAdded: Boolean) {
        if (_added.value == isAdded) return
        _added.value = isAdded
        val app = context.applicationContext
        SystemIntegration.scope.launch(Dispatchers.IO) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ADDED, isAdded).apply()
        }
    }

    /** Shows Android's "Add tile" dialog (must be called while Baton is in front). */
    fun request(context: Context, onResult: (TileAddResult) -> Unit) {
        if (!canRequest) {
            onResult(TileAddResult.Unavailable)
            return
        }
        requestApi33(context, onResult)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun requestApi33(context: Context, onResult: (TileAddResult) -> Unit) {
        val manager = context.getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            onResult(TileAddResult.Unavailable)
            return
        }
        try {
            manager.requestAddTileService(
                ComponentName(context, BatonTileService::class.java),
                context.getString(R.string.tile_label),
                Icon.createWithResource(context, R.drawable.ic_stat_baton),
                ContextCompat.getMainExecutor(context),
            ) { code ->
                val result = tileAddResult(code)
                if (result == TileAddResult.Added || result == TileAddResult.AlreadyAdded) markAdded(context, true)
                onResult(result)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't ask to add the tile", e)
            onResult(TileAddResult.Unavailable)
        }
    }
}
