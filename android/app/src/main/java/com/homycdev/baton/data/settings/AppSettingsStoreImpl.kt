package com.homycdev.baton.data.settings

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.homycdev.baton.data.store.JsonDataSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * [AppSettingsStore] persisted as JSON in a DataStore file (`app_settings.json`). Fields added in
 * later versions take their defaults from [AppSettings]; a corrupt file is replaced by defaults.
 *
 * [ready] turns true once the file has been read and [alsoWaitFor] is true (the paired computers
 * are loaded, so the first screen doesn't flash an empty state), or [alsoWaitForTimeoutMs] passed.
 */
internal class AppSettingsStoreImpl(
    context: Context,
    scope: CoroutineScope,
    alsoWaitFor: Flow<Boolean> = flowOf(true),
    alsoWaitForTimeoutMs: Long = 1_500L,
) : AppSettingsStore {
    private val appContext = context.applicationContext

    private val dataStore: DataStore<AppSettings> = DataStoreFactory.create(
        serializer = JsonDataSerializer(AppSettings.serializer(), AppSettings()),
        corruptionHandler = ReplaceFileCorruptionHandler { AppSettings() },
        produceFile = { appContext.dataStoreFile(FILE_NAME) },
    )

    private val _settings = MutableStateFlow(AppSettings())
    private val _loaded = MutableStateFlow(false)
    private val _ready = MutableStateFlow(false)

    override val settings: StateFlow<AppSettings> = _settings.asStateFlow()
    override val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** The persisted values are known (unlike [ready], doesn't wait for anything else). */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { e ->
                    if (e !is IOException) throw e
                    Log.e(TAG, "Couldn't read settings; using defaults", e)
                    emit(AppSettings())
                }
                .collect { value ->
                    _settings.value = value.sanitized()
                    _loaded.value = true
                }
        }
        scope.launch {
            _loaded.first { it }
            withTimeoutOrNull(alsoWaitForTimeoutMs) { alsoWaitFor.first { it } }
            _ready.value = true
        }
    }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        try {
            val saved = dataStore.updateData { current -> transform(current).sanitized() }
            _settings.value = saved
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.e(TAG, "Couldn't save settings; keeping the change for this session", e)
            _settings.value = transform(_settings.value).sanitized()
        }
    }

    private fun AppSettings.sanitized(): AppSettings {
        val intensity = if (hapticIntensity.isNaN()) 1f else hapticIntensity.coerceIn(MIN_INTENSITY, 1f)
        return if (intensity == hapticIntensity) this else copy(hapticIntensity = intensity)
    }

    private companion object {
        const val TAG = "BatonSettings"
        const val FILE_NAME = "app_settings.json"
        const val MIN_INTENSITY = 0.2f
    }
}
