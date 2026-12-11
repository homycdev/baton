package com.homycdev.baton.system

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update

/**
 * What the user is looking at right now, so notifications aren't posted for things already on
 * screen. SessionScreen sets [openSession] and FanOutScreen [openFanOut] in a DisposableEffect;
 * SystemIntegration sets [appVisible] from ProcessLifecycleOwner.
 */
object ForegroundState {
    private val _appVisible = MutableStateFlow(false)
    val appVisible: StateFlow<Boolean> = _appVisible

    private val _openSession = MutableStateFlow<Pair<String, String>?>(null)
    /** (machineId, sessionId) of the session screen currently shown, if any. */
    val openSession: StateFlow<Pair<String, String>?> = _openSession

    /** The session the user is watching right now (app visible and that session on screen), else null. */
    val watching: Flow<Pair<String, String>?> =
        combine(_appVisible, _openSession) { visible, open -> if (visible) open else null }.distinctUntilChanged()

    fun setAppVisible(visible: Boolean) {
        _appVisible.value = visible
    }

    fun setOpenSession(machineId: String?, sessionId: String?) {
        _openSession.value = if (machineId != null && sessionId != null) machineId to sessionId else null
    }

    /**
     * Clears [openSession] only if it still points at this session. Prefer this in
     * `onDispose`: during an animated screen change the next session screen may already have
     * registered itself before the previous one is disposed.
     */
    fun clearOpenSession(machineId: String, sessionId: String) {
        _openSession.update { current -> if (current == (machineId to sessionId)) null else current }
    }

    /** True when the app is visible and showing exactly this session. */
    fun isWatching(machineId: String, sessionId: String): Boolean =
        _appVisible.value && _openSession.value == (machineId to sessionId)

    private val _openFanOut = MutableStateFlow<String?>(null)

    /** Group id of the fan-out screen currently shown, if any. */
    val openFanOut: StateFlow<String?> = _openFanOut

    /** The fan-out the user is watching right now (app visible and that fan-out on screen), else null. */
    val watchingFanOut: Flow<String?> =
        combine(_appVisible, _openFanOut) { visible, open -> if (visible) open else null }.distinctUntilChanged()

    fun setOpenFanOut(groupId: String?) {
        _openFanOut.value = groupId
    }

    /** Clears [openFanOut] only if it still points at this fan-out (see [clearOpenSession]). */
    fun clearOpenFanOut(groupId: String) {
        _openFanOut.update { current -> if (current == groupId) null else current }
    }

    /** True when the app is visible and showing this fan-out. */
    fun isWatchingFanOut(groupId: String): Boolean = _appVisible.value && _openFanOut.value == groupId
}
