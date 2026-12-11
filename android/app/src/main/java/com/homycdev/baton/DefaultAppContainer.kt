package com.homycdev.baton

import android.app.Application
import android.util.Log
import com.homycdev.baton.data.demo.demoRepository
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.repo.BatonRepositoryImpl
import com.homycdev.baton.data.repo.SwitchingRepository
import com.homycdev.baton.data.settings.AppSettingsStore
import com.homycdev.baton.data.settings.AppSettingsStoreImpl
import com.homycdev.baton.haptics.HapticEngine
import com.homycdev.baton.haptics.HapticsEngineImpl
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The app's object graph, built once in [BatonApp.onCreate]. Construction does no I/O: settings,
 * paired computers and caches load in the background, and [AppSettingsStore.ready] reports when
 * the first screen can be shown.
 */
internal class DefaultAppContainer(app: Application) : AppContainer {

    /** Lives as long as the process. */
    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.e(TAG, "Uncaught error in the app scope", e) },
    )

    private val realRepository = BatonRepositoryImpl(app, appScope, startSuspended = true)

    private val settingsStore = AppSettingsStoreImpl(app, appScope, alsoWaitFor = realRepository.loaded)

    override val settings: AppSettingsStore = settingsStore

    override val haptics: HapticEngine = HapticsEngineImpl(app)

    override val repository: BatonRepository = SwitchingRepository(
        real = realRepository,
        settings = settingsStore.settings,
        settingsLoaded = settingsStore.loaded,
        scope = appScope,
        demoFactory = { scope -> demoRepository(scope) },
    )

    init {
        // The haptic engine is driven from the UI thread; keep it in step with the settings.
        appScope.launch(Dispatchers.Main.immediate) {
            settingsStore.settings
                .map { it.hapticsEnabled to it.hapticIntensity.coerceIn(MIN_INTENSITY, 1f) }
                .distinctUntilChanged()
                .collect { (enabled, intensity) ->
                    haptics.enabled = enabled
                    haptics.intensity = intensity
                }
        }
        appScope.launch(Dispatchers.Main.immediate) {
            settingsStore.settings
                .map { it.streamingTexture }
                .distinctUntilChanged()
                .collect { on -> (haptics as? HapticsEngineImpl)?.textureEnabled = on }
        }
    }

    private companion object {
        const val TAG = "Baton"
        const val MIN_INTENSITY = 0.2f
    }
}
