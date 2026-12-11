package com.homycdev.baton.data.store

import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.protocol.TranscriptItemListSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.logging.Level
import java.util.logging.Logger

/** A copy of one session's transcript saved on this phone, to read it while its computer is unreachable. */
internal data class TranscriptCopy(
    val machineId: String,
    val sessionId: String,
    /** When the copy was taken (phone clock). */
    val savedAt: Long,
    /** Oldest → newest. */
    val items: List<TranscriptItem>,
    /** `session.history` cursor for the items before [items]; null at the start of the session or when [truncated]. */
    val cursor: String? = null,
    /** Older items exist that this copy can't page to: it was trimmed to fit the limits. */
    val truncated: Boolean = false,
)

@Serializable
private data class StoredTranscript(
    val version: Int = 1,
    val machineId: String = "",
    val sessionId: String = "",
    val savedAt: Long = 0,
    val cursor: String? = null,
    val truncated: Boolean = false,
    @Serializable(with = TranscriptItemListSerializer::class) val items: List<TranscriptItem> = emptyList(),
)

/**
 * The newest items of [items] (oldest → newest) that fit [maxItems] and [maxBytes] (by [sizeOf]), still oldest → newest.
 * Always a contiguous tail: it stops at the first item that doesn't fit, so a copy never has a gap.
 */
internal fun newestThatFit(items: List<TranscriptItem>, maxItems: Int, maxBytes: Long, sizeOf: (TranscriptItem) -> Int): List<TranscriptItem> {
    var start = items.size
    var total = 0L
    while (start > 0 && items.size - start < maxItems) {
        val size = sizeOf(items[start - 1])
        if (total + size > maxBytes) break
        total += size
        start--
    }
    return if (start == 0) items else items.subList(start, items.size).toList()
}

/**
 * Saved transcripts of the sessions the user opened last (one JSON file each, in a folder of their own), so a session
 * stays readable when its computer can't be reached, also after a restart. Each copy keeps the newest
 * [Limits.maxItems] items within [Limits.maxBytesPerTranscript]; the folder keeps the [Limits.maxTranscripts] most
 * recently used copies within [Limits.maxTotalBytes]. A damaged file is deleted and reads as no copy.
 *
 * Blocking: call from one I/O thread at a time (the repository uses a single-threaded I/O dispatcher, which also keeps
 * saves in order).
 */
internal class TranscriptCacheStore(
    private val dir: File,
    private val limits: Limits = Limits(),
    private val json: Json = StoreJson,
) {
    data class Limits(
        val maxTranscripts: Int = 12,
        val maxItems: Int = 300,
        val maxBytesPerTranscript: Long = 1L shl 20,
        val maxTotalBytes: Long = 8L shl 20,
    )

    /** The saved copy of a session, or null. Counts as a use (it is kept longer). */
    fun load(machineId: String, sessionId: String, now: Long = System.currentTimeMillis()): TranscriptCopy? {
        val file = fileFor(machineId, sessionId)
        if (!file.isFile) return null
        // Never read something far larger than a copy can be into memory.
        if (file.length() > limits.maxBytesPerTranscript * 2 + OVERHEAD_BYTES) return null.also { discard(file, "too large", null) }
        val stored = try {
            json.decodeFromString(StoredTranscript.serializer(), file.readText())
        } catch (e: IOException) {
            return null.also { discard(file, "unreadable", e) }
        } catch (e: SerializationException) {
            return null.also { discard(file, "not a transcript", e) }
        } catch (e: IllegalArgumentException) {
            return null.also { discard(file, "not a transcript", e) }
        }
        if (stored.machineId != machineId || stored.sessionId != sessionId || stored.items.isEmpty()) {
            return null.also { discard(file, "not this session's", null) }
        }
        file.setLastModified(now)
        return TranscriptCopy(
            machineId = machineId,
            sessionId = sessionId,
            savedAt = stored.savedAt,
            items = stored.items,
            cursor = stored.cursor.takeIf { !stored.truncated },
            truncated = stored.truncated,
        )
    }

    /**
     * Saves [copy] (trimmed to the newest items that fit), replacing the session's previous copy, then drops the least
     * recently used copies beyond the limits. A copy with nothing that fits removes the session's copy.
     */
    fun save(copy: TranscriptCopy) {
        val file = fileFor(copy.machineId, copy.sessionId)
        val kept = newestThatFit(copy.items, limits.maxItems, limits.maxBytesPerTranscript) { item ->
            utf8Length(json.encodeToString(TranscriptItem.serializer(), item)) + 1
        }
        if (kept.isEmpty()) {
            file.delete()
            return
        }
        val trimmed = kept.size < copy.items.size
        val stored = StoredTranscript(
            machineId = copy.machineId,
            sessionId = copy.sessionId,
            savedAt = copy.savedAt,
            cursor = if (trimmed || copy.truncated) null else copy.cursor,
            truncated = trimmed || copy.truncated,
            items = kept,
        )
        try {
            writeAtomically(file, json.encodeToString(StoredTranscript.serializer(), stored).encodeToByteArray())
        } catch (e: IOException) {
            log.log(Level.WARNING, "Couldn't save a transcript copy", e)
            return
        }
        evict(keep = file)
    }

    fun delete(machineId: String, sessionId: String) {
        fileFor(machineId, sessionId).delete()
    }

    /** Removes every copy of [machineId]'s sessions (the computer was forgotten). */
    fun deleteMachine(machineId: String) {
        val prefix = "$PREFIX${digest(machineId)}_"
        dir.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    /** The saved copies' files, most recently used first (for tests and diagnostics). */
    fun files(): List<File> = copies().sortedByDescending { it.lastModified() }

    private fun evict(keep: File) {
        val others = copies().filter { it != keep }.sortedByDescending { it.lastModified() }
        var count = 1
        var total = keep.length()
        for (file in others) {
            val size = file.length()
            if (count < limits.maxTranscripts && total + size <= limits.maxTotalBytes) {
                count++
                total += size
            } else {
                file.delete()
            }
        }
        // Temp files a crash left behind.
        val stale = System.currentTimeMillis() - STALE_TEMP_MS
        dir.listFiles()?.filter { it.name.endsWith(".tmp") && it.lastModified() < stale }?.forEach { it.delete() }
    }

    private fun copies(): List<File> =
        dir.listFiles()?.filter { it.isFile && it.name.startsWith(PREFIX) && it.name.endsWith(SUFFIX) }.orEmpty()

    private fun fileFor(machineId: String, sessionId: String): File =
        File(dir, "$PREFIX${digest(machineId)}_${digest(sessionId)}$SUFFIX")

    private fun discard(file: File, reason: String, cause: Throwable?) {
        log.log(Level.WARNING, "Dropping saved transcript ${file.name}: $reason", cause)
        file.delete()
    }

    private companion object {
        val log: Logger = Logger.getLogger("BatonTranscripts")
        const val PREFIX = "t_"
        const val SUFFIX = ".json"
        const val OVERHEAD_BYTES = 64L * 1024
        const val STALE_TEMP_MS = 24L * 60 * 60 * 1000

        /** File-name-safe, fixed-length stand-in for an id (ids may hold any character). */
        fun digest(id: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray())
            return bytes.take(10).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        fun utf8Length(s: String): Int {
            var n = 0
            var i = 0
            while (i < s.length) {
                val c = s[i]
                n += when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                        i++
                        4
                    }
                    else -> 3
                }
                i++
            }
            return n
        }
    }
}
