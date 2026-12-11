package com.homycdev.baton.system

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.RemoteInput
import com.homycdev.baton.AppContainer
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.BatonJson
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.ErrorCodes
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonException
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.haptics.HapticSignature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles notification actions: Allow / Deny / "Deny with note" / question options on approval
 * notifications, inline replies on finished turns, "Unpin" and "Pause alerts" on the status
 * notification, "Resume" on the paused notice, and dismissals. Never offers "Always allow" — that
 * needs the in-app explanation.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            ACTION_RESPOND, ACTION_DENY_NOTE -> {
                val parsed = RespondRequest.from(intent) ?: return
                val request = if (intent.action == ACTION_DENY_NOTE) {
                    parsed.withDenyNote(RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_DENY_NOTE))
                } else {
                    parsed
                }
                val container = SystemIntegration.containerOrNull(app) ?: return
                val pending = goAsync()
                SystemIntegration.scope.launch {
                    try {
                        NotificationResponses.respond(app, container, request)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Responding from a notification failed", e)
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                val machineId = intent.getStringExtra(EXTRA_MACHINE_ID)
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                if (text.isNullOrEmpty() || machineId == null || sessionId == null) return
                val notice = intent.getStringExtra(EXTRA_NOTICE)?.let { raw ->
                    try {
                        BatonJson.decodeFromString(Notice.serializer(), raw)
                    } catch (e: IllegalArgumentException) {
                        null
                    }
                }
                val machineName = intent.getStringExtra(EXTRA_MACHINE_NAME).orEmpty()
                val container = SystemIntegration.containerOrNull(app) ?: return
                val pending = goAsync()
                SystemIntegration.scope.launch {
                    try {
                        NotificationResponses.reply(app, container, machineId, machineName, sessionId, notice, text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Replying from a notification failed", e)
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_DISMISSED -> intent.getStringExtra(EXTRA_KEY)?.let(SystemIntegration::onApprovalDismissed)
            ACTION_PAUSE -> SystemIntegration.pauseBackgroundConnection(app)
            ACTION_RESUME -> SystemIntegration.resumeBackgroundConnection(app)
            ACTION_UNPIN -> ConnectionService.onUnpin()
            ACTION_STATUS_DISMISSED -> ConnectionService.onStatusDismissed()
        }
    }

    companion object {
        private const val TAG = "NotificationAction"

        internal const val ACTION_RESPOND = "com.homycdev.baton.action.RESPOND"
        internal const val ACTION_DENY_NOTE = "com.homycdev.baton.action.DENY_NOTE"
        internal const val ACTION_REPLY = "com.homycdev.baton.action.REPLY"
        internal const val ACTION_DISMISSED = "com.homycdev.baton.action.APPROVAL_DISMISSED"
        internal const val ACTION_PAUSE = "com.homycdev.baton.action.PAUSE_BACKGROUND"
        internal const val ACTION_STATUS_DISMISSED = "com.homycdev.baton.action.STATUS_DISMISSED"
        internal const val ACTION_RESUME = "com.homycdev.baton.action.RESUME_BACKGROUND"
        internal const val ACTION_UNPIN = "com.homycdev.baton.action.UNPIN_LIVE_UPDATE"

        internal const val KEY_REPLY = "baton.reply"
        internal const val KEY_DENY_NOTE = "baton.denyNote"

        private const val EXTRA_MACHINE_ID = "baton.machineId"
        private const val EXTRA_MACHINE_NAME = "baton.machineName"
        private const val EXTRA_SESSION_ID = "baton.sessionId"
        private const val EXTRA_APPROVAL_ID = "baton.approvalId"
        private const val EXTRA_DECISION = "baton.decision"
        private const val EXTRA_ANSWERS = "baton.answers"
        private const val EXTRA_TITLE = "baton.title"
        private const val EXTRA_KIND = "baton.kind"
        private const val EXTRA_KEY = "baton.key"
        private const val EXTRA_NOTICE = "baton.notice"

        private const val SCHEME = "baton-action"

        internal fun respondPendingIntent(
            context: Context,
            entry: ApprovalEntry,
            decision: String,
            answers: Map<String, String>?,
            index: Int,
        ): PendingIntent {
            val a = entry.approval
            val intent = Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_RESPOND)
                // Unique data keeps one PendingIntent per (request, decision, option).
                .setData(uri("respond", entry.key, decision, index.toString()))
                .putExtra(EXTRA_MACHINE_ID, entry.machineId)
                .putExtra(EXTRA_MACHINE_NAME, entry.machineName)
                .putExtra(EXTRA_SESSION_ID, a.sessionId)
                .putExtra(EXTRA_APPROVAL_ID, a.id)
                .putExtra(EXTRA_DECISION, decision)
                .putExtra(EXTRA_TITLE, NotificationText.approvalTitle(a))
                .putExtra(EXTRA_KIND, a.kind.name)
            if (!answers.isNullOrEmpty()) {
                intent.putExtra(EXTRA_ANSWERS, Bundle().apply { answers.forEach { (k, v) -> putString(k, v) } })
            }
            return PendingIntent.getBroadcast(
                context,
                "respond|${entry.key}|$decision|$index".hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /**
         * "Deny with note": a denial that carries the typed text as its message. Mutable on purpose (the system writes the
         * RemoteInput text into it); explicit component.
         */
        internal fun denyNotePendingIntent(context: Context, entry: ApprovalEntry): PendingIntent {
            val a = entry.approval
            val intent = Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_DENY_NOTE)
                .setData(uri("deny-note", entry.key))
                .putExtra(EXTRA_MACHINE_ID, entry.machineId)
                .putExtra(EXTRA_MACHINE_NAME, entry.machineName)
                .putExtra(EXTRA_SESSION_ID, a.sessionId)
                .putExtra(EXTRA_APPROVAL_ID, a.id)
                .putExtra(EXTRA_DECISION, Decision.DENY)
                .putExtra(EXTRA_TITLE, NotificationText.approvalTitle(a))
                .putExtra(EXTRA_KIND, a.kind.name)
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.getBroadcast(
                context,
                "deny-note|${entry.key}".hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutable,
            )
        }

        /** Mutable on purpose: the system writes the RemoteInput text into it. Explicit component. */
        internal fun replyPendingIntent(context: Context, machineId: String, sessionId: String, notice: Notice): PendingIntent {
            val machineName = SystemIntegration.machineName(machineId)
            val intent = Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_REPLY)
                .setData(uri("reply", machineId, sessionId))
                .putExtra(EXTRA_MACHINE_ID, machineId)
                .putExtra(EXTRA_MACHINE_NAME, machineName)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .putExtra(EXTRA_NOTICE, BatonJson.encodeToString(Notice.serializer(), notice))
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            return PendingIntent.getBroadcast(
                context,
                "reply|$machineId|$sessionId".hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or mutable,
            )
        }

        internal fun dismissPendingIntent(context: Context, key: String): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                "dismiss|$key".hashCode(),
                Intent(context, NotificationActionReceiver::class.java)
                    .setAction(ACTION_DISMISSED)
                    .setData(uri("dismiss", key))
                    .putExtra(EXTRA_KEY, key),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        internal fun pausePendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                "pause".hashCode(),
                Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_PAUSE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        internal fun resumePendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                "resume".hashCode(),
                Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        internal fun unpinPendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                "unpin".hashCode(),
                Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_UNPIN),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        internal fun statusDismissedPendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context,
                "status-dismissed".hashCode(),
                Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_STATUS_DISMISSED),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun uri(kind: String, vararg parts: String): Uri =
            Uri.Builder().scheme(SCHEME).authority(kind).apply { parts.forEach { appendPath(it) } }.build()

        private fun answersFrom(bundle: Bundle?): Map<String, String>? =
            bundle?.keySet()?.mapNotNull { k -> bundle.getString(k)?.let { k to it } }?.toMap()?.takeIf { it.isNotEmpty() }

        internal fun requestFrom(intent: Intent): RespondRequest? {
            val machineId = intent.getStringExtra(EXTRA_MACHINE_ID) ?: return null
            val approvalId = intent.getStringExtra(EXTRA_APPROVAL_ID) ?: return null
            val decision = intent.getStringExtra(EXTRA_DECISION) ?: return null
            if (decision == Decision.ALLOW_ALWAYS) return null // never from a notification
            return RespondRequest(
                machineId = machineId,
                machineName = intent.getStringExtra(EXTRA_MACHINE_NAME).orEmpty(),
                sessionId = intent.getStringExtra(EXTRA_SESSION_ID),
                approvalId = approvalId,
                decision = decision,
                answers = answersFrom(intent.getBundleExtra(EXTRA_ANSWERS)),
                title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Baton" },
                kind = intent.getStringExtra(EXTRA_KIND)?.let { name -> ApprovalKind.entries.firstOrNull { it.name == name } },
            )
        }
    }
}

internal data class RespondRequest(
    val machineId: String,
    val machineName: String,
    val sessionId: String?,
    val approvalId: String,
    val decision: String,
    val answers: Map<String, String>?,
    val title: String,
    val kind: ApprovalKind?,
    /** Told to the agent with a denial ("Deny with note"). */
    val message: String? = null,
) {
    val key: String get() = "$machineId/$approvalId"

    /**
     * The answer of a "Deny with note" reply: always a denial (whatever the intent said), carrying the typed [note]
     * trimmed and capped; a blank note is a plain denial.
     */
    fun withDenyNote(note: CharSequence?): RespondRequest =
        copy(decision = Decision.DENY, answers = null, message = NotificationText.denyMessage(Decision.DENY, note))

    companion object {
        fun from(intent: Intent): RespondRequest? = NotificationActionReceiver.requestFrom(intent)
    }
}

/** The work behind notification actions; runs on [SystemIntegration.scope] within goAsync(). */
internal object NotificationResponses {
    /** goAsync() gives ~10 s; leave room to post the outcome. */
    private const val RESPOND_TIMEOUT_MS = 8_500L
    private const val ONLINE_WAIT_MS = 6_000L

    suspend fun respond(context: Context, container: AppContainer, req: RespondRequest) {
        val key = req.key
        val tag = BatonNotifications.approvalTag(key)
        val known = container.repository.approvals.value.firstOrNull { it.key == key }
            ?: SystemIntegration.notifier?.known(key)
        val sending = NotificationText.sendingText(req.decision, known?.approval?.kind ?: req.kind)
        // Until the answer lands, the "Allowing…" notification stays: the pending list that arrives meanwhile (this
        // answer may have started Baton) must not repost the request with Allow / Deny, nor alert again.
        SystemIntegration.notifier?.beginAnswer(key)
        BatonNotifications.post(
            context, tag, BatonNotifications.ID_APPROVAL,
            if (known != null) BatonNotifications.approval(context, known, alert = false, sending = sending, note = req.message)
            else BatonNotifications.approvalSending(context, key, req.title, sending),
        )
        val machine = req.machineName.ifBlank { "Your computer" }
        // The Inbox's record of this answer says it came from a notification.
        DecisionLog.markNotificationAnswer(key)
        val result = withTimeoutOrNull(RESPOND_TIMEOUT_MS) {
            SystemIntegration.withRepositoryActive {
                val repo = container.repository
                if (!awaitOnline(repo, req.machineId)) {
                    Result.failure(BatonException(ErrorCodes.TIMEOUT, "$machine isn't reachable right now."))
                } else {
                    repo.respond(req.machineId, req.approvalId, req.decision, req.message, req.answers)
                }
            }
        } ?: Result.failure(BatonException(ErrorCodes.TIMEOUT, "$machine didn't answer in time."))
        if (result.isFailure) DecisionLog.unmarkNotificationAnswer(key)

        result.onSuccess {
            BatonNotifications.cancel(context, tag, BatonNotifications.ID_APPROVAL)
            SystemIntegration.notifier?.onAnswered(key)
            container.haptics.play(if (req.decision == Decision.DENY) HapticSignature.Deny else HapticSignature.Approve)
        }.onFailure { e ->
            val code = (e as? BatonException)?.code
            if (code == ErrorCodes.NOT_FOUND || code == ErrorCodes.CONFLICT) {
                // Answered elsewhere or expired: the request is gone, and so is its notification.
                BatonNotifications.cancel(context, tag, BatonNotifications.ID_APPROVAL)
                SystemIntegration.notifier?.onAnswered(key)
                return
            }
            val restored = SystemIntegration.notifier?.restore(key) == true
            if (!restored) {
                if (known != null) {
                    BatonNotifications.post(context, tag, BatonNotifications.ID_APPROVAL, BatonNotifications.approval(context, known, alert = false))
                } else {
                    BatonNotifications.cancel(context, tag, BatonNotifications.ID_APPROVAL)
                }
            }
            BatonNotifications.post(
                context,
                BatonNotifications.errorTag(key),
                BatonNotifications.ID_ERROR,
                BatonNotifications.sendFailed(
                    context, req.machineId, req.sessionId,
                    title = "Couldn't send your answer",
                    message = (e.message?.takeIf { it.isNotBlank() } ?: "$machine didn't respond.") + " Open Baton to try again." +
                        // The note isn't lost: it is right here to copy.
                        (req.message?.let { "\n\nYour note: “$it”" } ?: ""),
                ),
            )
            container.haptics.play(HapticSignature.Alarm)
        }
    }

    suspend fun reply(
        context: Context,
        container: AppContainer,
        machineId: String,
        machineName: String,
        sessionId: String,
        notice: Notice?,
        text: String,
    ) {
        val tag = BatonNotifications.noticeTag(machineId, sessionId)
        val agent = container.repository.sessions.value
            .firstOrNull { it.machineId == machineId && it.session.id == sessionId }?.session?.agent
        val channel = if (notice?.kind == NoticeKind.Error) NotificationChannels.ERRORS else NotificationChannels.COMPLETIONS
        if (notice != null) {
            BatonNotifications.post(
                context, tag, BatonNotifications.ID_NOTICE,
                BatonNotifications.notice(context, machineId, machineName, notice, channel, silent = true, replyAgent = null, replyHistory = text, status = "Sending…"),
            )
        }
        val machine = machineName.ifBlank { "Your computer" }
        val result = withTimeoutOrNull(RESPOND_TIMEOUT_MS) {
            SystemIntegration.withRepositoryActive {
                val repo = container.repository
                if (!awaitOnline(repo, machineId)) {
                    Result.failure(BatonException(ErrorCodes.TIMEOUT, "$machine isn't reachable right now."))
                } else {
                    repo.send(machineId, sessionId, text)
                }
            }
        } ?: Result.failure(BatonException(ErrorCodes.TIMEOUT, "$machine didn't answer in time."))

        result.onSuccess {
            BatonNotifications.cancel(context, tag, BatonNotifications.ID_NOTICE)
            container.haptics.play(HapticSignature.Press)
        }.onFailure { e ->
            val message = e.message?.takeIf { it.isNotBlank() } ?: "$machine didn't respond."
            if (notice != null) {
                BatonNotifications.post(
                    context, tag, BatonNotifications.ID_NOTICE,
                    BatonNotifications.notice(
                        context, machineId, machineName, notice, channel, silent = true,
                        replyAgent = agent, replyHistory = text, status = "Couldn't send: $message",
                    ),
                )
            } else {
                BatonNotifications.post(
                    context, BatonNotifications.errorTag("$machineId/$sessionId"), BatonNotifications.ID_ERROR,
                    BatonNotifications.sendFailed(context, machineId, sessionId, "Couldn't send your message", "$message Open Baton to try again."),
                )
            }
            container.haptics.play(HapticSignature.Alarm)
        }
    }

    /**
     * True once [machineId] is online. After a cold start the paired machines load and connect
     * asynchronously, so a missing or offline machine gets the same short window.
     */
    private suspend fun awaitOnline(repo: BatonRepository, machineId: String): Boolean {
        if (repo.machines.value.any { it.id == machineId && it.online }) return true
        return withTimeoutOrNull(ONLINE_WAIT_MS) {
            repo.machines.first { list -> list.any { it.id == machineId && it.online } }
        } != null
    }
}
