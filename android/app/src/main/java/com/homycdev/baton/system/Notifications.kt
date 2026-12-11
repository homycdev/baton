package com.homycdev.baton.system

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import com.homycdev.baton.R
import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.haptics.HapticSignature
import com.homycdev.baton.haptics.NotificationVibrations
import com.homycdev.baton.ui.nav.IntentRoutes

/**
 * Notification channel ids (docs/DESIGN.md §9). Module-visible so Settings can deep-link to a channel's page.
 * Versioned because a channel's vibration is frozen when it is created: bump the suffix when a recipe changes
 * (docs/research/haptics.md §4.2).
 */
internal object NotificationChannels {
    /** HIGH importance, Knock vibration: approvals, questions, plans, "needs input". */
    const val APPROVALS = "approvals.v2"

    /** DEFAULT importance, Chime vibration: finished turns. */
    const val COMPLETIONS = "completions.v2"

    /** DEFAULT importance, Alarm vibration: failed turns, computers that dropped off, send failures. */
    const val ERRORS = "errors.v2"

    /** LOW importance, silent: the background-connection / Live Update status notification. */
    const val STATUS = "status.v1"

    /** Ids of earlier channel versions, deleted at startup so their frozen vibrations go away. */
    val STALE = listOf("approvals", "completions", "errors", "status", "approvals.v1", "completions.v1", "errors.v1")

    /** The channels Settings shows switches for (a user can turn each off in Android's settings). */
    val USER_FACING = listOf(APPROVALS, COMPLETIONS, ERRORS, STATUS)
}

/** Builders and posting helpers for every notification Baton shows. */
internal object BatonNotifications {
    private const val TAG = "BatonNotifications"

    const val GROUP_APPROVALS = "baton.approvals"
    const val GROUP_NOTICES = "baton.notices"

    const val ID_APPROVAL = 1
    const val ID_APPROVAL_SUMMARY = 2
    const val ID_NOTICE = 3
    const val ID_ERROR = 4
    const val ID_LINK = 5
    const val ID_PAUSED = 6
    const val ID_FANOUT = 7
    const val ID_STATUS = 42

    // Accent colours (DESIGN §2.3, light values; the system adjusts contrast for the dark shade).
    private const val COLOR_IRIS = 0xFF5847D8.toInt()
    private const val COLOR_WAITING = 0xFF8A5A00.toInt()
    private const val COLOR_DONE = 0xFF1F7A4B.toInt()
    private const val COLOR_ERROR = 0xFFBA1A1A.toInt()

    private const val SEND_ERROR_TIMEOUT_MS = 3 * 60_000L

    fun approvalTag(key: String) = "approval/$key"
    fun noticeTag(machineId: String, sessionOrNoticeId: String) = "notice/$machineId/$sessionOrNoticeId"
    fun errorTag(key: String) = "error/$key"
    fun linkTag(machineId: String) = "link/$machineId"
    fun fanOutTag(groupId: String) = "fanout/$groupId"

    /** Approval key ("machineId/approvalId") from an approval notification tag, else null. */
    fun keyFromApprovalTag(tag: String?): String? = tag?.takeIf { it.startsWith("approval/") }?.removePrefix("approval/")

    // ------------------------------------------------------------------------------- channels

    /** Creates the four channels. Vibration is frozen at creation, so effects are applied first. */
    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val approvals = NotificationChannel(
            NotificationChannels.APPROVALS,
            context.getString(R.string.channel_approvals),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.channel_approvals_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(true)
            enableLights(true)
            lightColor = COLOR_WAITING
            vibrate(HapticSignature.Knock)
        }
        val completions = NotificationChannel(
            NotificationChannels.COMPLETIONS,
            context.getString(R.string.channel_completions),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.channel_completions_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(true)
            vibrate(HapticSignature.Chime)
        }
        val errors = NotificationChannel(
            NotificationChannels.ERRORS,
            context.getString(R.string.channel_errors),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.channel_errors_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(true)
            vibrate(HapticSignature.Alarm)
        }
        val status = NotificationChannel(
            NotificationChannels.STATUS,
            context.getString(R.string.channel_status),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.channel_status_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        for (stale in NotificationChannels.STALE) {
            try {
                if (nm.getNotificationChannel(stale) != null) nm.deleteNotificationChannel(stale)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Couldn't delete the old channel $stale", e)
            }
        }
        try {
            nm.createNotificationChannels(listOf(approvals, completions, errors, status))
        } catch (e: RuntimeException) {
            Log.w(TAG, "Couldn't create notification channels", e)
        }
    }

    private fun NotificationChannel.vibrate(signature: HapticSignature) {
        try {
            NotificationVibrations.apply(this, signature)
        } catch (e: RuntimeException) {
            // A device quirk in rich channel effects must never cost us the channel itself.
            Log.w(TAG, "Channel vibration for $signature failed; using the default", e)
            enableVibration(true)
        }
    }

    // ------------------------------------------------------------------------------- posting

    /** POST_NOTIFICATIONS granted (API 33+) and notifications not blocked for the app. */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Posts quietly-failing: returns false when notifications are off or the post was rejected. */
    @SuppressLint("MissingPermission")
    fun post(context: Context, tag: String?, id: Int, notification: Notification): Boolean {
        if (!canPost(context)) return false
        return try {
            NotificationManagerCompat.from(context).notify(tag, id, notification)
            true
        } catch (e: SecurityException) {
            false
        } catch (e: RuntimeException) {
            Log.w(TAG, "notify($tag, $id) failed", e)
            false
        }
    }

    fun cancel(context: Context, tag: String?, id: Int) {
        try {
            NotificationManagerCompat.from(context).cancel(tag, id)
        } catch (e: RuntimeException) {
            Log.w(TAG, "cancel($tag, $id) failed", e)
        }
    }

    /** Tags of our currently shown notifications with [id]. */
    fun activeTags(context: Context, id: Int): List<String> = try {
        NotificationManagerCompat.from(context).activeNotifications
            .filter { it.id == id && it.packageName == context.packageName }
            .mapNotNull { it.tag }
    } catch (e: RuntimeException) {
        emptyList()
    }

    /**
     * The request notifications in the shade, by approval key: also ones a previous Baton process posted (it was
     * restarted) and the "Allowing…" state of an answer from a notification, so a request isn't alerted again.
     */
    fun shadeApprovals(context: Context): Map<String, ShadeApproval> = try {
        NotificationManagerCompat.from(context).activeNotifications
            .filter { it.id == ID_APPROVAL && it.packageName == context.packageName }
            .mapNotNull { sbn ->
                val key = keyFromApprovalTag(sbn.tag) ?: return@mapNotNull null
                val extras = sbn.notification.extras
                key to ShadeApproval.of(
                    postTime = sbn.postTime,
                    firstSeenAt = extras.getLong(EXTRA_FIRST_SEEN, 0L),
                    reAlerted = extras.getBoolean(EXTRA_REALERTED, false),
                )
            }
            .toMap()
    } catch (e: RuntimeException) {
        emptyMap()
    }

    /** When Baton first showed a request (phone clock) and whether its one re-alert happened: kept in the notification. */
    private const val EXTRA_FIRST_SEEN = "com.homycdev.baton.firstSeenAt"
    private const val EXTRA_REALERTED = "com.homycdev.baton.reAlerted"

    // ------------------------------------------------------------------------------- approvals

    /**
     * An approval request. [alert] = heads-up + Knock (channel); otherwise it lands silently.
     * [sending] replaces the actions with an indeterminate "Allowing…" state; [note] is the text the
     * user typed with it ("Deny with note"), shown as their reply. [firstSeenAt] and [reAlerted] travel with the
     * notification, so a restarted Baton keeps the request's alert schedule ([shadeApprovals]).
     */
    fun approval(
        context: Context,
        entry: ApprovalEntry,
        alert: Boolean,
        sending: String? = null,
        note: String? = null,
        firstSeenAt: Long? = null,
        reAlerted: Boolean = false,
    ): Notification {
        val a = entry.approval
        val now = System.currentTimeMillis()
        val open = IntentRoutes.sessionPendingIntent(context, entry.machineId, a.sessionId)
        val b = NotificationCompat.Builder(context, NotificationChannels.APPROVALS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(if (a.risk == Risk.High) COLOR_ERROR else COLOR_WAITING)
            .setContentTitle(NotificationText.approvalTitle(a))
            .setContentText(sending ?: NotificationText.approvalText(a))
            .setSubText(NotificationText.where(entry).ifBlank { null })
            .setContentIntent(open)
            .setDeleteIntent(NotificationActionReceiver.dismissPendingIntent(context, entry.key))
            .setWhen(a.createdAt.takeIf { it in 1..now } ?: now)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicApproval(context, entry))
            .setGroup(GROUP_APPROVALS)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setSortKey("a%015d".format(a.createdAt.coerceAtLeast(0)))
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(false)
        if (!alert || sending != null) b.setSilent(true)
        a.expiresAt?.let { expires -> (expires - now).takeIf { it > 0 }?.let(b::setTimeoutAfter) }
        if (firstSeenAt != null) {
            b.addExtras(Bundle().apply {
                putLong(EXTRA_FIRST_SEEN, firstSeenAt)
                putBoolean(EXTRA_REALERTED, reAlerted)
            })
        }
        if (sending != null) {
            b.setProgress(0, 0, true)
            b.setStyle(NotificationCompat.BigTextStyle().bigText(sending))
            if (note != null) b.setRemoteInputHistory(arrayOf<CharSequence>(note))
        } else {
            b.setStyle(NotificationCompat.BigTextStyle().bigText(approvalBigText(entry)))
            addApprovalActions(context, b, entry, open)
        }
        return b.build()
    }

    /** Minimal "Allowing…" state for a request we no longer have details for. */
    fun approvalSending(context: Context, key: String, title: String, text: String): Notification =
        NotificationCompat.Builder(context, NotificationChannels.APPROVALS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(COLOR_WAITING)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(0, 0, true)
            .setGroup(GROUP_APPROVALS)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setDeleteIntent(NotificationActionReceiver.dismissPendingIntent(context, key))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()

    /**
     * Group summary while two or more requests are shown. Its title and count come from [StatusSummary.needsTitle]
     * over everything pending, the same words and number as the status notification and the tile.
     */
    fun approvalSummary(context: Context, snapshot: StatusSnapshot): Notification {
        val title = StatusSummary.needsTitle(snapshot)
        val publicTitle = StatusSummary.needsPublicTitle(snapshot.needsYou)
        val style = NotificationCompat.InboxStyle().setBigContentTitle(title)
        val lines = snapshot.approvals.map { e ->
            "${e.approval.agent.displayName} · ${e.session?.projectName?.takeIf { it.isNotBlank() } ?: e.machineName}: " +
                NotificationText.approvalText(e.approval)
        } + snapshot.waitingElsewhere.map { w -> "${w.session.agent.displayName} · ${StatusSummary.waitingLine(w)}" }
        lines.take(5).forEach(style::addLine)
        if (lines.size > 5) style.setSummaryText("+${lines.size - 5} more")
        val machines = (snapshot.approvals.map { it.machineName } + snapshot.waitingElsewhere.map { it.machineName })
            .distinct().filter { it.isNotBlank() }
        return NotificationCompat.Builder(context, NotificationChannels.APPROVALS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(COLOR_WAITING)
            .setContentTitle(title)
            .setContentText(machines.joinToString(" · "))
            .setStyle(style)
            .setGroup(GROUP_APPROVALS)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setContentIntent(IntentRoutes.tabPendingIntent(context, IntentRoutes.TAB_HOME))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, NotificationChannels.APPROVALS)
                    .setSmallIcon(R.drawable.ic_stat_baton)
                    .setColor(COLOR_WAITING)
                    .setContentTitle(publicTitle)
                    .setGroup(GROUP_APPROVALS)
                    .build(),
            )
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
    }

    private fun publicApproval(context: Context, entry: ApprovalEntry): Notification =
        NotificationCompat.Builder(context, NotificationChannels.APPROVALS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(COLOR_WAITING)
            .setContentTitle(NotificationText.publicApprovalTitle(entry.approval))
            .setContentText("Unlock to review")
            .setSubText(entry.machineName.ifBlank { null })
            .setGroup(GROUP_APPROVALS)
            .build()

    private fun approvalBigText(entry: ApprovalEntry): CharSequence {
        val a = entry.approval
        val d = NotificationText.approvalDetails(entry)
        val sb = SpannableStringBuilder()
        val code = a.kind == ApprovalKind.Command || a.kind == ApprovalKind.Edit ||
            a.kind == ApprovalKind.Tool || a.kind == ApprovalKind.Permissions
        sb.appendStyled(d.summary, if (code) TypefaceSpan("monospace") else null)
        d.extra.forEach { line -> sb.append('\n').append(line) }
        d.reason?.let { reason ->
            sb.append("\n\n")
            sb.appendStyled(reason, StyleSpan(Typeface.ITALIC))
        }
        d.footer?.let { footer ->
            sb.append("\n\n")
            sb.appendStyled(footer, if (a.risk == Risk.High) StyleSpan(Typeface.BOLD) else null)
        }
        return sb
    }

    private fun SpannableStringBuilder.appendStyled(text: String, span: Any?) {
        if (span == null) append(text) else append(text, span, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun addApprovalActions(
        context: Context,
        b: NotificationCompat.Builder,
        entry: ApprovalEntry,
        open: PendingIntent,
    ) {
        val a = entry.approval
        val canDeny = Decision.DENY in a.decisions
        val canAllow = Decision.ALLOW in a.decisions
        when (a.kind) {
            ApprovalKind.Question -> {
                val q = a.questions?.singleOrNull()
                if (canAllow && canRequireUnlock && q != null && !q.multiSelect && q.options.size in 1..3) {
                    q.options.forEachIndexed { i, option ->
                        b.addAction(
                            respondAction(
                                context, entry, Decision.ALLOW, option.label.take(40),
                                answers = mapOf(q.id to option.label), index = i,
                                icon = R.drawable.system_ic_answer, auth = true,
                            ),
                        )
                    }
                } else {
                    b.addAction(openAction(R.drawable.system_ic_answer, "Answer", open))
                }
            }
            ApprovalKind.Plan -> {
                if (canDeny) b.addAction(respondAction(context, entry, Decision.DENY, "Keep planning", icon = R.drawable.system_ic_close))
                if (canDeny) denyNoteAction(context, entry)?.let(b::addAction)
                if (canAllow) b.addAction(allowAction(context, entry, "Approve", open))
            }
            else -> {
                if (canDeny) b.addAction(respondAction(context, entry, Decision.DENY, "Deny", icon = R.drawable.system_ic_close))
                if (canDeny) denyNoteAction(context, entry)?.let(b::addAction)
                if (canAllow) b.addAction(allowAction(context, entry, "Allow", open))
            }
        }
    }

    /**
     * "Deny with note" ("Give feedback" on a plan): an inline text reply that denies and tells the agent why, or what
     * to do instead. Unlike a plain Deny it asks for the phone to be unlocked, like Reply: the note is an instruction
     * the agent acts on. Android before 12 can't require that, so the action isn't offered there (open the session).
     */
    private fun denyNoteAction(context: Context, entry: ApprovalEntry): NotificationCompat.Action? {
        if (!canRequireUnlock) return null
        val note = NotificationText.denyNote(entry.approval.kind, entry.approval.agent) ?: return null
        val input = RemoteInput.Builder(NotificationActionReceiver.KEY_DENY_NOTE)
            .setLabel(note.hint)
            .build()
        return NotificationCompat.Action.Builder(
            R.drawable.system_ic_reply,
            note.label,
            NotificationActionReceiver.denyNotePendingIntent(context, entry),
        )
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setShowsUserInterface(false)
            .setAuthenticationRequired(true)
            .build()
    }

    /** Android can make a notification action wait for the device to be unlocked from Android 12 on. */
    private val canRequireUnlock: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /**
     * Allowing from a notification always asks for the phone to be unlocked first (fingerprint, face or PIN; at once
     * when it is already unlocked), whatever the risk: anyone can pick up a locked phone. Denying never does.
     * Before Android 12 an action can't require that, so the button opens the session instead, where the in-app
     * confirmation applies.
     */
    private fun allowAction(context: Context, entry: ApprovalEntry, label: String, open: PendingIntent): NotificationCompat.Action =
        if (!canRequireUnlock) {
            openAction(R.drawable.system_ic_review, "Review", open)
        } else {
            respondAction(context, entry, Decision.ALLOW, label, icon = R.drawable.system_ic_check, auth = true)
        }

    private fun respondAction(
        context: Context,
        entry: ApprovalEntry,
        decision: String,
        label: String,
        answers: Map<String, String>? = null,
        index: Int = 0,
        icon: Int,
        auth: Boolean = false,
    ): NotificationCompat.Action =
        NotificationCompat.Action.Builder(
            icon,
            label,
            NotificationActionReceiver.respondPendingIntent(context, entry, decision, answers, index),
        )
            .setAuthenticationRequired(auth)
            .setShowsUserInterface(false)
            .build()

    private fun openAction(icon: Int, label: String, open: PendingIntent): NotificationCompat.Action =
        NotificationCompat.Action.Builder(icon, label, open).setShowsUserInterface(true).build()

    // ------------------------------------------------------------------------------- notices

    /**
     * Finished / failed / needs-input notice. [replyAgent] (managed sessions that accept messages)
     * adds an inline Reply with quick-reply chips; it requires the device to be unlocked.
     */
    fun notice(
        context: Context,
        machineId: String,
        machineName: String,
        notice: Notice,
        channel: String,
        silent: Boolean,
        replyAgent: Agent?,
        replyHistory: CharSequence? = null,
        status: String? = null,
    ): Notification {
        val sessionId = notice.sessionId
        // A notice about the computer itself opens that computer's screen.
        val content = if (sessionId != null) {
            IntentRoutes.sessionPendingIntent(context, machineId, sessionId)
        } else {
            IntentRoutes.machinePendingIntent(context, machineId)
        }
        val color = when (notice.kind) {
            NoticeKind.Error -> COLOR_ERROR
            NoticeKind.NeedsInput -> COLOR_WAITING
            else -> COLOR_DONE
        }
        val title = NotificationText.noticeTitle(notice)
        val text = status ?: NotificationText.noticeText(notice)
        val big = notice.body?.trim()?.takeIf { it.isNotEmpty() }?.let { NotificationText.markdownExcerpt(it, 900) } ?: text
        val b = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(color)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(machineName.ifBlank { null })
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (status != null) "$status\n\n$big" else big))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setWhen(notice.ts.takeIf { it > 0 } ?: System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(
                when (notice.kind) {
                    NoticeKind.Error -> NotificationCompat.CATEGORY_ERROR
                    NoticeKind.NeedsInput -> NotificationCompat.CATEGORY_REMINDER
                    else -> NotificationCompat.CATEGORY_STATUS
                },
            )
            .setGroup(GROUP_NOTICES)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_stat_baton)
                    .setColor(color)
                    .setContentTitle(
                        when (notice.kind) {
                            NoticeKind.Error -> "A turn failed"
                            NoticeKind.NeedsInput -> "An agent needs your input"
                            else -> "An agent finished"
                        },
                    )
                    .setSubText(machineName.ifBlank { null })
                    .setGroup(GROUP_NOTICES)
                    .build(),
            )
        if (silent || replyHistory != null || status != null) b.setSilent(true).setOnlyAlertOnce(true)
        if (replyHistory != null) b.setRemoteInputHistory(arrayOf(replyHistory))
        if (replyAgent != null && sessionId != null) {
            b.addAction(replyAction(context, machineId, sessionId, notice, replyAgent))
        } else if (notice.kind == NoticeKind.NeedsInput) {
            b.addAction(openAction(R.drawable.system_ic_review, "Open", content))
        }
        return b.build()
    }

    private fun replyAction(
        context: Context,
        machineId: String,
        sessionId: String,
        notice: Notice,
        agent: Agent,
    ): NotificationCompat.Action {
        val choices: Array<CharSequence> = if (notice.kind == NoticeKind.Error) {
            arrayOf("Try again", "What went wrong?")
        } else {
            arrayOf("Continue", "Run the tests", "Commit this")
        }
        val input = RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY)
            .setLabel("Message ${agent.displayName}")
            .setChoices(choices)
            .build()
        return NotificationCompat.Action.Builder(
            R.drawable.system_ic_reply,
            "Reply",
            NotificationActionReceiver.replyPendingIntent(context, machineId, sessionId, notice),
        )
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAuthenticationRequired(true)
            .build()
    }

    // ------------------------------------------------------------------------------- fan-outs

    /**
     * Every run of a fan-out finished: "3 runs finished · pick the best", with the task and how the runs ended. On the
     * completions channel (Chime) unless [silent]; opens the fan-out to compare the runs and keep one.
     */
    fun fanOutFinished(context: Context, fanOut: FinishedFanOut, silent: Boolean): Notification {
        val title = NotificationText.fanOutFinishedTitle(fanOut.runs.size)
        val task = fanOut.label?.trim()?.takeIf { it.isNotEmpty() } ?: "Your fan-out"
        val outcome = NotificationText.fanOutOutcome(fanOut.done, fanOut.failed, fanOut.stopped)
        val computers = fanOut.runs.map { it.machineName }.filter { it.isNotBlank() }.distinct().joinToString(" · ")
        val b = NotificationCompat.Builder(context, NotificationChannels.COMPLETIONS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(if (fanOut.done == 0 && fanOut.failed > 0) COLOR_ERROR else COLOR_DONE)
            .setContentTitle(title)
            .setContentText(task)
            .setSubText(computers.ifBlank { null })
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (outcome.isEmpty()) task else "$task\n$outcome"))
            .setContentIntent(IntentRoutes.fanOutPendingIntent(context, fanOut.groupId))
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setGroup(GROUP_NOTICES)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, NotificationChannels.COMPLETIONS)
                    .setSmallIcon(R.drawable.ic_stat_baton)
                    .setColor(COLOR_DONE)
                    .setContentTitle("A fan-out finished")
                    .setSubText(computers.ifBlank { null })
                    .setGroup(GROUP_NOTICES)
                    .build(),
            )
            .setOnlyAlertOnce(true)
        if (silent) b.setSilent(true)
        return b.build()
    }

    /** "Couldn't send your answer" — short-lived, on the errors channel. */
    fun sendFailed(
        context: Context,
        machineId: String,
        sessionId: String?,
        title: String,
        message: String,
    ): Notification {
        val content = if (sessionId != null) {
            IntentRoutes.sessionPendingIntent(context, machineId, sessionId)
        } else {
            IntentRoutes.machinePendingIntent(context, machineId)
        }
        return NotificationCompat.Builder(context, NotificationChannels.ERRORS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(COLOR_ERROR)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setTimeoutAfter(SEND_ERROR_TIMEOUT_MS)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setGroup(GROUP_NOTICES)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** A computer dropped off (or stopped trusting this phone) while it had work in progress. Opens that computer. */
    fun linkProblem(context: Context, machineId: String, title: String, text: String): Notification =
        NotificationCompat.Builder(context, NotificationChannels.ERRORS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(COLOR_ERROR)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(IntentRoutes.machinePendingIntent(context, machineId))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setGroup(GROUP_NOTICES)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .build()

    // ------------------------------------------------------------------------------- status

    /**
     * The foreground-service notification. With [promote] (API 36+, Live Updates on, agents working, not unpinned)
     * it requests promotion: status-bar chip text, ProgressStyle for a single plan, and an Unpin action. Requests
     * waiting for the user never make it a Live Update (they have their own notifications).
     */
    fun status(context: Context, p: StatusPresentation, promote: Boolean, demo: Boolean): Notification {
        val content = p.focus?.let { IntentRoutes.sessionPendingIntent(context, it.machineId, it.sessionId) }
            ?: IntentRoutes.tabPendingIntent(context, IntentRoutes.TAB_HOME)
        val color = if (!p.active && p.needsYou > 0) COLOR_WAITING else COLOR_IRIS
        val b = NotificationCompat.Builder(context, NotificationChannels.STATUS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(color)
            .setContentTitle(p.title)
            .setContentText(p.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(content)
            .setDeleteIntent(NotificationActionReceiver.statusDismissedPendingIntent(context))
            .setCategory(if (p.active) NotificationCompat.CATEGORY_PROGRESS else NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, NotificationChannels.STATUS)
                    .setSmallIcon(R.drawable.ic_stat_baton)
                    .setColor(color)
                    .setContentTitle(p.publicTitle)
                    .setOngoing(true)
                    .build(),
            )
            .setForegroundServiceBehavior(
                if (p.active) NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE else NotificationCompat.FOREGROUND_SERVICE_DEFAULT,
            )
        if (promote) {
            b.addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.system_ic_unpin_misc,
                    "Unpin",
                    NotificationActionReceiver.unpinPendingIntent(context),
                ).build(),
            )
        }
        b.addAction(
            NotificationCompat.Action.Builder(
                R.drawable.system_ic_pause,
                "Pause alerts",
                NotificationActionReceiver.pausePendingIntent(context),
            ).build(),
        )
        if (demo) b.setSubText("Demo")
        p.chronometerBase?.let { base -> b.setWhen(base).setShowWhen(true).setUsesChronometer(true) }
        val progress = p.progress
        when {
            progress != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA ->
                b.setStyle(progressStyle(context, progress))
            progress != null -> {
                b.setProgress(progress.total * ProgressInfo.STEP, progress.position, false)
                p.text?.let { b.setStyle(NotificationCompat.BigTextStyle().bigText(it)) }
            }
            p.text != null -> b.setStyle(NotificationCompat.BigTextStyle().bigText(p.text))
        }
        if (promote) {
            b.setRequestPromotedOngoing(true)
            p.chip?.let(b::setShortCriticalText)
        }
        return b.build()
    }

    /**
     * After "Pause alerts": says that nothing arrives in the background now and until when, with a Resume button.
     * Quiet, on the status channel; opening Baton resumes too and removes it.
     */
    fun paused(context: Context): Notification {
        val text = "Baton isn't connected to your computers in the background, so requests and finished turns " +
            "won't reach you. It resumes when you open Baton."
        return NotificationCompat.Builder(context, NotificationChannels.STATUS)
            .setSmallIcon(R.drawable.ic_stat_baton)
            .setColor(COLOR_IRIS)
            .setContentTitle("Alerts are paused")
            .setContentText("Until you open Baton")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(IntentRoutes.tabPendingIntent(context, IntentRoutes.TAB_HOME))
            .setAutoCancel(true)
            .setShowWhen(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                NotificationCompat.Action.Builder(
                    R.drawable.system_ic_resume_misc,
                    "Resume",
                    NotificationActionReceiver.resumePendingIntent(context),
                ).build(),
            )
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .build()
    }

    private fun progressStyle(context: Context, p: ProgressInfo): NotificationCompat.ProgressStyle {
        val step = ProgressInfo.STEP
        val segments = if (p.total in 1..MAX_SEGMENTS) {
            List(p.total) { NotificationCompat.ProgressStyle.Segment(step).setColor(COLOR_IRIS) }
        } else {
            listOf(NotificationCompat.ProgressStyle.Segment(p.total.coerceAtLeast(1) * step).setColor(COLOR_IRIS))
        }
        val style = NotificationCompat.ProgressStyle()
            .setStyledByProgress(true)
            .setProgressSegments(segments)
            .setProgress(p.position)
            .setProgressTrackerIcon(IconCompat.createWithResource(context, R.drawable.ic_stat_baton))
        if (p.waiting) {
            style.addProgressPoint(NotificationCompat.ProgressStyle.Point(p.position).setColor(COLOR_WAITING))
        }
        return style
    }

    private const val MAX_SEGMENTS = 12
}
