package com.homycdev.baton

import androidx.compose.runtime.staticCompositionLocalOf
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.settings.AppSettingsStore
import com.homycdev.baton.haptics.HapticEngine

/** Manual dependency container, created once in [BatonApp]. */
interface AppContainer {
    val repository: BatonRepository
    val settings: AppSettingsStore
    val haptics: HapticEngine
}

val LocalAppContainer = staticCompositionLocalOf<AppContainer> {
    error("AppContainer not provided")
}
