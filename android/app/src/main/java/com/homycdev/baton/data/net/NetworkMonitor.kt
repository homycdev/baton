package com.homycdev.baton.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Follows the default network. [onChange] is called (on a binder thread) whenever a default network
 * becomes available, with `switched = true` when it replaced another one (Wi-Fi ↔ cellular,
 * Tailscale VPN up/down): sockets bound to the old network may hang until a ping fails, so the
 * repository reconnects right away instead of waiting for backoff or ping timeouts.
 */
internal class NetworkMonitor(context: Context, private val onChange: (switched: Boolean) -> Unit) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val _available = MutableStateFlow(true)
    val available: StateFlow<Boolean> = _available

    @Volatile
    private var current: Network? = null

    /** The last default network seen, kept across onLost so lost-then-new also counts as a switch. */
    @Volatile
    private var last: Network? = null
    private var started = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = last
            current = network
            last = network
            _available.value = true
            onChange(previous != null && previous != network)
        }

        override fun onLost(network: Network) {
            if (current == network) {
                current = null
                _available.value = false
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        val cm = connectivity ?: return
        try {
            _available.value = cm.activeNetwork != null
            cm.registerDefaultNetworkCallback(callback)
        } catch (e: RuntimeException) {
            // SecurityException on some OEM builds / too many callbacks: degrade to "always try".
            Log.w(TAG, "Network callback unavailable: ${e.message}")
            _available.value = true
        }
    }

    private companion object {
        const val TAG = "BatonNetwork"
    }
}
