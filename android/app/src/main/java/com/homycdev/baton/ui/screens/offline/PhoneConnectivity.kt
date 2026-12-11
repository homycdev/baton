package com.homycdev.baton.ui.screens.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest

/**
 * Whether this phone has a network at all, as opposed to whether a computer answers. Any default network counts
 * (a Wi-Fi without internet still reaches a computer at home), so "offline" means no network: airplane mode, no
 * signal, Wi-Fi and mobile data off.
 */
internal object PhoneConnectivity {
    /** Switching Wi-Fi ↔ mobile data drops the old network a moment before the new one arrives. */
    const val OFFLINE_GRACE_MS = 1_500L

    /** One-off check (a binder call, no disk I/O). Unknown counts as online, so nobody is wrongly told they're offline. */
    fun isOnlineNow(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm == null || cm.activeNetwork != null
    } catch (e: RuntimeException) {
        true
    }

    /** True / false now and on every change of the default network. */
    fun changes(context: Context): Flow<Boolean> = callbackFlow {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) {
            trySend(true)
            awaitClose { }
            return@callbackFlow
        }
        // Callbacks of one NetworkCallback arrive one after another on the connectivity thread.
        var current: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                current = network
                trySend(true)
            }

            override fun onLost(network: Network) {
                if (current == null || current == network) {
                    current = null
                    trySend(false)
                }
            }
        }
        val registered = try {
            trySend(cm.activeNetwork != null)
            cm.registerDefaultNetworkCallback(callback)
            true
        } catch (e: RuntimeException) {
            // SecurityException on some builds, or too many callbacks: never claim the phone is offline.
            trySend(true)
            false
        }
        awaitClose {
            if (registered) {
                try {
                    cm.unregisterNetworkCallback(callback)
                } catch (_: RuntimeException) {
                    // already unregistered
                }
            }
        }
    }.distinctUntilChanged()

    /** Going offline counts only after [graceMs]; coming back counts at once. */
    fun debounced(source: Flow<Boolean>, graceMs: Long = OFFLINE_GRACE_MS): Flow<Boolean> =
        source
            .transformLatest { online ->
                if (!online) delay(graceMs)
                emit(online)
            }
            .distinctUntilChanged()
}

/** Whether this phone has a network, followed while the screen is started. Starts as online. */
@Composable
internal fun rememberPhoneOnline(): Boolean {
    val context = LocalContext.current.applicationContext
    val flow = remember(context) {
        PhoneConnectivity.debounced(PhoneConnectivity.changes(context)).flowOn(Dispatchers.Default)
    }
    val online by flow.collectAsStateWithLifecycle(initialValue = true)
    return online
}
