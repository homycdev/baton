package com.homycdev.baton.ui.screens.machines

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.homycdev.baton.system.NotificationChannels

/** What Android currently lets Baton do with notifications. */
internal data class NotificationStatus(
    /** POST_NOTIFICATIONS granted (always true before Android 13). */
    val permitted: Boolean,
    /** Notifications are on for the app in system settings. */
    val enabled: Boolean,
    /** Android 16+: Live Updates (promoted ongoing notifications) are allowed. */
    val canPromote: Boolean,
    /** Baton's notification channels the user turned off in Android's settings. */
    val blockedChannels: Set<String> = emptySet(),
) {
    val allowed: Boolean get() = permitted && enabled

    /** Notifications of [channel] can't appear: all of Baton's are off, or that channel is. */
    fun blocked(channel: String): Boolean = !allowed || channel in blockedChannels
}

/**
 * Notification permission state plus the actions to fix it (runtime request on Android 13+, the
 * app's notification settings, the Live Update promotion settings on Android 16+). Refreshes on
 * every resume.
 */
@Stable
internal class NotificationAccess(private val context: Context) {
    var status by mutableStateOf(readNotificationStatus(context))
        private set

    internal var launcher: ManagedActivityResultLauncher<String, Boolean>? = null
    internal var pending: ((Boolean) -> Unit)? = null
    internal var openSettingsIfBlocked: Boolean = false

    /** Android 13+ and the runtime permission isn't granted yet: the system dialog is the fix. */
    val needsRuntimeRequest: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !status.permitted

    fun refresh() {
        status = readNotificationStatus(context)
    }

    /**
     * Ask for notifications. Shows the system dialog where possible; when Android won't show it
     * (or notifications are off in settings) and [openSettingsIfBlocked] is set, opens the app's
     * notification settings instead. [onResult] gets whether notifications are allowed now.
     */
    fun request(openSettingsIfBlocked: Boolean, onResult: (Boolean) -> Unit = {}) {
        val current = readNotificationStatus(context).also { status = it }
        if (current.allowed) {
            onResult(true)
            return
        }
        val launcher = launcher
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !current.permitted && launcher != null) {
            pending = onResult
            this.openSettingsIfBlocked = openSettingsIfBlocked
            try {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (e: Exception) {
                pending = null
                if (openSettingsIfBlocked) openAppNotificationSettings(context)
                onResult(false)
            }
        } else {
            if (openSettingsIfBlocked) openAppNotificationSettings(context)
            onResult(false)
        }
    }

    fun openSettings() = openAppNotificationSettings(context)

    /** One channel's page in Android's settings (all of Baton's notifications when they are off as a whole). */
    fun openChannelSettings(channel: String) {
        if (!status.allowed) openAppNotificationSettings(context) else openChannelNotificationSettings(context, channel)
    }

    fun openPromotionSettings() = openLiveUpdateSettings(context)
}

@Composable
internal fun rememberNotificationAccess(): NotificationAccess {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val access = remember(context) { NotificationAccess(context) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        access.refresh()
        if (!granted && access.openSettingsIfBlocked && activity != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
        ) {
            // Android didn't show the dialog (denied before): settings are the only way left.
            openAppNotificationSettings(context)
        }
        val callback = access.pending
        access.pending = null
        callback?.invoke(granted && access.status.enabled)
    }
    SideEffect { access.launcher = launcher }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { access.refresh() }
    return access
}

internal fun readNotificationStatus(context: Context): NotificationStatus {
    val manager = NotificationManagerCompat.from(context)
    val permitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    val enabled = runCatching { manager.areNotificationsEnabled() }.getOrDefault(true)
    val canPromote = Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
        runCatching { manager.canPostPromotedNotifications() }.getOrDefault(false)
    val platform = context.getSystemService(NotificationManager::class.java)
    val blocked = NotificationChannels.USER_FACING.filterTo(HashSet()) { id ->
        runCatching { platform?.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE }.getOrDefault(false)
    }
    return NotificationStatus(permitted = permitted, enabled = enabled, canPromote = canPromote, blockedChannels = blocked)
}

internal fun openChannelNotificationSettings(context: Context, channel: String) {
    val intent = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .putExtra(Settings.EXTRA_CHANNEL_ID, channel)
    runCatching { context.startActivity(intent) }.onFailure { openAppNotificationSettings(context) }
}

internal fun openAppNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    runCatching { context.startActivity(intent) }.onFailure {
        try {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            )
        } catch (_: RuntimeException) {
            // no settings screen to open
        }
    }
}

/** Android 16: the per-app "Live Updates" (promoted notifications) switch. */
internal fun openLiveUpdateSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        runCatching { context.startActivity(intent) }.onFailure { openAppNotificationSettings(context) }
    } else {
        openAppNotificationSettings(context)
    }
}
