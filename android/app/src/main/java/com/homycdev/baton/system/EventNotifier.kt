package com.homycdev.baton.system

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.homycdev.baton.AppContainer
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.BatonRepository
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Turns repository events into notifications (docs/DESIGN.md §9, ux-landscape §2.8 / §4.8).
 *
 * Approvals mirror the pending list: one notification per request (alerting once, silent when the
 * app is on screen, skipped while that session is open), cancelled the moment it is answered
 * anywhere, grouped when several (the group summary counts everything pending, like the status
 * notification and the tile), and re-alerted once after ~10 minutes. Finished / failed turns go to
 * their channels unless the user is watching the session or the app is in front.
 *
 * Every answered request is also written to [DecisionLog] for the Inbox.
 *
 * Confined to the main thread (all entry points run on [scope], which is Main.immediate).
 */
internal class EventNotifier(
    private val context: Context,
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val repositories: Flow<BatonRepository>,
) {
    private class Tracked(var entry: ApprovalEntry, val firstSeenAt: Long) {
        /** Seen in the repository's pending list (so leaving it means it was resolved). */
        var listed = false
        var posted = false
        var alerted = false
        var reAlerted = false
        /** The user saw it in the app (it arrived while Baton was in front). */
        var seenInApp = false
        /** The user swiped the notification away: don't repost it silently. */
        var dismissed = false
    }

    private val tracked = LinkedHashMap<String, Tracked>()

    /**
     * Requests that just left the pending list, kept briefly: the list often updates before the
     * `approval.resolved` event that says how the request ended, and the Inbox wants its details.
     */
    private val recentlyGone = LinkedHashMap<String, Pair<ApprovalEntry, Long>>()
    private var pending: List<ApprovalEntry> = emptyList()
    private var pendingKeys: Set<String> = emptySet()
    /** The repository [pending] came from. */
    private var source: BatonRepository? = null
    private var sessions: List<SessionEntry> = emptyList()
    private var machines: List<MachineState> = emptyList()
    private var summaryKeys: List<String> = emptyList()
    private var summaryTitle: String? = null
    private val linkJobs = HashMap<String, Job>()

    private val settings: AppSettings get() = container.settings.settings.value
    private val visible: Boolean get() = ForegroundState.appVisible.value

    fun start() {
        scope.launch { repositories.flatMapLatest { it.events }.collect(::onEvent) }
        scope.launch {
            repositories.flatMapLatest { repo -> repo.approvals.map { repo to it } }.collect { (repo, list) ->
                source = repo
                pending = list
                pendingKeys = list.mapTo(HashSet()) { it.key }
                reconcile()
            }
        }
        scope.launch {
            repositories.flatMapLatest { it.sessions }.collect {
                sessions = it
                // Sessions waiting in a terminal count in the summary too.
                if (summaryKeys.isNotEmpty()) updateSummary()
            }
        }
        // Each repository (demo or real) has its own history.
        scope.launch {
            repositories.collect {
                recentlyGone.clear()
                DecisionLog.clear()
            }
        }
        scope.launch { repositories.flatMapLatest { it.machines }.collect { machines = it } }
        scope.launch { ForegroundState.appVisible.drop(1).collect { reconcile() } }
        scope.launch { ForegroundState.watching.collect(::onWatching) }
        scope.launch {
            container.settings.settings.map { it.notifyApprovals }.distinctUntilChanged().drop(1).collect { reconcile() }
        }
        scope.launch {
            while (true) {
                delay(REALERT_CHECK_MS)
                reAlertDue()
            }
        }
        scope.launch { sweepStale() }
    }

    // ------------------------------------------------------------------------------- API

    /** Last known details of a request (for the "Allowing…" state after a cold start). */
    fun known(key: String): ApprovalEntry? = tracked[key]?.entry

    /** Reposts a still-pending request silently (after a failed answer). */
    fun restore(key: String): Boolean {
        val t = tracked[key] ?: return false
        if (!t.listed || !settings.notifyApprovals) return false
        post(t, alert = false)
        updateSummary()
        return t.posted
    }

    /** Answered from a notification. */
    fun onAnswered(key: String) = forget(key)

    /** The user swiped the request's notification away. */
    fun onDismissed(key: String) {
        val t = tracked[key] ?: return
        t.dismissed = true
        t.posted = false
        updateSummary()
    }

    // ------------------------------------------------------------------------------- events

    private fun onEvent(event: RepoEvent) {
        when (event) {
            is RepoEvent.ApprovalRequested -> onApprovalRequested(event.entry)
            is RepoEvent.ApprovalResolved -> onApprovalResolved(event)
            is RepoEvent.NoticeReceived -> onNotice(event)
            is RepoEvent.LinkChanged -> onLinkChanged(event)
            is RepoEvent.StreamingTick, is RepoEvent.SessionStatusChanged -> Unit
        }
    }

    private fun onApprovalResolved(event: RepoEvent.ApprovalResolved) {
        val key = "${event.machineId}/${event.approvalId}"
        val now = System.currentTimeMillis()
        recentlyGone.entries.removeAll { now - it.value.second > GONE_TTL_MS }
        val entry = tracked[key]?.entry ?: recentlyGone.remove(key)?.first
        if (entry != null) DecisionLog.record(entry, event.decision, event.resolvedBy, now)
        forget(key)
    }

    private fun onApprovalRequested(entry: ApprovalEntry) {
        val t = tracked.getOrPut(entry.key) { Tracked(entry, System.currentTimeMillis()) }
        t.entry = entry
        if (t.posted) return // the pending-list reconcile already showed it
        if (ForegroundState.isWatching(entry.machineId, entry.approval.sessionId)) {
            t.seenInApp = true // docked in the open session already
            return
        }
        if (!settings.notifyApprovals) return
        // In front: land silently (the app already played Knock); in the background: alert.
        val inFront = visible
        post(t, alert = !inFront)
        if (inFront) t.seenInApp = true
        updateSummary()
    }

    /** Mirrors the pending list: drops answered requests, shows ones we haven't shown yet. */
    private fun reconcile() {
        tracked.filter { (key, t) -> t.listed && key !in pendingKeys && leftForGood(t) }.keys.toList().forEach(::forget)
        val now = System.currentTimeMillis()
        for (e in pending) {
            val t = tracked.getOrPut(e.key) { Tracked(e, now).also { it.seenInApp = visible } }
            t.entry = e
            t.listed = true
        }
        val allowed = settings.notifyApprovals && BatonNotifications.canPost(context)
        if (!allowed) {
            tracked.forEach { (key, t) ->
                if (t.posted) {
                    BatonNotifications.cancel(context, BatonNotifications.approvalTag(key), BatonNotifications.ID_APPROVAL)
                    t.posted = false
                }
            }
        } else if (!visible) {
            tracked.values.filter { it.entry.key in pendingKeys && !it.posted && !it.dismissed }.forEach { t ->
                // Arrived while disconnected or unseen → alert; seen in the app → just keep it in the shade.
                post(t, alert = !(t.seenInApp || t.alerted))
            }
        }
        updateSummary()
    }

    /**
     * A request leaves the pending list when it is answered, but also while its computer is
     * unreachable (the list only covers online computers). Keep the notification through a
     * connection blip, so it neither vanishes nor buzzes again on reconnect; the repository reports
     * requests that were settled meanwhile with ApprovalResolved once it reconnects.
     */
    private fun leftForGood(t: Tracked): Boolean {
        val machine = source?.machines?.value?.firstOrNull { it.id == t.entry.machineId } ?: return true
        return machine.online
    }

    private fun post(t: Tracked, alert: Boolean) {
        val notification = BatonNotifications.approval(context, t.entry, alert)
        if (BatonNotifications.post(context, BatonNotifications.approvalTag(t.entry.key), BatonNotifications.ID_APPROVAL, notification)) {
            t.posted = true
            t.dismissed = false
            if (alert) t.alerted = true
        }
    }

    private fun forget(key: String) {
        tracked.remove(key)?.let { t ->
            recentlyGone[key] = t.entry to System.currentTimeMillis()
            while (recentlyGone.size > GONE_LIMIT) recentlyGone.remove(recentlyGone.keys.first())
        }
        // Always cancel: the notification may come from before a process restart.
        BatonNotifications.cancel(context, BatonNotifications.approvalTag(key), BatonNotifications.ID_APPROVAL)
        BatonNotifications.cancel(context, BatonNotifications.errorTag(key), BatonNotifications.ID_ERROR)
        updateSummary()
    }

    private fun updateSummary() {
        val shown = tracked.values.filter { it.posted }.map { it.entry }
        val keys = shown.map { it.key }
        when {
            shown.isEmpty() -> {
                if (summaryKeys.isNotEmpty()) {
                    BatonNotifications.cancel(context, null, BatonNotifications.ID_APPROVAL_SUMMARY)
                    summaryKeys = emptyList()
                    summaryTitle = null
                }
            }
            // Keep the summary while one child remains: cancelling a summary cancels its children.
            shown.size >= 2 || summaryKeys.isNotEmpty() -> {
                // One count for the whole shade: everything pending, worded like the status notification.
                val live = StatusSummary.snapshot(machines, sessions, pending)
                // Through a connection blip the shown requests stay, though their computer isn't in the list.
                val snapshot = if (live.approvals.size >= shown.size) live
                else live.copy(approvals = shown.sortedBy { it.approval.createdAt })
                val title = StatusSummary.needsTitle(snapshot)
                if (keys == summaryKeys && title == summaryTitle) return
                if (BatonNotifications.post(context, null, BatonNotifications.ID_APPROVAL_SUMMARY, BatonNotifications.approvalSummary(context, snapshot))) {
                    summaryKeys = keys
                    summaryTitle = title
                }
            }
        }
    }

    private fun reAlertDue() {
        if (visible || !settings.notifyApprovals) return
        val now = System.currentTimeMillis()
        var changed = false
        for (t in tracked.values) {
            // Only requests that can be answered right now (their computer is connected).
            if (t.reAlerted || t.entry.key !in pendingKeys || now - t.firstSeenAt < REALERT_AFTER_MS) continue
            t.reAlerted = true
            post(t, alert = true)
            changed = true
        }
        if (changed) updateSummary()
    }

    private fun onWatching(watched: Pair<String, String>?) {
        val (machineId, sessionId) = watched ?: return
        tracked.forEach { (key, t) ->
            if (t.entry.machineId == machineId && t.entry.approval.sessionId == sessionId) {
                t.seenInApp = true
                if (t.posted) {
                    BatonNotifications.cancel(context, BatonNotifications.approvalTag(key), BatonNotifications.ID_APPROVAL)
                    t.posted = false
                }
            }
        }
        BatonNotifications.cancel(context, BatonNotifications.noticeTag(machineId, sessionId), BatonNotifications.ID_NOTICE)
        updateSummary()
    }

    // ------------------------------------------------------------------------------- notices

    private fun onNotice(event: RepoEvent.NoticeReceived) {
        val notice = event.notice
        val sessionId = notice.sessionId
        if (sessionId != null && ForegroundState.isWatching(event.machineId, sessionId)) return
        // In front, the app's own haptics (Chime / Alarm) and the Inbox cover it.
        if (visible || !BatonNotifications.canPost(context)) return
        val session = sessionId?.let { id -> sessions.firstOrNull { it.machineId == event.machineId && it.session.id == id }?.session }
        val replyAgent = session?.takeIf { it.control == Control.Managed && it.capabilities.send }?.agent
        val tag = BatonNotifications.noticeTag(event.machineId, sessionId ?: notice.id)
        val notification = when (notice.kind) {
            NoticeKind.TurnComplete -> {
                if (!settings.notifyCompletions) return
                // At that computer right now? Keep it in the shade without buzzing (ux-landscape §2.10).
                BatonNotifications.notice(
                    context, event.machineId, event.machineName, notice, NotificationChannels.COMPLETIONS,
                    silent = presentAt(event.machineId), replyAgent = replyAgent,
                )
            }
            NoticeKind.Error -> {
                if (!settings.notifyErrors) return
                BatonNotifications.notice(
                    context, event.machineId, event.machineName, notice, NotificationChannels.ERRORS,
                    silent = false, replyAgent = replyAgent,
                )
            }
            NoticeKind.NeedsInput -> {
                if (!settings.notifyApprovals) return
                // A phone-answerable request for this session is already its own notification.
                if (pending.any { it.machineId == event.machineId && it.approval.sessionId == sessionId }) return
                BatonNotifications.notice(
                    context, event.machineId, event.machineName, notice, NotificationChannels.APPROVALS,
                    silent = false, replyAgent = null,
                )
            }
            NoticeKind.SessionStarted, NoticeKind.SessionEnded, NoticeKind.Info -> return
        }
        BatonNotifications.post(context, tag, BatonNotifications.ID_NOTICE, notification)
    }

    private fun presentAt(machineId: String): Boolean {
        val m = machines.firstOrNull { it.id == machineId } ?: return false
        if (!m.online || m.settings?.awayMode == AwayMode.On) return false
        return m.info?.away == false
    }

    // ------------------------------------------------------------------------------- links

    private fun onLinkChanged(event: RepoEvent.LinkChanged) {
        val id = event.machineId
        when {
            event.to == LinkState.Online -> {
                linkJobs.remove(id)?.cancel()
                BatonNotifications.cancel(context, BatonNotifications.linkTag(id), BatonNotifications.ID_LINK)
            }
            event.to == LinkState.Unauthorized -> {
                linkJobs.remove(id)?.cancel()
                if (visible || !settings.notifyErrors) return
                BatonNotifications.post(
                    context, BatonNotifications.linkTag(id), BatonNotifications.ID_LINK,
                    BatonNotifications.linkProblem(
                        context,
                        machineId = id,
                        title = "${event.machineName} no longer accepts this phone",
                        text = "Pair again to reconnect.",
                    ),
                )
            }
            event.from == LinkState.Online && (event.to == LinkState.Offline || event.to == LinkState.Error) -> {
                val inProgress = sessions.count {
                    it.machineId == id && (it.session.status == SessionStatus.Running || it.session.status == SessionStatus.Waiting)
                }
                if (inProgress == 0) return
                linkJobs.remove(id)?.cancel()
                linkJobs[id] = scope.launch {
                    delay(LINK_GRACE_MS)
                    linkJobs.remove(id)
                    val stillDown = machines.firstOrNull { it.id == id }?.online != true
                    // Only meaningful while Baton deliberately keeps links up in the background, and
                    // only if it's the computer that vanished rather than this phone's network.
                    if (!stillDown || visible || !settings.notifyErrors) return@launch
                    if (!SystemIntegration.repositoryActive || !ConnectionService.running.value || !phoneOnline()) return@launch
                    BatonNotifications.post(
                        context, BatonNotifications.linkTag(id), BatonNotifications.ID_LINK,
                        BatonNotifications.linkProblem(
                            context,
                            machineId = id,
                            title = "${event.machineName} went offline",
                            text = "${if (inProgress == 1) "A session was" else "$inProgress sessions were"} in progress there. Baton keeps trying to reconnect.",
                        ),
                    )
                }
            }
        }
    }

    private fun phoneOnline(): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (e: SecurityException) {
        true
    }

    // ------------------------------------------------------------------------------- cleanup

    /**
     * Notifications outlive the process. Once a computer is connected and its pending list has
     * loaded, cancel request notifications from a previous run that are no longer pending.
     */
    private suspend fun sweepStale() {
        repositories.flatMapLatest { it.machines }.first { list -> list.any { it.online } }
        delay(STALE_SWEEP_DELAY_MS)
        val onlineIds = machines.filter { it.online }.map { it.id }.toSet()
        BatonNotifications.activeTags(context, BatonNotifications.ID_APPROVAL).forEach { tag ->
            val key = BatonNotifications.keyFromApprovalTag(tag) ?: return@forEach
            if (key.substringBefore('/') in onlineIds && key !in pendingKeys && key !in tracked) {
                BatonNotifications.cancel(context, tag, BatonNotifications.ID_APPROVAL)
            }
        }
        if (tracked.values.none { it.posted } && summaryKeys.isEmpty()) {
            BatonNotifications.cancel(context, null, BatonNotifications.ID_APPROVAL_SUMMARY)
        }
    }

    private companion object {
        const val REALERT_AFTER_MS = 10 * 60_000L
        const val REALERT_CHECK_MS = 30_000L
        const val LINK_GRACE_MS = 60_000L
        const val STALE_SWEEP_DELAY_MS = 4_000L
        const val GONE_TTL_MS = 2 * 60_000L
        const val GONE_LIMIT = 50
    }
}
