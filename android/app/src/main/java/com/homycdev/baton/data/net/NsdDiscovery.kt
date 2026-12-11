package com.homycdev.baton.data.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** A bridge seen on the local network (`_baton._tcp`, TXT `id`, `name`, `fp` = first 16 hex of the pin). */
internal data class NearbyBridge(
    val machineId: String,
    val name: String,
    val fingerprintPrefix: String,
    val hosts: List<String>,
    val port: Int,
    val seenAt: Long,
)

/**
 * mDNS discovery of Baton bridges (docs/PROTOCOL.md §1.1). Used to refresh the addresses of
 * already-paired computers after DHCP changes; results are hints only, every connection is still
 * pinned to the paired certificate. Runs only while the repository asks for it (a paired computer
 * is unreachable and the app is active). Thread-safe.
 */
internal class NsdDiscovery(
    context: Context,
    private val scope: CoroutineScope,
    private val onFound: (NearbyBridge) -> Unit,
) {
    private val nsd: NsdManager? = context.getSystemService(NsdManager::class.java)
    private val found = ConcurrentHashMap<String, NearbyBridge>()
    private val lock = Any()
    private var enabled = false
    private var listener: NsdManager.DiscoveryListener? = null
    private var retryJob: Job? = null

    // API < 34: resolveService handles one request at a time.
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    // API 34+: one ServiceInfoCallback per service name (kept as Any to avoid loading the type early).
    private val watchers = HashMap<String, Any>()

    /** Addresses learned for a paired machine whose TXT fingerprint prefix matches its pin. */
    fun addressesFor(machineId: String, fingerprint: String): List<String> {
        val bridge = found[machineId] ?: return emptyList()
        if (bridge.fingerprintPrefix.isNotEmpty() && !fingerprint.startsWith(bridge.fingerprintPrefix)) return emptyList()
        return bridge.hosts
    }

    fun setEnabled(on: Boolean) = synchronized(lock) {
        if (nsd == null || on == enabled) return@synchronized
        enabled = on
        if (on) startLocked() else stopLocked()
    }

    private fun startLocked() {
        val manager = nsd ?: return
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS discovery failed to start ($errorCode)")
                synchronized(lock) {
                    if (listener === this) listener = null
                    scheduleRetryLocked()
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!isBatonService(serviceInfo.serviceType)) return
                resolve(serviceInfo)
            }

            // Keep the last known addresses: they are only hints, and losing a record is common.
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        }
        listener = discovery
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (e: RuntimeException) {
            Log.w(TAG, "mDNS discovery unavailable: ${e.message}")
            listener = null
            scheduleRetryLocked()
        }
    }

    private fun stopLocked() {
        retryJob?.cancel()
        retryJob = null
        val manager = nsd ?: return
        listener?.let {
            try {
                manager.stopServiceDiscovery(it)
            } catch (_: RuntimeException) {
                // not running
            }
        }
        listener = null
        resolveQueue.clear()
        resolving = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            watchers.values.forEach { Api34.unwatch(manager, it) }
        }
        watchers.clear()
    }

    private fun scheduleRetryLocked() {
        if (!enabled || retryJob?.isActive == true) return
        retryJob = scope.launch {
            delay(RETRY_MS)
            synchronized(lock) {
                retryJob = null
                if (enabled && listener == null) startLocked()
            }
        }
    }

    private fun resolve(info: NsdServiceInfo) = synchronized(lock) {
        if (!enabled) return@synchronized
        val manager = nsd ?: return@synchronized
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val key = info.serviceName ?: return@synchronized
            if (watchers.containsKey(key)) return@synchronized
            val watcher = Api34.watch(manager, info, { handleResolved(it) }) {
                synchronized(lock) { watchers.remove(key) }
            } ?: return@synchronized
            watchers[key] = watcher
        } else {
            resolveQueue.addLast(info)
            if (!resolving) resolveNextLocked()
        }
    }

    @Suppress("DEPRECATION") // resolveService is the only resolver before API 34
    private fun resolveNextLocked() {
        val manager = nsd ?: return
        val next = resolveQueue.removeFirstOrNull()
        if (next == null || !enabled) {
            resolving = false
            return
        }
        resolving = true
        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    synchronized(lock) { resolveNextLocked() }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    handleResolved(serviceInfo)
                    synchronized(lock) { resolveNextLocked() }
                }
            })
        } catch (e: RuntimeException) {
            Log.w(TAG, "mDNS resolve failed: ${e.message}")
            resolveNextLocked()
        }
    }

    private fun handleResolved(info: NsdServiceInfo) {
        val attributes: Map<String, ByteArray?> = info.attributes ?: emptyMap()
        fun text(key: String): String = attributes[key]?.decodeToString()?.trim().orEmpty()
        val machineId = text("id")
        if (machineId.isEmpty()) return
        val hosts = addressesOf(info)
        if (hosts.isEmpty()) return
        val bridge = NearbyBridge(
            machineId = machineId,
            name = text("name").ifEmpty { info.serviceName.orEmpty() },
            fingerprintPrefix = text("fp").lowercase(),
            hosts = hosts,
            port = info.port,
            seenAt = System.currentTimeMillis(),
        )
        val previous = found.put(machineId, bridge)
        if (previous == null || previous.hosts != bridge.hosts || previous.port != bridge.port) onFound(bridge)
    }

    private fun addressesOf(info: NsdServiceInfo): List<String> {
        val addresses: List<InetAddress> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        // IPv4 only: link-local IPv6 needs a scope id that URLs can't carry.
        return addresses
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && !it.isAnyLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    }

    private fun isBatonService(type: String?): Boolean = type?.contains("_baton._tcp") == true

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34 {
        private val direct = Executor { it.run() }

        fun watch(
            manager: NsdManager,
            info: NsdServiceInfo,
            onUpdated: (NsdServiceInfo) -> Unit,
            onGone: () -> Unit,
        ): Any? {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = onGone()
                override fun onServiceUpdated(serviceInfo: NsdServiceInfo) = onUpdated(serviceInfo)
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            return try {
                manager.registerServiceInfoCallback(info, direct, callback)
                callback
            } catch (e: RuntimeException) {
                Log.w(TAG, "mDNS watch failed: ${e.message}")
                null
            }
        }

        fun unwatch(manager: NsdManager, watcher: Any) {
            val callback = watcher as? NsdManager.ServiceInfoCallback ?: return
            try {
                manager.unregisterServiceInfoCallback(callback)
            } catch (_: RuntimeException) {
                // already unregistered
            }
        }
    }

    private companion object {
        const val TAG = "BatonNsd"
        const val SERVICE_TYPE = "_baton._tcp"
        const val RETRY_MS = 30_000L
    }
}
