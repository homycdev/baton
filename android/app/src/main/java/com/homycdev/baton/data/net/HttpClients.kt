package com.homycdev.baton.data.net

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.time.Duration
import kotlin.coroutines.resumeWithException

/**
 * OkHttp clients for bridges. Every client is pinned to one bridge certificate; none uses the
 * platform trust store (which also keeps the system CA store from being loaded at all).
 * Build clients off the main thread.
 */
internal class HttpClients {
    private val dispatcher = Dispatcher().apply {
        maxRequests = 64
        // Each WebSocket keeps its call "running"; a few machines × staggered host attempts.
        maxRequestsPerHost = 16
    }

    private fun pinnedBuilder(fingerprint: String): OkHttpClient.Builder {
        val trustManager = PinnedTrustManager(fingerprint)
        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .sslSocketFactory(trustManager.sslContext().socketFactory, trustManager)
            // Identity = the pinned leaf certificate; addresses legitimately change.
            .hostnameVerifier(PinnedHostnameVerifier(trustManager))
            // Bridges are on the LAN / tailnet: never route them through a configured HTTP proxy.
            .proxy(Proxy.NO_PROXY)
            // Host rotation and backoff are done by MachineConnection, not inside OkHttp.
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
    }

    /** For `wss://host:port/ws`: no read timeout (pings detect dead peers). */
    fun webSocket(fingerprint: String): OkHttpClient = pinnedBuilder(fingerprint)
        .connectTimeout(Duration.ofSeconds(6))
        .readTimeout(Duration.ZERO)
        .writeTimeout(Duration.ofSeconds(15))
        .pingInterval(Duration.ofSeconds(20))
        .webSocketCloseTimeout(Duration.ofSeconds(3))
        .build()

    /** For pairing (`GET /`, `POST /pair`): short timeouts so unreachable hosts fail fast. */
    fun http(fingerprint: String): OkHttpClient = pinnedBuilder(fingerprint)
        .connectTimeout(Duration.ofSeconds(4))
        .readTimeout(Duration.ofSeconds(10))
        .writeTimeout(Duration.ofSeconds(10))
        .callTimeout(Duration.ofSeconds(15))
        .build()
}

/** Suspend until the call completes; cancelling the coroutine cancels the call. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, value, _ -> value.close() }
        }
    })
}

/** `[::1]`-style bracketing for IPv6 literals in URLs. */
internal fun urlHost(host: String): String =
    if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

internal fun webSocketUrl(host: String, port: Int): String = "wss://${urlHost(host)}:$port/ws"

internal fun httpsUrl(host: String, port: Int, path: String): String = "https://${urlHost(host)}:$port$path"

/**
 * Canonical host from user input: drops a scheme, path, brackets and a `:port` suffix
 * ("https://192.168.1.4:22866/" → "192.168.1.4", "[fe80::1]" → "fe80::1").
 */
internal fun normalizeHost(input: String): String {
    var host = input.trim()
    host = host.substringAfter("://", host)
    host = host.substringBefore('/')
    host = host.substringAfter('@', host)
    if (host.startsWith("[")) return host.substringAfter('[').substringBefore(']').trim()
    if (host.count { it == ':' } == 1) host = host.substringBefore(':')
    return host.trim().trimEnd('.')
}

/** Most learned addresses kept for one paired computer (the addresses saved at pairing are extra). */
internal const val MAX_LEARNED_HOSTS = 8

/**
 * A paired computer's learned addresses once its bridge reported [reported] (MachineInfo.hosts, best
 * first): those first, then earlier learned ones it no longer reports (a laptop away from home keeps
 * its home address), at most [max]. Addresses saved at pairing ([paired]) are left out: they are kept
 * separately and never dropped, so learning can't push out an address typed in by hand. Blank entries
 * are ignored, and [learned] comes back unchanged when nothing usable was reported (older bridges).
 */
internal fun mergeLearnedHosts(
    reported: List<String>,
    learned: List<String>,
    paired: List<String> = emptyList(),
    max: Int = MAX_LEARNED_HOSTS,
): List<String> {
    val fresh = reported.map(::normalizeHost).filter { it.isNotEmpty() }
    if (fresh.isEmpty()) return learned
    val saved = paired.toSet()
    return (fresh + learned).distinct().filterNot { it in saved }.take(max)
}
