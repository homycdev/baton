package com.homycdev.baton.data.net

import android.annotation.SuppressLint
import com.homycdev.baton.data.protocol.BatonJson
import com.homycdev.baton.data.protocol.PairDevice
import com.homycdev.baton.data.protocol.PairError
import com.homycdev.baton.data.protocol.PairRequest
import com.homycdev.baton.data.protocol.PairResponse
import com.homycdev.baton.data.repo.BatonException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** `POST /pair` (docs/PROTOCOL.md §1.1) over TLS pinned to the fingerprint from the QR code / user. */
internal class PairingClient(private val clients: HttpClients) {

    class Success(val response: PairResponse, val host: String)

    /**
     * Finds the first candidate host that answers over the pinned TLS (probed in parallel), then
     * redeems the one-time [code] there. The code is only sent to a host proven to hold the pinned
     * certificate, and only once (it is single use).
     */
    suspend fun pair(
        hosts: List<String>,
        port: Int,
        fingerprint: String,
        code: String,
        device: PairDevice,
        machineName: String?,
    ): Success {
        val pin = Fingerprints.normalize(fingerprint)
        if (!Fingerprints.isValid(pin)) {
            throw BatonException("bad_fingerprint", "That fingerprint isn't valid: it should be 64 hexadecimal characters.")
        }
        val candidates = hosts.map(::normalizeHost).filter { it.isNotEmpty() }.distinct()
        if (candidates.isEmpty()) throw BatonException("bad_request", "There is no address to connect to.")
        if (code.isBlank()) throw BatonException("invalid_code", "Enter the pairing code shown on the computer.")
        val label = machineName?.takeIf { it.isNotBlank() } ?: "the computer"
        val client = withContext(Dispatchers.IO) { clients.http(pin) }
        val host = firstReachable(client, candidates, port, label)
        return redeem(client, host, port, code.trim(), device, label)
    }

    private suspend fun firstReachable(client: OkHttpClient, hosts: List<String>, port: Int, label: String): String =
        coroutineScope {
            val results = Channel<Pair<String, Throwable?>>(Channel.UNLIMITED)
            val probes = hosts.mapIndexed { index, host ->
                launch {
                    delay(index * PROBE_STAGGER_MS) // prefer earlier (LAN) hosts when several answer
                    val error = try {
                        val request = Request.Builder().url(httpsUrl(host, port, "/")).get().build()
                        client.newCall(request).await().close()
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e
                    }
                    results.send(host to error)
                }
            }
            val failures = ArrayList<Pair<String, Throwable>>()
            repeat(hosts.size) {
                val (host, error) = results.receive()
                if (error == null) {
                    probes.forEach { it.cancel() }
                    return@coroutineScope host
                }
                failures += host to error
            }
            throw unreachable(failures, label)
        }

    private suspend fun redeem(
        client: OkHttpClient,
        host: String,
        port: Int,
        code: String,
        device: PairDevice,
        label: String,
    ): Success {
        val body = BatonJson.encodeToString(PairRequest.serializer(), PairRequest(code = code, device = device))
            .toRequestBody(JSON)
        val request = Request.Builder().url(httpsUrl(host, port, "/pair")).post(body).build()
        val response = try {
            client.newCall(request).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw unreachable(listOf(host to e), label)
        }
        return response.use { r ->
            val text = try {
                withContext(Dispatchers.IO) { r.body.string() }
            } catch (e: IOException) {
                throw BatonException("unreachable", "The connection to $label dropped while pairing. Try again.")
            }
            if (r.code == 200) {
                val parsed = try {
                    BatonJson.decodeFromString(PairResponse.serializer(), text)
                } catch (e: SerializationException) {
                    null
                } catch (e: IllegalArgumentException) {
                    null
                }
                if (parsed == null || parsed.token.isBlank() || parsed.machine.id.isBlank()) {
                    throw BatonException("bad_response", "$label sent an unexpected pairing reply. Update Baton bridge and try again.")
                }
                Success(parsed, host)
            } else {
                val error = try {
                    BatonJson.decodeFromString(PairError.serializer(), text).error
                } catch (e: SerializationException) {
                    null
                } catch (e: IllegalArgumentException) {
                    null
                }
                throw pairError(r.code, error, r.header("Retry-After"))
            }
        }
    }

    private fun pairError(status: Int, error: String?, retryAfter: String?): BatonException = when {
        status == 401 || error == "invalid_code" -> BatonException(
            "invalid_code",
            "That pairing code isn't valid or was already used. Run `baton pair` on the computer for a new one.",
        )
        status == 410 || error == "expired" -> BatonException(
            "expired",
            "That pairing code expired. Run `baton pair` on the computer again.",
        )
        status == 429 || error == "rate_limited" -> {
            val wait = retryAfter?.toIntOrNull()?.let { if (it <= 90) "$it seconds" else "${(it + 59) / 60} minutes" } ?: "a minute"
            BatonException("rate_limited", "Too many pairing attempts. Wait $wait and try again.")
        }
        status == 400 -> BatonException(
            "bad_request",
            "The computer rejected the pairing request. Update Baton bridge and the app, then try again.",
        )
        else -> BatonException("pair_failed", "Pairing failed (HTTP $status). Try again.")
    }

    private fun unreachable(failures: List<Pair<String, Throwable>>, label: String): BatonException {
        failures.firstOrNull { it.second.isPinMismatch() }?.let { (host, _) ->
            return BatonException(
                "fingerprint_mismatch",
                "The computer at $host presented a different certificate than expected. Make sure you're pairing " +
                    "with the right computer, then run `baton pair` again.",
            )
        }
        val tried = failures.joinToString { it.first }
        val allRefused = failures.isNotEmpty() && failures.all { it.second is ConnectException }
        return if (allRefused) {
            BatonException("unreachable", "Baton bridge isn't running on $label ($tried refused the connection).")
        } else {
            BatonException(
                "unreachable",
                "Couldn't reach $label at $tried. Make sure Baton bridge is running and the phone is on the same " +
                    "Wi-Fi or Tailscale network.",
            )
        }
    }

    private companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val PROBE_STAGGER_MS = 150L
    }
}

/**
 * Connects to [host]:[port], records the SHA-256 of the certificate the server presents and aborts
 * the handshake: the certificate is never trusted and no request is sent. For manual pairing, where
 * the user compares this fingerprint with the one `baton pair` prints.
 */
internal suspend fun probeCertificateFingerprint(host: String, port: Int, timeoutMs: Int = 6_000): String =
    withContext(Dispatchers.IO) {
        val target = normalizeHost(host)
        if (target.isEmpty()) throw BatonException("bad_request", "Enter the computer's address.")
        if (port !in 1..65535) throw BatonException("bad_request", "The port must be between 1 and 65535.")
        val captured = AtomicReference<String?>(null)
        val capturing = CapturingTrustManager(captured)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(capturing), SecureRandom()) }
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(target, port), timeoutMs)
            raw.soTimeout = timeoutMs
            val ssl = context.socketFactory.createSocket(raw, target, port, true) as SSLSocket
            try {
                ssl.startHandshake()
            } catch (_: SSLException) {
                // Expected: the capturing trust manager always rejects after recording the leaf.
            } finally {
                try {
                    ssl.close()
                } catch (_: IOException) {
                }
            }
        } catch (e: UnknownHostException) {
            throw BatonException("unreachable", "Couldn't find $target. Check the address.")
        } catch (e: SocketTimeoutException) {
            throw BatonException("unreachable", "$target didn't answer on port $port. Check that Baton bridge is running and you're on the same network.")
        } catch (e: ConnectException) {
            throw BatonException("unreachable", "Couldn't connect to $target:$port (${e.message ?: "refused"}). Is Baton bridge running?")
        } catch (e: IOException) {
            if (captured.get() == null) throw BatonException("unreachable", "Couldn't connect to $target:$port: ${e.message ?: "I/O error"}")
        } finally {
            try {
                raw.close()
            } catch (_: IOException) {
            }
        }
        captured.get() ?: throw BatonException("tls", "$target:$port didn't present a certificate. Is this a Baton bridge?")
    }

@SuppressLint("CustomX509TrustManager") // reviewed: records the leaf, then always rejects it
private class CapturingTrustManager(private val captured: AtomicReference<String?>) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        chain?.firstOrNull()?.let { captured.set(Fingerprints.of(it)) }
        throw CertificateException("Fingerprint recorded; certificate not trusted")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("Client certificates are not accepted")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
