package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.store.HistoryLimits
import com.homycdev.baton.data.store.prunedHistory
import kotlinx.serialization.Serializable

/*
 * The Inbox's notices as a history kept on this phone (audit M6): newest first, one entry per notice, capped by count
 * and age, with a read flag per notice. Pure; the repository holds the list and persists it (data/store).
 */

/** Notices kept: the newest 500, none older than 30 days. */
internal val InboxLimits = HistoryLimits(maxCount = 500, maxAgeMs = 30 * HistoryLimits.DAY_MS)

/** A notice body longer than this is shortened on disk (the Inbox shows two lines of it). */
internal const val StoredBodyMax = 1_000

/** One Inbox notice as stored on disk. */
@Serializable
internal data class StoredNotice(
    val machineId: String,
    val machineName: String = "",
    val notice: Notice,
    val read: Boolean = false,
)

internal fun InboxEntry.toStored(): StoredNotice {
    val body = notice.body
    val stored = if (body != null && body.length > StoredBodyMax) notice.copy(body = body.take(StoredBodyMax)) else notice
    return StoredNotice(machineId, machineName, stored, read)
}

internal fun StoredNotice.toEntry(): InboxEntry = InboxEntry(machineId, machineName, notice, read)

/**
 * [entry] added at its place (newest first by the notice's time) and the list kept within [limits]; null when that
 * notice is already listed (a repeated event).
 */
internal fun withNotice(list: List<InboxEntry>, entry: InboxEntry, now: Long, limits: HistoryLimits = InboxLimits): List<InboxEntry>? {
    if (list.any { it.machineId == entry.machineId && it.notice.id == entry.notice.id }) return null
    val at = list.indexOfFirst { it.notice.ts < entry.notice.ts }.let { if (it < 0) list.size else it }
    val updated = ArrayList<InboxEntry>(list.size + 1)
    updated.addAll(list.subList(0, at))
    updated.add(entry)
    updated.addAll(list.subList(at, list.size))
    return updated.prunedHistory(now, limits) { it.notice.ts }
}

/** The list with these notices ([InboxEntry.key]) read, or all of them when [keys] is null; the same list if none changes. */
internal fun markedRead(list: List<InboxEntry>, keys: Set<String>?): List<InboxEntry> {
    fun hit(e: InboxEntry) = !e.read && (keys == null || e.key in keys)
    if (list.none(::hit)) return list
    return list.map { if (hit(it)) it.copy(read = true) else it }
}

/**
 * The stored notices as the Inbox shows them at startup: within [limits], names of renamed computers updated, and
 * (when [paired] is known) only those of computers still paired.
 */
internal fun restoredInbox(
    stored: List<StoredNotice>,
    now: Long,
    names: Map<String, String>,
    paired: Set<String>?,
    limits: HistoryLimits = InboxLimits,
): List<InboxEntry> =
    stored.asSequence()
        .filter { paired == null || it.machineId in paired }
        .map { s -> s.toEntry().let { e -> names[e.machineId]?.takeIf { it != e.machineName }?.let { e.copy(machineName = it) } ?: e } }
        .distinctBy { it.key }
        .toList()
        .prunedHistory(now, limits) { it.notice.ts }
