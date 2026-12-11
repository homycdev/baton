package com.homycdev.baton.ui.screens.home

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.homycdev.baton.AppContainer
import com.homycdev.baton.LocalAppContainer
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.ui.components.respondToApproval
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Scope for user-initiated requests (approvals, quick actions) that must finish even if the user
 * navigates away or rotates mid-request. Results are reported back through the screen's own scope.
 */
internal val requestScope: CoroutineScope
    get() = ProcessLifecycleOwner.get().lifecycleScope

/**
 * Sends approval decisions through [respondToApproval] and tracks which approvals have a decision
 * in flight (or accepted and about to disappear), for [com.homycdev.baton.ui.components.ApprovalCard]'s
 * `inFlight`. Failures other than a cancelled confirmation show a snackbar.
 */
@Stable
internal class ApprovalResponder(
    private val context: Context,
    private val container: AppContainer,
    private val uiScope: CoroutineScope,
    private val snackbar: SnackbarHostState,
) {
    private val inFlight = mutableStateMapOf<String, Boolean>()

    fun isInFlight(key: String): Boolean = inFlight[key] == true

    fun respond(entry: ApprovalEntry, decision: String, message: String?, answers: Map<String, String>?) {
        if (inFlight[entry.key] == true) return
        inFlight[entry.key] = true
        requestScope.launch {
            val error = respondToApproval(context, container, entry, decision, message, answers).exceptionOrNull()
                ?: return@launch
            inFlight.remove(entry.key)
            val code = (error as? BatonException)?.code
            if (code == "cancelled") return@launch
            val text = approvalFailureText(code, error.message, entry.machineName)
            if (uiScope.isActive) uiScope.launch { snackbar.showSnackbar(text, withDismissAction = true) }
        }
    }

    /** Forget approvals that are no longer pending. */
    fun retain(pendingKeys: Set<String>) {
        inFlight.keys.filter { it !in pendingKeys }.forEach { inFlight.remove(it) }
    }
}

@Composable
internal fun rememberApprovalResponder(snackbar: SnackbarHostState): ApprovalResponder {
    val context = LocalContext.current
    val container = LocalAppContainer.current
    val uiScope = rememberCoroutineScope()
    return remember(context, container, uiScope, snackbar) {
        ApprovalResponder(context, container, uiScope, snackbar)
    }
}

internal fun approvalFailureText(code: String?, message: String?, machineName: String): String = when (code) {
    "conflict", "not_found" -> "Already answered on $machineName"
    "timeout" -> "$machineName didn't respond in time"
    "unauthorized" -> "$machineName no longer accepts this phone"
    "not_controllable", "unsupported", "bad_request" ->
        message?.takeIf { it.isNotBlank() } ?: "This request can't be answered from the phone"
    else -> "Couldn't reach $machineName"
}

/**
 * Runs a repository call in [requestScope] and shows its outcome as a snackbar from [uiScope]
 * (dropped if the screen is gone by then).
 */
internal fun <T> launchRequest(
    uiScope: CoroutineScope,
    snackbar: SnackbarHostState,
    machineName: String,
    request: suspend () -> Result<T>,
    success: (T) -> String?,
    actionLabel: String? = null,
    onAction: ((T) -> Unit)? = null,
) {
    requestScope.launch {
        val result = request()
        val text = (
            if (result.isSuccess) {
                success(result.getOrThrow())
            } else {
                val error = result.exceptionOrNull()
                val detail = error?.message?.takeIf { it.isNotBlank() }
                when ((error as? BatonException)?.code) {
                    "not_controllable", "unsupported", "bad_request", "agent_unavailable" ->
                        detail ?: "Not possible for this session"
                    "not_found" -> "That session is gone"
                    "timeout" -> "$machineName didn't respond in time"
                    else -> "Couldn't reach $machineName"
                }
            }
            ) ?: return@launch
        if (!uiScope.isActive) return@launch
        uiScope.launch {
            val withAction = actionLabel != null && result.isSuccess
            val r = snackbar.showSnackbar(
                message = text,
                actionLabel = if (withAction) actionLabel else null,
                withDismissAction = !withAction,
                duration = if (withAction) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (r == SnackbarResult.ActionPerformed && result.isSuccess) onAction?.invoke(result.getOrThrow())
        }
    }
}

/** Wall clock that ticks every [periodMs] while the screen is visible (relative times). */
@Composable
internal fun rememberScreenClock(periodMs: Long = 30_000L): Long {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val now by produceState(System.currentTimeMillis(), lifecycle, periodMs) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(periodMs)
            }
        }
    }
    return now
}

/** Section title row ("Needs you", "Today", ...), marked as a heading for TalkBack. */
@Composable
internal fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    count: Int = 0,
    trailing: @Composable (() -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 4.dp, top = 20.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        if (count > 0) {
            Spacer(Modifier.width(8.dp))
            CountBubble(count)
        }
        Spacer(Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
internal fun CountBubble(count: Int, modifier: Modifier = Modifier) {
    Box(
        modifier
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f), CircleShape)
            .padding(horizontal = 7.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (count > 99) "99+" else count.toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

internal data class ControlBadge(val label: String, val icon: ImageVector)

/** Footer badge: where the session is controlled from (docs/DESIGN.md §7). */
internal fun controlBadge(session: Session): ControlBadge = when (session.control) {
    Control.Managed -> ControlBadge("Baton", Icons.Rounded.SettingsRemote)
    Control.History -> ControlBadge("History", Icons.Rounded.History)
    Control.Observed -> when (session.origin) {
        Origin.Desktop -> ControlBadge("Desktop app", Icons.Rounded.Monitor)
        Origin.Ide -> ControlBadge("IDE", Icons.Rounded.Code)
        else -> ControlBadge("Terminal", Icons.Rounded.Terminal)
    }
}

/**
 * A box that pads its content by the part of the keyboard that overlaps it. The app's bottom bar
 * sits below this screen, so plain imePadding() would over-pad by the bar's height.
 */
@Composable
internal fun KeyboardAwareBox(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val density = LocalDensity.current
    var gapPx by remember { mutableIntStateOf(0) }
    Box(
        modifier
            .onGloballyPositioned { c ->
                val rootHeight = c.findRootCoordinates().size.height
                gapPx = (rootHeight - (c.positionInRoot().y + c.size.height)).roundToInt().coerceAtLeast(0)
            }
            .consumeWindowInsets(PaddingValues(bottom = with(density) { gapPx.toDp() }))
            .imePadding(),
        content = content,
    )
}

/** Small icon + label used in card footers. */
@Composable
internal fun MetaBadge(icon: ImageVector, label: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}
