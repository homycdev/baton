package com.homycdev.baton.data.net

import android.util.Log
import com.homycdev.baton.data.protocol.BatonJson
import com.homycdev.baton.data.protocol.ClientInfo
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.HelloParams
import com.homycdev.baton.data.protocol.HelloResult
import com.homycdev.baton.data.protocol.IncomingFrame
import com.homycdev.baton.data.protocol.Methods
import com.homycdev.baton.data.protocol.PingResult
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.PairedMachine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** What a [MachineConnection] reports to the repository. All calls happen on the serial dispatcher. */
internal interface ConnectionHost {
    val networkAvailable: StateFlow<Boolean>
    fun clientInfo(): ClientInfo
    fun candidateHosts(machine: PairedMachine): List<String>
    fun onPublicState(machineId: String, from: LinkState, to: LinkState, error: String?, silent: Boolean)

    /** Inline, in stream order: install the hello snapshot. */
    fun onHello(machineId: String, host: String, hello: HelloResult)

    /** After hello: re-subscribe transcripts etc. */
    fun onLinkReady(machineId: String)
    fun onLinkClosed(machineId: String)

    /** Inline, in stream order. [payload] is the typed event data. */
    fun onEvent(machineId: String, name: String, payload: Any)

    /** Event `seq` skipped numbers: state may be stale, resync. */
    fun onSeqGap(machineId: String)
    fun onLatency(machineId: String, latencyMs: Long)

    /** Publish state changed by the frames processed so far. */
    fun afterBatch()

    /**
     * The computer revoked this phone (`baton devices revoke` closes its link with 4001 "Device revoked"): drop what
     * is kept about it on this phone. Called before the link turns Unauthorized. A 401 alone doesn't mean this (a
     * reset bridge answers the same).
     */
    fun onRevoked(machineId: String) {}
}

/**
 * The link to one bridge: `wss://host:port/ws` with `Authorization: Bearer <token>`, TLS pinned to
 * the paired certificate (docs/PROTOCOL.md §1–2).
 *
 * * Hosts are raced happy-eyeballs style (last good host first, then paired hosts, then addresses
 *   learned via mDNS); the first socket to open wins.
 * * `hello` first; then request/response correlation by id with timeouts, events with `seq`, an
 *   app-level `ping` every 20 s for latency (and to detect dead links).
 * * Reconnects with exponential backoff + jitter (1–30 s), immediately when the network changes or
 *   [kick] is called; 401/403 parks the link as [LinkState.Unauthorized] (no retry loop).
 * * A link that drops after being online gets a short grace period before the machine is reported
 *   offline, so Wi-Fi ↔ cellular handovers don't flash "offline" (and don't buzz).
 *
 * Confined to the repository's serial dispatcher ([scope] must use [serial]); only [call] may be
 * invoked from elsewhere. Frames are decoded on OkHttp's reader thread and processed in order.
 */
internal class MachineConnection(
    initial: PairedMachine,
    private val host: ConnectionHost,
    private val scope: CoroutineScope,
    private val serial: CoroutineDispatcher,
    private val clients: HttpClients,
) {
    val machineId: String = initial.id

    var machine: PairedMachine = initial
        private set

    var publicState: LinkState = LinkState.Offline
        private set

    var publicError: String? = null
        private set

    /** Increments for every link that completes hello (transcript subscriptions belong to one link). */
    var generation: Int = 0
        private set

    val isReady: Boolean get() = ready.value != null

    private val ready = MutableStateFlow<Link?>(null)
    private var client: OkHttpClient? = null
    private var clientPin: String? = null
    private var loopJob: Job? = null
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private var resetBackoff = false

    /** Non-null = unauthorized (message); no retries until re-paired or retried by the user. */
    private var parked: String? = null
    private var current: Link? = null
    private var graceJob: Job? = null
    private var pendingFailure: Pair<LinkState, String?>? = null
    private var repoWants = false
    private var demand = 0
    private var lingerJob: Job? = null
    private var disposed = false

    init {
        if (initial.token.isEmpty()) {
            parked = lostCredentialsMessage()
            publicState = LinkState.Unauthorized
            publicError = parked
        }
    }

    // ------------------------------------------------------------------------------ lifecycle

    /** The repository is active (app visible or background connection on) and not in demo mode. */
    fun setRepoWants(wants: Boolean) {
        repoWants = wants
        reconcile()
    }

    /** Retry now (network back, pull to refresh, mDNS found a new address). */
    fun kick(reset: Boolean) {
        if (reset) resetBackoff = true
        kicks.trySend(Unit)
        reconcile()
    }

    /** User-initiated retry: also leaves the Unauthorized state if credentials exist. */
    fun retryNow() {
        if (parked != null && machine.token.isNotEmpty()) {
            parked = null
            if (publicState == LinkState.Unauthorized) setPublic(LinkState.Offline, null, silent = true)
        }
        kick(reset = true)
    }

    /** The default network switched: sockets on the old one may hang, reconnect now. */
    fun restartLink() {
        if (ready.value != null) current?.ws?.cancel() else kick(reset = true)
    }

    /** New pairing data (re-pair, rename, address learned). Credentials changes restart the link. */
    fun update(newMachine: PairedMachine) {
        val restart = newMachine.token != machine.token ||
            newMachine.fingerprint != machine.fingerprint ||
            newMachine.port != machine.port
        machine = newMachine
        if (!restart) return
        parked = if (newMachine.token.isEmpty()) lostCredentialsMessage() else null
        stopLoop(silent = true)
        client = null
        if (parked != null) setPublic(LinkState.Unauthorized, parked) else reconcile()
    }

    fun dispose() {
        disposed = true
        lingerJob?.cancel()
        lingerJob = null
        stopLoop(silent = true)
    }

    private val wanted: Boolean
        get() = !disposed && (repoWants || demand > 0 || lingerJob != null)

    private fun reconcile() {
        if (wanted) {
            if (loopJob?.isActive != true && parked == null) startLoop()
        } else if (loopJob != null) {
            stopLoop(silent = true)
        }
    }

    private fun startLoop() {
        if (machine.token.isEmpty()) {
            park(lostCredentialsMessage())
            return
        }
        if (publicState != LinkState.Online) setPublic(LinkState.Connecting, null)
        loopJob = scope.launch { runLoop() }
    }

    private fun stopLoop(silent: Boolean) {
        val job = loopJob
        loopJob = null
        current?.let { link ->
            link.closing = true
            link.ws?.close(1000, "Baton paused")
        }
        job?.cancel()
        graceJob?.cancel()
        graceJob = null
        pendingFailure = null
        if (publicState != LinkState.Unauthorized && publicState != LinkState.Offline) {
            setPublic(LinkState.Offline, null, silent)
        }
    }

    private fun park(message: String) {
        parked = message
        graceJob?.cancel()
        graceJob = null
        pendingFailure = null
        setPublic(LinkState.Unauthorized, message)
    }

    private fun linger() {
        lingerJob?.cancel()
        lingerJob = scope.launch {
            delay(LINGER_MS)
            lingerJob = null
            reconcile()
        }
    }

    // ------------------------------------------------------------------------------ requests

    /**
     * One request, waiting up to [connectWaitMs] for the link (connecting on demand even while the
     * repository is inactive, e.g. for a notification action). Throws [BatonException].
     */
    suspend fun <T> call(
        method: String,
        params: JsonElement,
        deserializer: DeserializationStrategy<T>,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        connectWaitMs: Long = CONNECT_WAIT_MS,
    ): T = withContext(serial) {
        // Demand keeps the link up for the whole call even while the repository is inactive.
        demand++
        try {
            val link = awaitReady(connectWaitMs)
            val result = CompletableDeferred<T>()
            send(link, method, params, deserializer, timeoutMs, { result.complete(it) }, { result.completeExceptionally(it) })
            result.await()
        } finally {
            demand--
            if (!repoWants && demand == 0 && !disposed) linger()
        }
    }

    /**
     * Fire a request on the current link with callbacks run inline in stream order (for snapshots
     * such as `session.subscribe`). Returns false (callbacks not invoked) if not connected.
     */
    fun <T> callIfReady(
        method: String,
        params: JsonElement,
        deserializer: DeserializationStrategy<T>,
        timeoutMs: Long,
        onResult: (T) -> Unit,
        onError: (BatonException) -> Unit,
    ): Boolean {
        val link = ready.value ?: return false
        send(link, method, params, deserializer, timeoutMs, onResult, onError)
        return true
    }

    private suspend fun awaitReady(timeoutMs: Long): Link {
        ready.value?.let { return it }
        if (disposed) throw BatonException(ErrorCodes.NOT_FOUND, "This computer isn't paired anymore.")
        parked?.let { throw BatonException(ErrorCodes.UNAUTHORIZED, it) }
        kick(reset = true)
        return withTimeoutOrNull(timeoutMs) { ready.filterNotNull().first() }
            ?: throw (parked?.let { BatonException(ErrorCodes.UNAUTHORIZED, it) } ?: offlineError())
    }

    private fun <T> send(
        link: Link,
        method: String,
        params: JsonElement,
        deserializer: DeserializationStrategy<T>,
        timeoutMs: Long,
        onResult: (T) -> Unit,
        onError: (BatonException) -> Unit,
    ) {
        val ws = link.ws
        if (ws == null || link.abandoned) {
            onError(offlineError())
            return
        }
        val id = "r${link.nextRequestId++}"
        val call = PendingCall(method, deserializer, onResult, onError)
        link.pending[id] = call
        if (!ws.send(encodeRequest(id, method, params))) {
            link.pending.remove(id)
            onError(offlineError())
            return
        }
        call.timeoutJob = scope.launch {
            delay(timeoutMs)
            val expired = link.pending.remove(id) ?: return@launch
            deliverError(expired, BatonException(ErrorCodes.TIMEOUT, "${machine.name} didn't answer in time."))
            host.afterBatch()
        }
    }

    // ------------------------------------------------------------------------------ connect loop

    private suspend fun runLoop() {
        var attempt = 0
        while (true) {
            if (!host.networkAvailable.value) {
                fail(LinkState.Offline, "No network connection.")
                host.networkAvailable.first { it }
                attempt = 0 // the network is back: try right away
            }
            if (resetBackoff) {
                resetBackoff = false
                attempt = 0
            }
            val hosts = host.candidateHosts(machine)
            if (hosts.isEmpty()) {
                fail(LinkState.Error, "No address is known for ${machine.name}. Pair it again.")
                waitBackoff(attempt++)
                continue
            }
            when (val outcome = race(hosts)) {
                is RaceOutcome.Won -> when (val end = runLink(outcome.link)) {
                    LinkEnd.Unauthorized -> {
                        park(unauthorizedMessage())
                        return
                    }
                    LinkEnd.Revoked -> {
                        host.onRevoked(machineId)
                        park(revokedMessage())
                        return
                    }
                    is LinkEnd.Rejected -> {
                        fail(LinkState.Error, end.message)
                        waitBackoff(attempt++)
                    }
                    is LinkEnd.Dropped -> if (end.wasReady) {
                        attempt = 0
                        startGrace()
                        delay(QUICK_RETRY_MS)
                    } else {
                        fail(LinkState.Offline, end.message ?: "Lost the connection to ${machine.name}.")
                        waitBackoff(attempt++)
                    }
                }
                is RaceOutcome.Lost -> {
                    if (outcome.state == LinkState.Unauthorized) {
                        park(outcome.message)
                        return
                    }
                    fail(outcome.state, outcome.message)
                    waitBackoff(attempt++)
                }
            }
        }
    }

    private suspend fun waitBackoff(attempt: Int) {
        val delayMs = Backoff.delayMs(attempt, Random.nextDouble())
        withTimeoutOrNull(delayMs) { kicks.receive() }
    }

    private fun fail(state: LinkState, message: String?) {
        if (graceJob != null) {
            pendingFailure = state to message
            return
        }
        setPublic(state, message)
    }

    private fun startGrace() {
        if (publicState != LinkState.Online || graceJob != null) return
        pendingFailure = null
        graceJob = scope.launch {
            delay(GRACE_MS)
            graceJob = null
            if (ready.value == null) {
                val (state, message) = pendingFailure ?: (LinkState.Offline to null)
                pendingFailure = null
                setPublic(state, message ?: "Lost the connection to ${machine.name}.")
                host.afterBatch()
            }
        }
    }

    private fun setPublic(state: LinkState, error: String?, silent: Boolean = false) {
        if (state == LinkState.Online) {
            graceJob?.cancel()
            graceJob = null
            pendingFailure = null
        }
        val previous = publicState
        if (previous == state && publicError == error) return
        publicState = state
        publicError = error
        host.onPublicState(machineId, previous, state, error, silent)
    }

    private fun clientFor(): OkHttpClient {
        val pin = machine.fingerprint
        client?.let { if (clientPin == pin) return it }
        return clients.webSocket(pin).also {
            client = it
            clientPin = pin
        }
    }

    /**
     * Staggered parallel attempts (happy eyeballs): the next host starts after [STAGGER_MS] or as
     * soon as an attempt fails; the first socket that opens wins and the others are cancelled.
     * Timers post into the same channel as the sockets, so no result can be lost to a timeout.
     */
    private suspend fun race(hosts: List<String>): RaceOutcome = coroutineScope {
        kicks.tryReceive() // drop a stale kick (the channel is conflated: at most one)
        val okHttp = clientFor()
        val outcomes = Channel<AttemptResult>(Channel.UNLIMITED)
        val links = ArrayList<Link>(hosts.size)
        val failures = ArrayList<AttemptFailure>(hosts.size)
        var next = 0
        var inFlight = 0
        var winner: Link? = null
        var staggerJob: Job? = null

        fun startNext() {
            links += startAttempt(okHttp, hosts[next++], outcomes, this)
            inFlight++
            staggerJob?.cancel()
            staggerJob = if (next < hosts.size) {
                launch {
                    delay(STAGGER_MS)
                    outcomes.trySend(AttemptResult.StaggerElapsed)
                }
            } else {
                null
            }
        }

        try {
            startNext()
            while (inFlight > 0) {
                when (val result = outcomes.receive()) {
                    AttemptResult.StaggerElapsed -> if (next < hosts.size) startNext()
                    is AttemptResult.Opened -> {
                        winner = result.link
                        break
                    }
                    is AttemptResult.Failed -> {
                        inFlight--
                        failures += result.failure
                        if (result.failure.unauthorized) break
                        if (next < hosts.size) startNext()
                    }
                }
            }
        } finally {
            outcomes.close()
            for (link in links) if (link !== winner) link.abandon()
            coroutineContext.cancelChildren()
        }
        winner?.let { RaceOutcome.Won(it) } ?: summarize(failures, hosts)
    }

    private fun startAttempt(
        okHttp: OkHttpClient,
        hostName: String,
        outcomes: SendChannel<AttemptResult>,
        timers: CoroutineScope,
    ): Link {
        val link = Link(hostName, outcomes)
        try {
            val request = Request.Builder()
                .url(webSocketUrl(hostName, machine.port))
                .header("Authorization", "Bearer ${machine.token}")
                .build()
            link.ws = okHttp.newWebSocket(request, link)
            timers.launch {
                delay(ATTEMPT_TIMEOUT_MS)
                if (!link.opened) link.ws?.cancel()
            }
        } catch (e: IllegalArgumentException) {
            outcomes.trySend(AttemptResult.Failed(AttemptFailure(hostName, e, null)))
        }
        return link
    }

    private fun summarize(failures: List<AttemptFailure>, hosts: List<String>): RaceOutcome.Lost {
        if (failures.any { it.unauthorized }) return RaceOutcome.Lost(LinkState.Unauthorized, unauthorizedMessage())
        if (failures.isNotEmpty() && failures.all { it.cause.isPinMismatch() }) {
            return RaceOutcome.Lost(
                LinkState.Error,
                "${machine.name} presented a different certificate than when you paired. If you reinstalled or " +
                    "reset Baton bridge there, forget it in Baton and pair again; otherwise don't trust this network.",
            )
        }
        val refused = failures.isNotEmpty() &&
            failures.all { it.cause is ConnectException }
        val message = if (refused) {
            "Baton bridge isn't running on ${machine.name} (connection refused)."
        } else {
            val reasons = failures.joinToString(" · ") { "${it.host}: ${describe(it.cause)}" }
            "Can't reach ${machine.name}" + if (reasons.isNotEmpty()) " ($reasons)." else " (tried ${hosts.joinToString()})."
        }
        return RaceOutcome.Lost(LinkState.Offline, message)
    }

    // ------------------------------------------------------------------------------ one link

    private suspend fun runLink(link: Link): LinkEnd {
        current = link
        try {
            return coroutineScope {
                link.linkScope = this
                val end = CompletableDeferred<LinkEnd>()
                launch { process(link, end) }
                val hello = HelloParams(client = host.clientInfo())
                send(
                    link,
                    Methods.HELLO,
                    BatonJson.encodeToJsonElement(HelloParams.serializer(), hello),
                    HelloResult.serializer(),
                    HELLO_TIMEOUT_MS,
                    onResult = { onHello(link, it) },
                    onError = { e ->
                        end.complete(
                            when (e.code) {
                                ErrorCodes.UNAUTHORIZED -> LinkEnd.Unauthorized
                                ERROR_OFFLINE, ErrorCodes.TIMEOUT -> LinkEnd.Dropped(false, e.message)
                                else -> LinkEnd.Rejected("${machine.name} refused the connection: ${e.message}")
                            },
                        )
                    },
                )
                val result = end.await()
                coroutineContext.cancelChildren()
                result
            }
        } finally {
            teardown(link)
        }
    }

    private suspend fun process(link: Link, end: CompletableDeferred<LinkEnd>) {
        for (first in link.inbound) {
            handle(link, first, end)
            var handled = 1
            while (handled < MAX_BATCH && !end.isCompleted) {
                val next = link.inbound.tryReceive().getOrNull() ?: break
                handle(link, next, end)
                handled++
            }
            host.afterBatch()
            if (end.isCompleted) return
        }
        end.complete(LinkEnd.Dropped(link.helloDone, null))
    }

    private fun handle(link: Link, frame: Inbound, end: CompletableDeferred<LinkEnd>) {
        when (frame) {
            is Inbound.Response -> {
                val call = link.pending.remove(frame.id) ?: return
                call.timeoutJob?.cancel()
                val error = frame.error
                if (error != null) {
                    deliverError(call, error)
                } else {
                    try {
                        call.deliver(frame.value)
                    } catch (e: Exception) {
                        Log.e(TAG, "Handling ${call.method} reply failed", e)
                    }
                }
            }
            is Inbound.Event -> {
                val seq = frame.seq
                if (seq != null) {
                    if (link.lastSeq >= 0 && seq <= link.lastSeq) return // duplicate
                    val gap = link.lastSeq >= 0 && seq != link.lastSeq + 1
                    link.lastSeq = seq
                    if (gap && link.helloDone) host.onSeqGap(machineId)
                }
                val payload = frame.payload ?: return
                try {
                    host.onEvent(machineId, frame.name, payload)
                } catch (e: Exception) {
                    Log.e(TAG, "Handling ${frame.name} failed", e)
                }
            }
            is Inbound.Closed -> end.complete(
                when (closeKind(frame.code, frame.reason)) {
                    CloseKind.Revoked -> LinkEnd.Revoked
                    CloseKind.Unauthorized -> LinkEnd.Unauthorized
                    CloseKind.Other ->
                        LinkEnd.Dropped(link.helloDone, "${machine.name} closed the connection" + frame.reason.let { if (it.isBlank()) "." else ": $it" })
                },
            )
            is Inbound.Failure -> end.complete(
                if (frame.httpCode == 401 || frame.httpCode == 403) {
                    LinkEnd.Unauthorized
                } else {
                    LinkEnd.Dropped(link.helloDone, "Lost the connection to ${machine.name} (${describe(frame.cause)}).")
                },
            )
        }
    }

    private fun onHello(link: Link, hello: HelloResult) {
        link.helloDone = true
        generation++
        host.onHello(machineId, link.hostName, hello)
        ready.value = link
        setPublic(LinkState.Online, null)
        host.onLinkReady(machineId)
        link.linkScope?.launch { pingLoop(link) }
    }

    private suspend fun pingLoop(link: Link) {
        delay(FIRST_PING_DELAY_MS)
        while (true) {
            val started = System.nanoTime()
            send(
                link,
                Methods.PING,
                EmptyParams,
                PingResult.serializer(),
                PING_TIMEOUT_MS,
                onResult = { host.onLatency(machineId, ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)) },
                onError = { e -> if (e.code == ErrorCodes.TIMEOUT) link.ws?.cancel() },
            )
            delay(PING_INTERVAL_MS)
        }
    }

    private fun teardown(link: Link) {
        if (current === link) current = null
        val wasReady = ready.value === link
        if (wasReady) ready.value = null
        link.abandon()
        val calls = link.pending.values.toList()
        link.pending.clear()
        val lost = offlineError("The connection to ${machine.name} was lost.")
        for (call in calls) {
            call.timeoutJob?.cancel()
            deliverError(call, lost)
        }
        if (wasReady) host.onLinkClosed(machineId)
        host.afterBatch()
    }

    private fun deliverError(call: PendingCall<*>, error: BatonException) {
        try {
            call.onError(error)
        } catch (e: Exception) {
            Log.e(TAG, "Handling ${call.method} error failed", e)
        }
    }

    // ------------------------------------------------------------------------------ messages

    private fun offlineError(message: String? = null): BatonException = BatonException(
        ERROR_OFFLINE,
        message ?: publicError?.takeIf { publicState == LinkState.Error } ?: "${machine.name} is offline.",
    )

    private fun unauthorizedMessage() =
        "${machine.name} no longer accepts this phone (it was removed or the bridge was reset). Pair again to reconnect."

    private fun revokedMessage() =
        "${machine.name} removed this phone, so Baton deleted the chats, notices and history it kept from it. Pair " +
            "again to reconnect, or forget this computer."

    private fun lostCredentialsMessage() =
        "The saved pairing for ${machine.name} can't be read on this phone anymore. Pair again to reconnect."

    private fun describe(error: Throwable): String = when {
        error.isPinMismatch() -> "certificate mismatch"
        error is UnknownHostException -> "unknown host"
        error is SocketTimeoutException -> "timed out"
        error is NoRouteToHostException -> "no route"
        error is ConnectException -> "refused"
        error.message?.contains("Canceled", ignoreCase = true) == true -> "timed out"
        else -> error.message?.take(80) ?: error.javaClass.simpleName
    }

    // ------------------------------------------------------------------------------ types

    private sealed interface RaceOutcome {
        class Won(val link: Link) : RaceOutcome
        class Lost(val state: LinkState, val message: String) : RaceOutcome
    }

    private sealed interface AttemptResult {
        class Opened(val link: Link) : AttemptResult
        class Failed(val failure: AttemptFailure) : AttemptResult
        data object StaggerElapsed : AttemptResult
    }

    private class AttemptFailure(val host: String, val cause: Throwable, val httpCode: Int?) {
        val unauthorized: Boolean get() = httpCode == 401 || httpCode == 403
    }

    private sealed interface LinkEnd {
        data object Unauthorized : LinkEnd

        /** Closed with 4001 "Device revoked": this phone was removed on the computer. */
        data object Revoked : LinkEnd
        class Rejected(val message: String) : LinkEnd
        class Dropped(val wasReady: Boolean, val message: String?) : LinkEnd
    }

    private class PendingCall<T>(
        val method: String,
        private val deserializer: DeserializationStrategy<T>,
        private val onResult: (T) -> Unit,
        val onError: (BatonException) -> Unit,
    ) {
        var timeoutJob: Job? = null

        /** Runs on the socket reader thread. */
        fun decode(element: JsonElement?): Any? = decodeResult(deserializer, element)

        @Suppress("UNCHECKED_CAST")
        fun deliver(value: Any?) = onResult(value as T)
    }

    /** One WebSocket (an attempt that may win the race and become the link). */
    private inner class Link(val hostName: String, private val outcomes: SendChannel<AttemptResult>) :
        WebSocketListener() {
        var ws: WebSocket? = null
        val inbound = Channel<Inbound>(Channel.UNLIMITED)
        val pending = ConcurrentHashMap<String, PendingCall<*>>()
        var nextRequestId = 1L
        var lastSeq = -1L
        var helloDone = false
        var linkScope: CoroutineScope? = null
        var closing = false

        @Volatile
        var opened = false

        @Volatile
        var abandoned = false

        fun abandon() {
            abandoned = true
            if (!closing) ws?.cancel()
            inbound.close()
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened = true
            if (abandoned || outcomes.trySend(AttemptResult.Opened(this)).isFailure) webSocket.cancel()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (abandoned) return
            decode(text)?.let { inbound.trySend(it) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            inbound.trySend(Inbound.Closed(code, reason))
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            inbound.trySend(Inbound.Closed(code, reason))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val httpCode = response?.code
            if (!opened) {
                outcomes.trySend(AttemptResult.Failed(AttemptFailure(hostName, t, httpCode)))
            } else {
                inbound.trySend(Inbound.Failure(t, httpCode))
            }
        }

        private fun decode(text: String): Inbound? {
            val frame = try {
                BatonJson.decodeFromString(IncomingFrame.serializer(), text)
            } catch (e: SerializationException) {
                Log.w(TAG, "Ignoring malformed frame from ${machine.name}")
                return null
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Ignoring malformed frame from ${machine.name}")
                return null
            }
            return when (frame.type) {
                "res" -> {
                    val id = frame.id ?: return null
                    if (frame.ok == true) {
                        val call = pending[id] ?: return Inbound.Response(id, null, null)
                        try {
                            Inbound.Response(id, call.decode(frame.result), null)
                        } catch (e: SerializationException) {
                            Inbound.Response(id, null, badResponse(call.method, e))
                        } catch (e: IllegalArgumentException) {
                            Inbound.Response(id, null, badResponse(call.method, e))
                        }
                    } else {
                        val body = frame.error
                        Inbound.Response(
                            id,
                            null,
                            BatonException(
                                body?.code?.ifBlank { null } ?: ErrorCodes.INTERNAL,
                                body?.message?.ifBlank { null } ?: "The request failed on ${machine.name}.",
                            ),
                        )
                    }
                }
                "evt" -> {
                    val name = frame.event ?: return null
                    Inbound.Event(name, frame.seq, decodeEventPayload(name, frame.data))
                }
                else -> null
            }
        }

        private fun badResponse(method: String, e: Exception): BatonException {
            // First line only: the decoder appends a snippet of the payload (session data) after it.
            Log.w(TAG, "Unexpected $method reply from ${machine.name}: ${e.message?.lineSequence()?.firstOrNull()}")
            return BatonException(ErrorCodes.INTERNAL, "${machine.name} sent an unexpected reply. Update Baton bridge and the app.")
        }
    }

    companion object {
        private const val TAG = "BatonConnection"
        const val DEFAULT_TIMEOUT_MS = 15_000L

        /** session.start / session.takeover spawn agent processes. */
        const val LONG_TIMEOUT_MS = 60_000L
        const val CONNECT_WAIT_MS = 10_000L
        private const val HELLO_TIMEOUT_MS = 15_000L
        private const val ATTEMPT_TIMEOUT_MS = 8_000L
        private const val STAGGER_MS = 600L
        private const val PING_INTERVAL_MS = 20_000L
        private const val PING_TIMEOUT_MS = 10_000L
        private const val FIRST_PING_DELAY_MS = 300L
        private const val GRACE_MS = 4_000L
        private const val QUICK_RETRY_MS = 300L
        private const val LINGER_MS = 30_000L
        private const val MAX_BATCH = 128
    }
}

/** Why a bridge closed the link: revoked this phone, refused it otherwise, or anything else. */
internal enum class CloseKind { Revoked, Unauthorized, Other }

/**
 * `baton devices revoke` closes the device's sockets with 4001 "Device revoked" (PROTOCOL §1.1): only that says this
 * phone was removed for good. 44xx and policy closes about auth are other refusals.
 */
internal fun closeKind(code: Int, reason: String): CloseKind = when {
    code == 4001 || reason.contains("revoked", ignoreCase = true) -> CloseKind.Revoked
    code == 4401 || code == 4403 || reason.contains("unauthorized", ignoreCase = true) ||
        (code == 1008 && reason.contains("auth", ignoreCase = true)) -> CloseKind.Unauthorized
    else -> CloseKind.Other
}
