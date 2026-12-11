package com.homycdev.baton.ui.screens.session

import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.TranscriptItem

/*
 * Messages typed on the phone, shown at once as "your" bubble while they travel to the computer
 * (audit m7). A bubble goes away when the transcript has the real item (the bridge echoes every
 * message as a user item, PROTOCOL §5 `via`). Pure, JVM tested.
 */

internal enum class PendingState { Sending, Sent, Failed }

internal data class PendingMessage(
    val id: Long,
    val text: String,
    val createdAt: Long,
    val state: PendingState,
    /** User items already in the transcript when it was sent (they can't be its echo). */
    val knownUserIds: Set<String>,
    val nudge: Boolean = false,
    val error: String? = null,
) {
    val key: String get() = "pending:$id"
}

internal object PendingMessages {

    /** Whitespace-insensitive form used to recognise the echo. */
    fun normalize(text: String): String = text.trim().replace(WHITESPACE, " ")

    private val WHITESPACE = Regex("\\s+")

    /** The user item ids in [items]. */
    fun userIds(items: List<TranscriptItem>): Set<String> =
        items.asSequence().filter { it.kind == ItemKind.User }.mapTo(HashSet()) { it.id }

    /**
     * [pending] without the messages whose echo is in [items]. Each transcript item matches at most
     * one message (oldest first), so sending the same text twice needs two echoes. Failed messages
     * stay until the user retries or edits them.
     */
    fun reconcile(pending: List<PendingMessage>, items: List<TranscriptItem>): List<PendingMessage> {
        if (pending.isEmpty()) return pending
        val candidates = items.filter { it.kind == ItemKind.User }
        if (candidates.isEmpty()) return pending
        val used = HashSet<String>()
        val out = ArrayList<PendingMessage>(pending.size)
        for (p in pending.sortedBy { it.id }) {
            if (p.state == PendingState.Failed) {
                out += p
                continue
            }
            val want = normalize(p.text)
            val echo = candidates.firstOrNull { item ->
                item.id !in p.knownUserIds && item.id !in used && matches(want, item.text.orEmpty())
            }
            if (echo != null) used += echo.id else out += p
        }
        return if (out.size == pending.size) pending else out
    }

    private fun matches(want: String, itemText: String): Boolean {
        val got = normalize(itemText)
        if (got == want) return true
        // Bridges may wrap notes ("[from Baton] …"): accept the text inside a longer item.
        return want.length >= 8 && got.contains(want)
    }
}
