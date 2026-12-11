package com.homycdev.baton.ui.screens.session

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Unsent composer text per session (audit m1): kept in memory for instant restore when you come
 * back, and on disk (app-private DataStore, excluded from backups) so it survives the app being
 * closed. Cleared when the message is sent. At most [MAX_DRAFTS] drafts, the oldest go first.
 *
 * Main thread only, except the disk work which runs on [Dispatchers.IO].
 */
internal object SessionDrafts {
    private const val MAX_DRAFTS = 40
    private const val WRITE_DELAY_MS = 400L
    private const val SEP = '\u0001'

    private val memory = HashMap<String, String>()
    private val writes = HashMap<String, Job>()
    private var store: DataStore<Preferences>? = null

    private fun key(machineId: String, sessionId: String) = "$machineId/$sessionId"

    private fun dataStore(context: Context): DataStore<Preferences> =
        store ?: PreferenceDataStoreFactory.create(
            produceFile = { context.applicationContext.preferencesDataStoreFile("session_drafts") },
        ).also { store = it }

    /** The draft if this process already knows it (no disk access). */
    fun peek(machineId: String, sessionId: String): String? = memory[key(machineId, sessionId)]

    /** The saved draft, from memory or disk. */
    suspend fun load(context: Context, machineId: String, sessionId: String): String? {
        val k = key(machineId, sessionId)
        memory[k]?.let { return it }
        val ds = dataStore(context)
        val raw = withContext(Dispatchers.IO) { ds.data.first()[stringPreferencesKey(k)] } ?: return null
        val text = raw.substringAfter(SEP, "")
        if (text.isNotEmpty() && !memory.containsKey(k)) memory[k] = text
        return memory[k]
    }

    /** Remembers [text] (empty clears it); written to disk shortly after typing pauses. */
    fun save(context: Context, machineId: String, sessionId: String, text: String) {
        val k = key(machineId, sessionId)
        if (text.isBlank()) memory.remove(k) else memory[k] = text
        writes.remove(k)?.cancel()
        val ds = dataStore(context)
        writes[k] = sessionRequestScope.launch {
            delay(WRITE_DELAY_MS)
            withContext(Dispatchers.IO) {
                ds.edit { prefs ->
                    val prefKey = stringPreferencesKey(k)
                    if (text.isBlank()) {
                        prefs.remove(prefKey)
                    } else {
                        prefs[prefKey] = "${System.currentTimeMillis()}$SEP$text"
                        val all = prefs.asMap().entries.filter { it.value is String }
                        if (all.size > MAX_DRAFTS) {
                            all.sortedBy { (it.value as String).substringBefore(SEP).toLongOrNull() ?: 0L }
                                .take(all.size - MAX_DRAFTS)
                                .forEach { prefs.remove(stringPreferencesKey(it.key.name)) }
                        }
                    }
                }
            }
            writes.remove(k)
        }
    }
}
