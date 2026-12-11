package com.homycdev.baton.ui.nav

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.homycdev.baton.MainActivity

/**
 * Intents that open a screen. Used by notifications, the Quick Settings tile and deep links
 * (`baton://pair?...` from the system camera / QR scanners). A machine id alone (no session, no
 * tab) opens that computer's screen; a fan-out group id opens that fan-out.
 */
object IntentRoutes {
    const val EXTRA_MACHINE_ID = "baton.machineId"
    const val EXTRA_SESSION_ID = "baton.sessionId"
    const val EXTRA_GROUP_ID = "baton.groupId"
    const val EXTRA_TAB = "baton.tab"
    const val TAB_HOME = "home"
    const val TAB_INBOX = "inbox"
    const val TAB_MACHINES = "machines"

    fun parse(intent: Intent?): Route? {
        if (intent == null) return null
        val data = intent.data
        if (intent.action == Intent.ACTION_VIEW && data != null && data.scheme == "baton" && data.host == "pair") {
            return Route.Pair(link = data.toString())
        }
        intent.getStringExtra(EXTRA_GROUP_ID)?.takeIf { it.isNotEmpty() }?.let { return Route.FanOut(it) }
        val machineId = intent.getStringExtra(EXTRA_MACHINE_ID)
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (!machineId.isNullOrEmpty() && !sessionId.isNullOrEmpty()) return Route.Session(machineId, sessionId)
        if (!machineId.isNullOrEmpty() && intent.getStringExtra(EXTRA_TAB) == null) return Route.Machine(machineId)
        return when (intent.getStringExtra(EXTRA_TAB)) {
            TAB_HOME -> Route.Home
            TAB_INBOX -> Route.Inbox
            TAB_MACHINES -> Route.Machines
            else -> null
        }
    }

    fun sessionIntent(context: Context, machineId: String, sessionId: String): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_MACHINE_ID, machineId)
            putExtra(EXTRA_SESSION_ID, sessionId)
        }

    /** Opens one computer's screen (its chats by project). */
    fun machineIntent(context: Context, machineId: String): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_MACHINE_ID, machineId)
        }

    /** Opens one fan-out (its runs side by side), e.g. from an "all runs finished" notification. */
    fun fanOutIntent(context: Context, groupId: String): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_GROUP_ID, groupId)
        }

    fun tabIntent(context: Context, tab: String): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_TAB, tab)
        }

    /** Distinct request codes per target so PendingIntents don't overwrite each other. */
    fun sessionPendingIntent(context: Context, machineId: String, sessionId: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            ("$machineId/$sessionId").hashCode(),
            sessionIntent(context, machineId, sessionId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun machinePendingIntent(context: Context, machineId: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            ("machine/$machineId").hashCode(),
            machineIntent(context, machineId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun fanOutPendingIntent(context: Context, groupId: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            ("fanout/$groupId").hashCode(),
            fanOutIntent(context, groupId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    fun tabPendingIntent(context: Context, tab: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            ("tab/$tab").hashCode(),
            tabIntent(context, tab),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
