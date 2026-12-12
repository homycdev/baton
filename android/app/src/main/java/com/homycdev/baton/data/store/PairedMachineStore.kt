package com.homycdev.baton.data.store

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.homycdev.baton.data.protocol.DEFAULT_PORT
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.PairedMachine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException

/** One paired computer as stored on disk; [token] is the encrypted blob from [TokenCipher]. */
@Serializable
internal data class StoredMachine(
    val id: String,
    val name: String = "",
    /** Renamed on the phone; otherwise the name follows the bridge's machine name. */
    val nameCustom: Boolean = false,
    val hosts: List<String> = emptyList(),
    val port: Int = DEFAULT_PORT,
    val fingerprint: String = "",
    val token: String = "",
    val deviceId: String = "",
    val pairedAt: Long = 0,
    val lastHost: String? = null,
    val os: OsKind? = null,
    /** Renamed on this phone while the computer was offline: send with `machine.rename` when it's back ("" = host name). */
    val pendingName: String? = null,
    /** Addresses learned from the bridge after pairing (PairedMachine.learnedHosts). */
    val learnedHosts: List<String> = emptyList(),
)

@Serializable
internal data class StoredMachines(
    val version: Int = 1,
    val machines: List<StoredMachine> = emptyList(),
)

/** A stored machine with its decrypted token; [tokenLost] = it couldn't be decrypted (re-pair). */
internal data class LoadedMachine(
    val machine: PairedMachine,
    val nameCustom: Boolean,
    val tokenLost: Boolean,
    val pendingName: String? = null,
)

/** Paired computers in a JSON DataStore; device tokens encrypted with a Keystore key. */
internal class PairedMachineStore(context: Context, private val cipher: TokenCipher = TokenCipher()) {
    private val appContext = context.applicationContext

    private val dataStore: DataStore<StoredMachines> = DataStoreFactory.create(
        serializer = JsonDataSerializer(StoredMachines.serializer(), StoredMachines()),
        corruptionHandler = ReplaceFileCorruptionHandler { StoredMachines() },
        produceFile = { appContext.dataStoreFile(FILE_NAME) },
    )

    suspend fun load(): List<LoadedMachine> {
        val stored = try {
            dataStore.data.first()
        } catch (e: IOException) {
            Log.e(TAG, "Couldn't read paired computers", e)
            StoredMachines()
        }
        return withContext(Dispatchers.IO) {
            stored.machines.sortedBy { it.pairedAt }.map { s ->
                val token = if (s.token.isEmpty()) null else cipher.decrypt(s.token)
                LoadedMachine(
                    machine = s.toPaired(token.orEmpty()),
                    nameCustom = s.nameCustom,
                    tokenLost = token == null,
                    pendingName = s.pendingName,
                )
            }
        }
    }

    /** Insert or replace (re-pair). Fails with a [BatonException] if the token can't be stored securely. */
    suspend fun upsert(machine: PairedMachine, nameCustom: Boolean, pendingName: String? = null) {
        val blob = withContext(Dispatchers.IO) {
            try {
                cipher.encrypt(machine.token)
            } catch (e: Exception) {
                Log.e(TAG, "Token encryption failed", e)
                throw BatonException(
                    "keystore",
                    "This phone couldn't store the pairing securely (Android Keystore error). Try again.",
                )
            }
        }
        val stored = StoredMachine(
            id = machine.id,
            name = machine.name,
            nameCustom = nameCustom,
            hosts = machine.hosts,
            port = machine.port,
            fingerprint = machine.fingerprint,
            token = blob,
            deviceId = machine.deviceId,
            pairedAt = machine.pairedAt,
            lastHost = machine.lastHost,
            os = machine.os,
            pendingName = pendingName,
            learnedHosts = machine.learnedHosts,
        )
        write { current -> current.copy(machines = current.machines.filterNot { it.id == machine.id } + stored) }
    }

    /** Update non-secret fields (name, pending name, hosts, last host, OS). No-op for unknown ids. */
    suspend fun update(id: String, transform: (StoredMachine) -> StoredMachine) {
        write { current ->
            if (current.machines.none { it.id == id }) current
            else current.copy(machines = current.machines.map { if (it.id == id) transform(it) else it })
        }
    }

    suspend fun remove(id: String) {
        write { current -> current.copy(machines = current.machines.filterNot { it.id == id }) }
    }

    private suspend fun write(transform: (StoredMachines) -> StoredMachines) {
        try {
            dataStore.updateData { transform(it) }
        } catch (e: IOException) {
            Log.e(TAG, "Couldn't save paired computers", e)
            throw BatonException("storage", "Couldn't save to this phone's storage: ${e.message ?: "I/O error"}")
        }
    }

    private fun StoredMachine.toPaired(token: String) = PairedMachine(
        id = id,
        name = name.ifBlank { lastHost ?: hosts.firstOrNull() ?: id },
        hosts = hosts,
        port = port,
        fingerprint = fingerprint,
        token = token,
        deviceId = deviceId,
        pairedAt = pairedAt,
        lastHost = lastHost,
        os = os,
        learnedHosts = learnedHosts,
    )

    private companion object {
        const val TAG = "BatonMachineStore"
        const val FILE_NAME = "paired_machines.json"
    }
}
