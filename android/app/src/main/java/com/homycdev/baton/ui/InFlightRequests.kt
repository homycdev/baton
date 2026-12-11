package com.homycdev.baton.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf

/**
 * Requests a screen starts that must survive the screen being recreated while they run (rotation, a dark-theme
 * schedule, font or display size): the work runs in a process-wide scope (`requestScope`), and its state lives here
 * under a key the screen keeps with `rememberSaveable`. The recreated screen sees that the request still runs, then
 * receives its outcome exactly once ([claim]). Backed by snapshot state, so composables reading it recompose.
 *
 * Keys are cleared by the screen when it leaves for good ([clear]); an outcome that arrives after that is dropped.
 */
@Stable
internal class InFlightRequests<T : Any> {

    private class Entry<T : Any>(val outcome: T?, val claimed: Boolean)

    private val entries = mutableStateMapOf<String, Entry<T>>()

    /** The request under [key] was started and has no outcome yet. */
    fun isRunning(key: String): Boolean = entries[key]?.let { it.outcome == null } == true

    /** The outcome under [key], claimed or not; null while running or when there is none. */
    fun outcome(key: String): T? = entries[key]?.outcome

    /** Marks [key] running. False (and nothing changes) when a request under [key] is running already. */
    fun begin(key: String): Boolean {
        if (isRunning(key)) return false
        entries[key] = Entry(null, claimed = false)
        return true
    }

    /** The request under [key] ended with [outcome]. Ignored when the screen cleared the key meanwhile. */
    fun finish(key: String, outcome: T) {
        if (entries.containsKey(key)) entries[key] = Entry(outcome, claimed = false)
    }

    /** The outcome under [key] if nobody claimed it yet (then it is claimed); null otherwise. */
    fun claim(key: String): T? {
        val entry = entries[key] ?: return null
        val outcome = entry.outcome ?: return null
        if (entry.claimed) return null
        entries[key] = Entry(outcome, claimed = true)
        return outcome
    }

    /** Gives a claimed outcome back, for a screen that was recreated before it could act on it. */
    fun unclaim(key: String) {
        val entry = entries[key] ?: return
        val outcome = entry.outcome ?: return
        if (entry.claimed) entries[key] = Entry(outcome, claimed = false)
    }

    fun clear(key: String) {
        entries.remove(key)
    }
}
