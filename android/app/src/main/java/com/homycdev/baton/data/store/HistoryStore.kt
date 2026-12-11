package com.homycdev.baton.data.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger

/*
 * Small JSON stores for what must survive a restart: the Inbox's notices, the answered requests, fan-out
 * notifications already shown and saved transcripts. Plain java.io and kotlinx.serialization (no Android types), so
 * they run in JVM tests. The app keeps these files in app-private no-backup storage (Context.noBackupFilesDir): never
 * backed up, never moved to another device.
 */

private val log: Logger = Logger.getLogger("BatonStore")

/** How much history to keep: at most [maxCount] entries, none older than [maxAgeMs]. */
internal data class HistoryLimits(val maxCount: Int, val maxAgeMs: Long) {
    companion object {
        const val DAY_MS: Long = 24L * 60 * 60 * 1000
    }
}

/**
 * Newest first by [at], without entries older than [HistoryLimits.maxAgeMs] and at most [HistoryLimits.maxCount] of them.
 * Entries with the same time keep their order; entries from the future (another device's clock) are kept.
 */
internal fun <T> List<T>.prunedHistory(now: Long, limits: HistoryLimits, at: (T) -> Long): List<T> {
    val cutoff = now - limits.maxAgeMs
    return asSequence().filter { at(it) >= cutoff }.sortedByDescending(at).take(limits.maxCount).toList()
}

/** On-disk shape of a [JsonListFile]. */
@Serializable
internal class StoredList<T>(val version: Int = 1, val items: List<T> = emptyList())

/**
 * A list in one JSON file (`{"version":1,"items":[…]}`). Writes are atomic (a temp file is written, synced and renamed
 * over the old one), so a crash leaves either the old list or the new one. Reading forgives damage: a file that can't
 * be read or parsed is moved aside to `<name>.corrupt` and reads as empty, and an entry that doesn't decode (written
 * by a newer app version, say) is skipped, so one bad entry never costs the rest.
 *
 * Blocking: call from an I/O thread. Not synchronised; [PersistedHistory] writes one list at a time.
 */
internal class JsonListFile<T>(
    locate: () -> File,
    private val element: KSerializer<T>,
    private val json: Json = StoreJson,
) {
    constructor(file: File, element: KSerializer<T>, json: Json = StoreJson) : this({ file }, element, json)

    /** Resolved on first use, on an I/O thread: finding the app's storage may touch the disk. */
    val file: File by lazy(locate)

    fun read(): List<T> {
        if (!file.exists()) return emptyList()
        val root: JsonElement = try {
            json.parseToJsonElement(file.readText())
        } catch (e: IOException) {
            return emptyList<T>().also { setAside("it can't be read", e) }
        } catch (e: SerializationException) {
            return emptyList<T>().also { setAside("it isn't valid JSON", e) }
        } catch (e: IllegalArgumentException) {
            return emptyList<T>().also { setAside("it isn't valid JSON", e) }
        }
        val items = when (root) {
            is JsonArray -> root
            is JsonObject -> root[ITEMS] as? JsonArray
            else -> null
        } ?: return emptyList<T>().also { setAside("it holds no list", null) }
        var skipped = 0
        val decoded = items.mapNotNull { node ->
            try {
                json.decodeFromJsonElement(element, node)
            } catch (e: SerializationException) {
                skipped++
                null
            } catch (e: IllegalArgumentException) {
                skipped++
                null
            }
        }
        if (skipped > 0) log.warning("Skipped $skipped unreadable entries in ${file.name}")
        return decoded
    }

    /** Replaces the file's list with [items]. Throws [IOException] when it can't. */
    fun write(items: List<T>) {
        val text = json.encodeToString(StoredList.serializer(element), StoredList(VERSION, items))
        writeAtomically(file, text.encodeToByteArray())
    }

    fun delete() {
        file.delete()
        File(file.parentFile, file.name + ".tmp").delete()
    }

    private fun setAside(reason: String, cause: Throwable?) {
        log.log(Level.WARNING, "Setting ${file.name} aside: $reason", cause)
        val aside = File(file.parentFile, file.name + ".corrupt")
        aside.delete()
        if (!file.renameTo(aside)) file.delete()
    }

    private companion object {
        const val VERSION = 1
        const val ITEMS = "items"
    }
}

/**
 * Writes [bytes] to [target] so that readers see the old content or the new one, never a mix: write a sibling temp
 * file, sync it to disk, rename it over [target].
 */
internal fun writeAtomically(target: File, bytes: ByteArray) {
    val dir = target.absoluteFile.parentFile ?: throw IOException("No folder for ${target.path}")
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Can't create ${dir.path}")
    val temp = File(dir, target.name + ".tmp")
    try {
        FileOutputStream(temp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!temp.renameTo(target)) {
            // Some file systems won't rename over an existing file.
            target.delete()
            if (!temp.renameTo(target)) throw IOException("Can't replace ${target.name}")
        }
    } catch (e: IOException) {
        temp.delete()
        throw e
    }
}

/**
 * Writes the newest value it was given, one write at a time, on [scope] (use an I/O dispatcher): the first value is
 * written at once, later ones at most every [minIntervalMs], and values that arrive meanwhile collapse into the
 * newest. A burst of changes costs a write or two, and the last value always lands. Thread-safe.
 */
internal class LatestValueWriter<T : Any>(
    private val scope: CoroutineScope,
    private val minIntervalMs: Long,
    private val write: (T) -> Unit,
) {
    private val lock = Any()
    private var pending: T? = null
    private var worker: Job? = null

    fun submit(value: T) {
        synchronized(lock) {
            pending = value
            if (worker?.isActive != true) worker = scope.launch { drain() }
        }
    }

    /** Suspends until every value submitted so far is written (or failed to be). */
    suspend fun flush() {
        while (true) {
            val running = synchronized(lock) { worker?.takeIf { it.isActive } } ?: return
            running.join()
        }
    }

    private suspend fun drain() {
        try {
            while (true) {
                val next = synchronized(lock) {
                    val value = pending
                    pending = null
                    if (value == null) worker = null
                    value
                } ?: return
                try {
                    write(next)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.log(Level.WARNING, "Couldn't save", e)
                }
                if (minIntervalMs > 0) delay(minIntervalMs)
            }
        } finally {
            // Cancelled (the app is going away): let a later submit start a new worker.
            synchronized(lock) { if (worker?.isActive != true) worker = null }
        }
    }
}

/**
 * A history list persisted in a [JsonListFile]: [load] it once, then [save] each new version of it. Saves are
 * coalesced by a [LatestValueWriter] on [scope] (an I/O dispatcher), so they never block the caller, and they are
 * ignored until [load] has run, so an early save can never replace a history that hasn't been read yet: merge what
 * happened meanwhile into the loaded list and save that.
 */
internal class PersistedHistory<T>(
    private val file: JsonListFile<T>,
    scope: CoroutineScope,
    minIntervalMs: Long,
) {
    private val writer = LatestValueWriter<List<T>>(scope, minIntervalMs) { list -> file.write(list) }

    @Volatile
    var loaded: Boolean = false
        private set

    /** Blocking read; call from an I/O thread. */
    fun load(): List<T> = file.read().also { loaded = true }

    /** Persists [list] soon (off the caller's thread). Ignored before [load]. */
    fun save(list: List<T>) {
        if (loaded) writer.submit(list)
    }

    /** Suspends until saved lists are on disk. */
    suspend fun flush() = writer.flush()
}
