package com.homycdev.baton.ui.screens.fanout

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
import com.homycdev.baton.data.repo.FanOutResult
import com.homycdev.baton.data.store.JsonDataSerializer
import com.homycdev.baton.ui.screens.newsession.isFullAuto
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
 * What this phone knows about fan-outs beyond the sessions themselves, kept across restarts in the DataStore file
 * `fanout.json`: the fan-outs it started (the whole prompt, and why runs didn't start, which no bridge reports) and
 * which run the user kept. Bridges keep a group's runs for 30 days, so older records are dropped.
 */

/** One target of a fan-out this phone started, and how its start went. */
@Serializable
internal data class SavedLaunchTarget(
    val index: Int,
    val machineId: String,
    val machineName: String,
    val agent: Agent,
    val cwd: String,
    val model: String? = null,
    /** Never a "Full auto" mode (a retry starts with the agent's default instead). */
    val mode: String? = null,
    val effort: String? = null,
    val ultracode: Boolean = false,
    /** The started session, or null. */
    val sessionId: String? = null,
    /** Why it didn't start, or null. */
    val error: String? = null,
    /** It was started in its own worktree (`isolate: "worktree"`). */
    val worktree: Boolean = false,
)

@Serializable
internal data class SavedLaunch(
    val groupId: String,
    val prompt: String,
    val label: String? = null,
    val startedAt: Long,
    val targets: List<SavedLaunchTarget>,
)

/** The user's decision about a fan-out. */
@Serializable
internal data class FanOutChoice(
    /** Key of the kept run (`machineId/sessionId`), or null. */
    val winner: String? = null,
    /** Taken off Home without keeping a run. */
    val dismissed: Boolean = false,
    val at: Long = 0,
    /** How long each run had taken when one was kept (later work, like the merge, doesn't count). */
    val elapsed: Map<String, Long> = emptyMap(),
)

@Serializable
internal data class FanOutMemory(
    val launches: Map<String, SavedLaunch> = emptyMap(),
    val choices: Map<String, FanOutChoice> = emptyMap(),
)

/** Records are dropped after this long (bridges forget fan-out metadata after 30 days too). */
internal const val FanOutMemoryMs: Long = 35L * 24 * 60 * 60 * 1000
private const val MaxLaunches = 60
private const val MaxChoices = 200

/** [launch] added (newest), old records pruned. */
internal fun FanOutMemory.withLaunch(launch: SavedLaunch, now: Long): FanOutMemory =
    copy(launches = (launches - launch.groupId + (launch.groupId to launch))).pruned(now)

internal fun FanOutMemory.withChoice(groupId: String, choice: FanOutChoice, now: Long): FanOutMemory =
    copy(choices = (choices - groupId + (groupId to choice))).pruned(now)

/** A retried run's outcome. */
internal fun FanOutMemory.withRetry(groupId: String, index: Int, sessionId: String?, error: String?): FanOutMemory {
    val launch = launches[groupId] ?: return this
    val targets = launch.targets.map { if (it.index == index) it.copy(sessionId = sessionId, error = error) else it }
    return copy(launches = launches + (groupId to launch.copy(targets = targets)))
}

internal fun FanOutMemory.pruned(now: Long): FanOutMemory {
    val launches = launches.filterValues { now - it.startedAt <= FanOutMemoryMs }.entries.toList().takeLast(MaxLaunches)
    val choices = choices.filterValues { now - it.at <= FanOutMemoryMs }.entries.toList().takeLast(MaxChoices)
    return FanOutMemory(
        launches = launches.associateTo(LinkedHashMap()) { it.key to it.value },
        choices = choices.associateTo(LinkedHashMap()) { it.key to it.value },
    )
}

/** What the phone saves about a fan-out it just started. */
internal fun savedLaunch(
    prompt: String,
    result: FanOutResult,
    machineName: (String) -> String,
    worktree: (index: Int) -> Boolean,
    now: Long,
): SavedLaunch {
    val label = result.runs.firstNotNullOfOrNull { it.session?.group?.label?.takeIf(String::isNotBlank) }
        ?: prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(60)
    return SavedLaunch(
        groupId = result.groupId,
        prompt = prompt,
        label = label,
        startedAt = now,
        targets = result.runs.mapIndexed { index, run ->
            val t = run.target
            SavedLaunchTarget(
                index = run.session?.group?.index ?: index,
                machineId = t.machineId,
                machineName = machineName(t.machineId),
                agent = t.agent,
                cwd = t.cwd,
                model = t.model,
                mode = t.mode?.takeUnless { isFullAuto(it) },
                effort = t.effort,
                ultracode = t.ultracode,
                sessionId = run.session?.id,
                error = if (run.session == null) run.error ?: "Didn't start" else null,
                worktree = worktree(index),
            )
        },
    )
}

/** The DataStore behind [FanOutMemory]; one per process. Reads and writes run on the IO dispatcher. */
internal class FanOutStore private constructor(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val store: DataStore<FanOutMemory> = DataStoreFactory.create(
        serializer = JsonDataSerializer(FanOutMemory.serializer(), FanOutMemory()),
        corruptionHandler = ReplaceFileCorruptionHandler { FanOutMemory() },
        scope = scope,
        produceFile = { context.dataStoreFile(FILE_NAME) },
    )

    /** Null until the file has been read. */
    val memory: StateFlow<FanOutMemory?> = store.data
        .map<FanOutMemory, FanOutMemory?> { it }
        .catch { e ->
            if (e !is IOException) throw e
            Log.w(TAG, "Couldn't read the fan-out records", e)
            emit(FanOutMemory())
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    fun update(transform: (FanOutMemory) -> FanOutMemory) {
        scope.launch {
            try {
                store.updateData(transform)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't save the fan-out records", e)
            }
        }
    }

    fun recordLaunch(launch: SavedLaunch) = update { it.withLaunch(launch, System.currentTimeMillis()) }

    fun keep(groupId: String, winnerKey: String, elapsed: Map<String, Long> = emptyMap()) =
        update {
            it.withChoice(groupId, FanOutChoice(winner = winnerKey, at = System.currentTimeMillis(), elapsed = elapsed), System.currentTimeMillis())
        }

    fun dismiss(groupId: String) =
        update { it.withChoice(groupId, FanOutChoice(dismissed = true, at = System.currentTimeMillis()), System.currentTimeMillis()) }

    /** Undoes [keep] or [dismiss]. */
    fun reopen(groupId: String) = update { it.copy(choices = it.choices - groupId) }

    companion object {
        private const val TAG = "Baton"
        private const val FILE_NAME = "fanout.json"

        @Volatile private var instance: FanOutStore? = null

        fun get(context: Context): FanOutStore =
            instance ?: synchronized(this) {
                instance ?: FanOutStore(context.applicationContext).also { instance = it }
            }
    }
}

@Composable
internal fun rememberFanOutStore(): FanOutStore {
    val context = LocalContext.current
    return remember(context) { FanOutStore.get(context) }
}
