package com.homycdev.baton.ui.nav

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.homycdev.baton.data.protocol.BatonJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

@Serializable
sealed interface Route {
    /** Stable key for SaveableStateHolder (keeps scroll position etc. across navigation). */
    val key: String

    @Serializable @SerialName("home")
    data object Home : Route { override val key get() = "home" }

    @Serializable @SerialName("inbox")
    data object Inbox : Route { override val key get() = "inbox" }

    @Serializable @SerialName("machines")
    data object Machines : Route { override val key get() = "machines" }

    @Serializable @SerialName("session")
    data class Session(val machineId: String, val sessionId: String) : Route {
        override val key get() = "session/$machineId/$sessionId"
    }

    /** One computer: its chats grouped by project. */
    @Serializable @SerialName("machine")
    data class Machine(val machineId: String) : Route {
        override val key get() = "machine/$machineId"
    }

    /** One computer's settings (away mode, terminal approvals, Codex terminal control, forget). */
    @Serializable @SerialName("machineSettings")
    data class MachineSettings(val machineId: String) : Route {
        override val key get() = "machine/$machineId/settings"
    }

    @Serializable @SerialName("settings")
    data object Settings : Route { override val key get() = "settings" }

    @Serializable @SerialName("haptics")
    data object HapticsLab : Route { override val key get() = "haptics" }

    /** [link] is a scanned/deep-linked `baton://pair?...` URI, if any. */
    @Serializable @SerialName("pair")
    data class Pair(val link: String? = null) : Route { override val key get() = "pair" }

    @Serializable @SerialName("onboarding")
    data object Onboarding : Route { override val key get() = "onboarding" }
}

val Route.isTab: Boolean get() = this is Route.Home || this is Route.Inbox || this is Route.Machines

/** Minimal back-stack navigator. Tabs are roots; everything else is pushed on top. */
@Stable
class Navigator(initial: List<Route>) {
    val backStack: SnapshotStateList<Route> = mutableStateListOf<Route>().apply { addAll(initial) }

    val current: Route get() = backStack.last()

    /** The tab whose content is (or is under) the current screen. */
    val currentTab: Route get() = backStack.lastOrNull { it.isTab } ?: Route.Home

    fun push(route: Route) {
        if (backStack.lastOrNull() == route) return
        // Re-opening a session that is already on the stack brings it to the top instead of duplicating.
        backStack.remove(route)
        backStack.add(route)
    }

    fun pop(): Boolean {
        if (backStack.size > 1) {
            backStack.removeAt(backStack.lastIndex)
            return true
        }
        if (current != Route.Home && current.isTab) {
            backStack[0] = Route.Home
            return true
        }
        return false
    }

    fun selectTab(tab: Route) {
        require(tab.isTab)
        backStack.clear()
        backStack.add(tab)
    }

    /**
     * Removes every pushed screen that [matches] (e.g. a computer's screens after it was forgotten).
     * The tab at the root always stays.
     */
    fun removeWhere(matches: (Route) -> Boolean) {
        val root = backStack.first()
        backStack.removeAll { it !== root && matches(it) }
    }

    fun resetTo(route: Route) {
        backStack.clear()
        backStack.add(route)
    }

    val canPop: Boolean get() = backStack.size > 1 || current != Route.Home

    companion object {
        private val listSerializer = ListSerializer(Route.serializer())

        val Saver: Saver<Navigator, String> = Saver(
            save = { BatonJson.encodeToString(listSerializer, it.backStack.toList()) },
            restore = { Navigator(BatonJson.decodeFromString(listSerializer, it).ifEmpty { listOf(Route.Home) }) },
        )
    }
}
