package com.homycdev.baton.data.settings

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
enum class ThemeMode { System, Dark, Light }

/** Phone-side preferences (persisted with DataStore by AppSettingsStoreImpl). */
@Serializable
data class AppSettings(
    val theme: ThemeMode = ThemeMode.System,
    /** Material You colours from the wallpaper instead of Baton's palette. */
    val dynamicColor: Boolean = false,
    /** Pure-black backgrounds in dark theme. */
    val amoled: Boolean = false,
    val hapticsEnabled: Boolean = true,
    /** 0.2–1.0 */
    val hapticIntensity: Float = 0.7f,
    /** Feather-light ticks while an agent streams text into the open session. */
    val streamingTexture: Boolean = true,
    /** Keep connections alive in the background with a foreground service (needed for pushes). */
    val backgroundConnection: Boolean = true,
    /** Android 16 Live Update (status-bar chip) while agents are working. */
    val liveUpdates: Boolean = true,
    val notifyApprovals: Boolean = true,
    val notifyCompletions: Boolean = true,
    val notifyErrors: Boolean = true,
    /** Require device unlock / biometrics before approving high-risk actions. */
    val confirmHighRisk: Boolean = true,
    val onboardingDone: Boolean = false,
    /** Show sample machines and sessions instead of real ones (first-run "Try the demo"). */
    val demoMode: Boolean = false,
)

interface AppSettingsStore {
    val settings: StateFlow<AppSettings>
    /** True once persisted settings have been loaded (the splash screen waits for it). */
    val ready: StateFlow<Boolean>
    suspend fun update(transform: (AppSettings) -> AppSettings)
}
