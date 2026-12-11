package com.homycdev.baton.ui.screens.newsession

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.store.JsonDataSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.IOException

/*
 * What the new-session sheet remembers across restarts (docs/research/ux-landscape.md §4.5: "defaults are
 * remembered per machine and project"): the last computer and agent, the last folder per computer, model /
 * permissions / effort / Ultracode per computer, agent and project, and the last fan-out setup. "Full auto" is
 * never remembered. Stored as JSON in the app's own DataStore file `new_session.json`.
 */

/** How many runs of one agent a fan-out started on one computer. */
@Serializable
internal data class SavedRunCount(val machineId: String, val agent: Agent, val count: Int)

@Serializable
internal data class FanOutPrefs(
    val runs: List<SavedRunCount> = emptyList(),
    val isolate: Boolean = true,
    val sameSettings: Boolean = true,
    /** Settings shared by every run of an agent, by `Agent.wire`. */
    val options: Map<String, RunOptions> = emptyMap(),
)

@Serializable
internal data class NewSessionPrefs(
    val machineId: String? = null,
    val agent: Agent? = null,
    /** Last folder per computer. */
    val folders: Map<String, String> = emptyMap(),
    /** By [optionsKey]: per computer and agent, and per computer, agent and project. Oldest first. */
    val options: Map<String, RunOptions> = emptyMap(),
    val fanOut: FanOutPrefs = FanOutPrefs(),
)

private const val MaxFolders = 40
private const val MaxOptions = 160

/** Key of remembered options: per computer and agent, or per computer, agent and project folder. */
internal fun optionsKey(machineId: String, agent: Agent, cwd: String? = null): String {
    val base = "$machineId/${agent.wire}"
    return if (cwd.isNullOrBlank()) base else "$base|${cwd.trim().trimEnd('/', '\\').ifEmpty { cwd.trim() }}"
}

/** The remembered options for a project, else for the computer and agent, else null. */
internal fun NewSessionPrefs.optionsFor(machineId: String, agent: Agent, cwd: String?): RunOptions? =
    cwd?.let { options[optionsKey(machineId, agent, it)] } ?: options[optionsKey(machineId, agent)]

/** After a session started from the sheet. */
internal fun NewSessionPrefs.withSingleStart(machineId: String, agent: Agent, cwd: String, chosen: RunOptions): NewSessionPrefs {
    val remembered = chosen.forMemory()
    return copy(
        machineId = machineId,
        agent = agent,
        folders = folders.putLast(machineId, cwd, MaxFolders),
        options = options
            .putLast(optionsKey(machineId, agent), remembered, MaxOptions)
            .putLast(optionsKey(machineId, agent, cwd), remembered, MaxOptions),
    )
}

/** After a fan-out started: its runs, folders and settings (never "Full auto"). */
internal fun NewSessionPrefs.withFanOutStart(
    runs: List<SavedRunCount>,
    folders: Map<String, String>,
    isolate: Boolean,
    sameSettings: Boolean,
    shared: Map<String, RunOptions>,
): NewSessionPrefs {
    var allFolders = this.folders
    folders.forEach { (machine, cwd) -> allFolders = allFolders.putLast(machine, cwd, MaxFolders) }
    return copy(
        folders = allFolders,
        fanOut = FanOutPrefs(
            runs = runs.filter { it.count > 0 },
            isolate = isolate,
            sameSettings = sameSettings,
            options = shared.mapValues { it.value.forMemory() },
        ),
    )
}

/** Moves [key] to the end (newest) and keeps at most [max] entries. */
private fun <V> Map<String, V>.putLast(key: String, value: V, max: Int): Map<String, V> {
    val updated = LinkedHashMap(this)
    updated.remove(key)
    updated[key] = value
    while (updated.size > max) updated.remove(updated.keys.first())
    return updated
}

/** The DataStore behind [NewSessionPrefs]; one per process. Reads and writes run on the IO dispatcher. */
internal class NewSessionPrefsStore private constructor(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val store: DataStore<NewSessionPrefs> = DataStoreFactory.create(
        serializer = JsonDataSerializer(NewSessionPrefs.serializer(), NewSessionPrefs()),
        corruptionHandler = ReplaceFileCorruptionHandler { NewSessionPrefs() },
        scope = scope,
        produceFile = { context.dataStoreFile(FILE_NAME) },
    )

    /** Null until the file has been read. */
    val prefs: StateFlow<NewSessionPrefs?> = store.data
        .map<NewSessionPrefs, NewSessionPrefs?> { it }
        .catch { e ->
            if (e !is IOException) throw e
            Log.w(TAG, "Couldn't read the new-session choices", e)
            emit(NewSessionPrefs())
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    fun update(transform: (NewSessionPrefs) -> NewSessionPrefs) {
        scope.launch {
            try {
                store.updateData(transform)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't save the new-session choices", e)
            }
        }
    }

    companion object {
        private const val TAG = "Baton"
        private const val FILE_NAME = "new_session.json"

        @Volatile private var instance: NewSessionPrefsStore? = null

        fun get(context: Context): NewSessionPrefsStore =
            instance ?: synchronized(this) {
                instance ?: NewSessionPrefsStore(context.applicationContext).also { instance = it }
            }
    }
}

@Composable
internal fun rememberNewSessionPrefsStore(): NewSessionPrefsStore {
    val context = LocalContext.current
    return remember(context) { NewSessionPrefsStore.get(context) }
}
