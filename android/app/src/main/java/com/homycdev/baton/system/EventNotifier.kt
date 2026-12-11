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
import com.homycdev.baton.data.store.PersistedHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns repository events into notifications (docs/DESIGN.md §9, ux-landscape §2.8 / §4.8).
 *
 * Approvals mirror the pending list: one notification per request (alerting once, silent when the
 * app is on screen, skipped while that session is open), cancelled the moment it is answered
 * anywhere, grouped when several (the group summary counts everything pending, like the status
 * notification and the tile), and re-alerted once after ~10 minutes. Finished / failed turns go to
 * their channels unless the user is watching the session or the app is in front.
 *
 * Fan-outs: when every run of a group has finished, one "N runs finished · pick the best" notification
 * (completions channel, opens the fan-out) stands for the runs' own notices; once per group
 * ([FanOutFinishWatch], stored in [fanOutHistory]), never while that fan-out is on screen or after a
 * run was kept ([fanOutDecided]: group ids with a choice; null until known), silent while Baton is
 * in front.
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
    private val fanOutDecided: StateFlow<Set<String>?> = MutableStateFlow(null),
    private val fanOutHistory: PersistedHistory<NotifiedFanOut>? = null,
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

    /** Requests being answered from their notification right now ("Allowing…"): never reposted or re-alerted meanwhile. */
    private val answering = HashSet<String>()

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
    private val fanOutWatch = FanOutFinishWatch()

    /** The fan-outs already handled were read from disk (before that, nothing is announced). */
    private var fanOutsReady = false

    /** Computer names last seen, to follow renames in the decision log. */
    private var machineNames: Map<String, String> = emptyMap()

    /** Computers that revoked this phone in this run (what Baton kept from them was deleted). */
    private val revoked = HashSet<String>()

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
                checkFanOuts()
            }
        }
        // The demo has a history of its own, which is never stored; the real computers' history comes back after it.
        scope.launch {
            container.settings.settings.map { it.demoMode }.distinctUntilChanged().collect { demo ->
                recentlyGone.clear()
                DecisionLog.setDemo(demo)
            }
        }
        scope.launch {
            repositories.flatMapLatest { it.machines }.collect {
                machines = it
                followRenames(it)
            }
        }
        scope.launch { ForegroundState.appVisible.drop(1).collect { reconcile() } }
        scope.launch { ForegroundState.watching.collect(::onWatching) }
        scope.launch { ForegroundState.watchingFanOut.collect(::onWatchingFanOut) }
        scope.launch { fanOutDecided.filterNotNull().collect(::onFanOutsDecided) }
        scope.launch { restoreFanOuts() }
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

    /**
     * An answer from the request's notification is on its way (its notification says "Allowing…"): keep it as it is
     * until [onAnswered] or [restore].
     */
    fun beginAnswer(key: String) {
        answering += key
    }

    /** Reposts a still-pending request silently (after a failed answer). */
    fun restore(key: String): Boolean {
        answering -= key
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
            is RepoEvent.MachineForgotten -> onMachineForgotten(event.machineId)
            // Revoked on the computer: its answered requests go with its chats and notices.
            is RepoEvent.MachineDataDeleted -> {
                DecisionLog.forgetMachine(event.machineId)
                revoked += event.machineId
            }
            is RepoEvent.StreamingTick, is RepoEvent.SessionStatusChanged -> Unit
        }
    }

    private fun onMachineForgotten(machineId: String) {
        DecisionLog.forgetMachine(machineId)
        linkJobs.remove(machineId)?.cancel()
        BatonNotifications.cancel(context, BatonNotifications.linkTag(machineId), BatonNotifications.ID_LINK)
    }

    /** Renamed computers (also while Baton wasn't running): the decision log names them by their current name. */
    private fun followRenames(list: List<MachineState>) {
        val names = list.associate { it.id to it.displayName }
        for ((id, name) in names) {
            if (machineNames[id] != name) DecisionLog.renameMachine(id, name)
        }
        machineNames = names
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
        val t = tracked.getOrPut(entry.key) { track(entry, System.currentTimeMillis(), BatonNotifications.shadeApprovals(context)) }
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
        var shade: Map<String, ShadeApproval>? = null
        for (e in pending) {
            val t = tracked.getOrPut(e.key) {
                val inShade = shade ?: BatonNotifications.shadeApprovals(context).also { shade = it }
                track(e, now, inShade).also { if (!it.posted) it.seenInApp = visible }
            }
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
            tracked.values.filter { it.entry.key in pendingKeys && !it.posted && !it.dismissed && it.entry.key !in answering }.forEach { t ->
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

    /**
     * A request this process sees for the first time. Its notification may be in the shade already: posted before
     * Baton was restarted, or the "Allowing…" of an answer from the notification that started this process. Then it
     * was shown and alerted: adopt it (and its re-alert schedule) instead of posting it again with sound and Knock.
     */
    private fun track(entry: ApprovalEntry, now: Long, shade: Map<String, ShadeApproval>): Tracked {
        val first = firstSight(shade[entry.key], now)
        return Tracked(entry, first.firstSeenAt).apply {
            posted = first.posted
            alerted = first.alerted
            reAlerted = first.reAlerted
        }
    }

    private fun post(t: Tracked, alert: Boolean) {
        val notification = BatonNotifications.approval(context, t.entry, alert, firstSeenAt = t.firstSeenAt, reAlerted = t.reAlerted)
        if (BatonNotifications.post(context, BatonNotifications.approvalTag(t.entry.key), BatonNotifications.ID_APPROVAL, notification)) {
            t.posted = true
            t.dismissed = false
            if (alert) t.alerted = true
        }
    }

    private fun forget(key: String) {
        answering -= key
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
            if (t.reAlerted || t.entry.key !in pendingKeys || t.entry.key in answering || now - t.firstSeenAt < REALERT_AFTER_MS) continue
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
        val groupId = session?.group?.id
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
        if (groupId != null && (notice.kind == NoticeKind.TurnComplete || notice.kind == NoticeKind.Error)) {
            // A fan-out run: when it was the last one working, its group's "pick the best" notification stands for it
            // (one buzz, not two). The session list may report the finish a moment after the notice, so wait briefly.
            scope.launch {
                delay(RUN_NOTICE_HOLD_MS)
                if (fanOutWatch.postedRecently(groupId, System.currentTimeMillis())) return@launch
                if (visible || ForegroundState.isWatching(event.machineId, sessionId)) return@launch
                BatonNotifications.post(context, tag, BatonNotifications.ID_NOTICE, notification)
            }
            return
        }
        BatonNotifications.post(context, tag, BatonNotifications.ID_NOTICE, notification)
    }

    // ------------------------------------------------------------------------------- fan-outs

    private suspend fun restoreFanOuts() {
        val stored = try {
            withContext(Dispatchers.IO) { fanOutHistory?.load().orEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Couldn't read the fan-outs already announced", e)
            emptyList()
        }
        fanOutWatch.restore(stored)
        fanOutsReady = true
        checkFanOuts()
    }

    private fun checkFanOuts() {
        if (!fanOutsReady) return
        val finished = fanOutWatch.update(sessions)
        if (finished.isEmpty()) return
        val now = System.currentTimeMillis()
        finished.forEach { onFanOutFinished(it, now) }
        fanOutHistory?.save(fanOutWatch.records(now))
    }

    private fun onFanOutFinished(fanOut: FinishedFanOut, now: Long) {
        val id = fanOut.groupId
        val wanted = !ForegroundState.isWatchingFanOut(id) && // the runs are on screen already
            fanOutDecided.value?.contains(id) != true && // a run was kept (or the fan-out dismissed) already
            settings.notifyCompletions && BatonNotifications.canPost(context)
        val posted = wanted && BatonNotifications.post(
            context,
            BatonNotifications.fanOutTag(id),
            BatonNotifications.ID_FANOUT,
            BatonNotifications.fanOutFinished(context, fanOut, silent = visible),
        )
        fanOutWatch.markNotified(id, now, posted)
        if (posted) {
            // It stands for the runs' own "finished" / "failed" notifications.
            fanOut.runs.forEach { run ->
                BatonNotifications.cancel(context, BatonNotifications.noticeTag(run.machineId, run.session.id), BatonNotifications.ID_NOTICE)
            }
        }
    }

    private fun onWatchingFanOut(groupId: String?) {
        if (groupId != null) BatonNotifications.cancel(context, BatonNotifications.fanOutTag(groupId), BatonNotifications.ID_FANOUT)
    }

    /** A run was kept or the fan-out dismissed: its "pick the best" notification has nothing left to ask. */
    private fun onFanOutsDecided(decided: Set<String>) {
        fanOutWatch.postedGroups().filter { it in decided }.forEach { id ->
            BatonNotifications.cancel(context, BatonNotifications.fanOutTag(id), BatonNotifications.ID_FANOUT)
        }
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
                revoked -= id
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
                        text = if (id in revoked) {
                            "Baton deleted the chats, notices and history it kept from it. Pair again to reconnect."
                        } else {
                            "Pair again to reconnect."
                        },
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
        const val TAG = "EventNotifier"
        const val RUN_NOTICE_HOLD_MS = 2_000L
        const val REALERT_AFTER_MS = 10 * 60_000L
        const val REALERT_CHECK_MS = 30_000L
        const val LINK_GRACE_MS = 60_000L
        const val STALE_SWEEP_DELAY_MS = 4_000L
        const val GONE_TTL_MS = 2 * 60_000L
        const val GONE_LIMIT = 50
    }
}

/**
 * A request notification found in the shade ([BatonNotifications.shadeApprovals]): when Baton first showed the request
 * and whether its one re-alert happened. Older notifications don't carry these: then the time it was posted stands in.
 */
internal data class ShadeApproval(val firstSeenAt: Long, val reAlerted: Boolean) {
    companion object {
        fun of(postTime: Long, firstSeenAt: Long, reAlerted: Boolean): ShadeApproval =
            ShadeApproval(if (firstSeenAt > 0) firstSeenAt else postTime, reAlerted)
    }
}

/** How a request starts out when this process sees it first (DESIGN §9: alert once, one re-alert after 10 minutes). */
internal data class FirstSight(val firstSeenAt: Long, val posted: Boolean, val alerted: Boolean, val reAlerted: Boolean)

/**
 * A request first seen by this process: new ([inShade] null), or already in the shade, shown and alerted by an earlier
 * process (or "Allowing…" while it is answered from its notification), so it is neither posted nor alerted again and
 * its re-alert stays on its original schedule.
 */
internal fun firstSight(inShade: ShadeApproval?, now: Long): FirstSight =
    if (inShade == null) {
        FirstSight(now, posted = false, alerted = false, reAlerted = false)
    } else {
        FirstSight(inShade.firstSeenAt.coerceIn(1, now), posted = true, alerted = true, reAlerted = inShade.reAlerted)
    }
