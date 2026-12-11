package com.homycdev.baton.data.store

import android.content.Context
import android.util.Log
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.protocol.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException

/**
 * Last known state of a computer, so Home shows its sessions instantly at launch and while it is
 * offline ("showing last known state"), and so unread markers and already-announced approvals
 * survive process restarts.
 */
@Serializable
internal data class MachineSnapshot(
    val savedAt: Long = 0,
    val info: MachineInfo? = null,
    val settings: BridgeSettings? = null,
    val sessions: List<Session> = emptyList(),
    val lastSeen: Long? = null,
    val latencyMs: Long? = null,
    val activeHost: String? = null,
    /** Session ids with a finished turn the user hasn't opened yet. */
    val unread: List<String> = emptyList(),
    /** Approval ids already announced (notification + haptic), so a restart doesn't knock again. */
    val announcedApprovals: List<String> = emptyList(),
)

/** One small JSON file per machine in no-backup storage, written atomically. */
internal class MachineCacheStore(context: Context) {
    private val appContext = context.applicationContext
    private val dir: File by lazy { File(appContext.noBackupFilesDir, DIR_NAME) }
    private val writeLock = Any()

    suspend fun load(machineId: String): MachineSnapshot? = withContext(Dispatchers.IO) {
        val file = fileFor(machineId)
        if (!file.isFile) return@withContext null
        try {
            StoreJson.decodeFromString(MachineSnapshot.serializer(), file.readText())
        } catch (e: IOException) {
            Log.w(TAG, "Couldn't read cache for $machineId: ${e.message}")
            null
        } catch (e: SerializationException) {
            Log.w(TAG, "Discarding unreadable cache for $machineId")
            file.delete()
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Discarding unreadable cache for $machineId")
            file.delete()
            null
        }
    }

    suspend fun save(machineId: String, snapshot: MachineSnapshot) {
        withContext(Dispatchers.IO) {
            val json = StoreJson.encodeToString(MachineSnapshot.serializer(), snapshot)
            // One writer at a time: overlapping saves of the same machine share the temp file.
            synchronized(writeLock) {
                try {
                    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Can't create ${dir.path}")
                    val target = fileFor(machineId)
                    val temp = File(dir, target.name + ".tmp")
                    temp.writeText(json)
                    if (!temp.renameTo(target)) {
                        target.delete()
                        if (!temp.renameTo(target)) throw IOException("Can't replace ${target.name}")
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "Couldn't write cache for $machineId: ${e.message}")
                }
            }
        }
    }

    suspend fun delete(machineId: String) {
        withContext(Dispatchers.IO) {
            synchronized(writeLock) { fileFor(machineId).delete() }
        }
    }

    private fun fileFor(machineId: String): File {
        val safe = machineId.map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }.joinToString("")
        return File(dir, "machine_$safe.json")
    }

    private companion object {
        const val TAG = "BatonMachineCache"
        const val DIR_NAME = "baton_cache"
    }
}
