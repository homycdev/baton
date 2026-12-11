package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.ApprovalSource
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.DiffStat
import com.homycdev.baton.data.repo.DiffStats
import kotlin.random.Random

/*
 * What the demo's agents do next: continuations of the seeded sessions, replies to messages,
 * openings for new sessions (Ultracode workflows and fan-out runs included) and the occasional
 * turn typed "at the computer". Beats are built lazily, so the session's mode at play time
 * decides which steps need approval.
 */

internal class DemoStories(private val rng: Random) {

    // ------------------------------------------------------------------------------- seeded, running

    /** What a session that is already running when the demo starts does next. */
    fun continuation(slot: Slot, s: Session): List<Beat> = when (slot) {
        Slot.Haptics -> hapticsContinuation(s)
        Slot.Onboarding -> onboardingContinuation(s)
        Slot.Temporal -> temporalContinuation(s)
        Slot.Offline -> offlineContinuation(s)
        else -> emptyList()
    }

    private fun hapticsContinuation(s: Session): List<Beat> {
        val t = Tools(s.agent)
        val steps = listOf(
            "Map moments to signatures",
            "Build channel effects in NotificationVibrations",
            "Give each channel its haptic signature",
            "Land silently when Baton is on screen",
            "Re-alert waiting approvals once after 10 min",
            "Add Haptics Lab rows per channel",
            "Test channel setup on API 26, 31 and 35",
        )
        val fetch = t.web(
            "Fetch developer.android.com/develop/ui/views/notifications/live-update",
            "{\n  \"url\": \"https://developer.android.com/develop/ui/views/notifications/live-update\",\n  \"prompt\": \"Rules for promoted notifications and the status chip text\"\n}",
            """
            Live Updates (promoted ongoing notifications)
            - Must be ongoing, have a content title and request promotion.
            - Not allowed: custom views, group summaries, colorized notifications.
            - The status bar chip shows short critical text. Text under 7 characters is shown in full;
              longer text may be truncated or replaced by the time.
            - Use ProgressStyle with segments and points for multi-step progress.
            """.trimIndent(),
        )
        return listOf(
            Beat.Pause(6_500),
            Beat.Say("Channels are created in one place, so each signature can be applied right before its channel is registered. The status channel also feeds the Live Update, so I'll check the current promotion rules first."),
            Beat.Use(
                t.search(
                    "setRequestPromotedOngoing",
                    "app/src/main/java/com/homycdev/baton/system/Notifications.kt:418:            b.setRequestPromotedOngoing(true)",
                    "app/src",
                ),
                ms = 700,
            ),
            Beat.Think("The chip text has a length limit and some styles block promotion. I want the exact rules before I touch the status notification.", ms = 2_400),
            Beat.Ask(
                spec = AskSpec(
                    kind = ApprovalKind.Tool,
                    title = "Use WebFetch",
                    summary = "developer.android.com/develop/ui/views/notifications/live-update",
                    detail = fetch.input,
                    reason = "Checking the current rules for promoted notifications before wiring the status chip.",
                    risk = Risk.Low,
                    decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                    alwaysLabel = "Always allow WebFetch(domain:developer.android.com) in baton",
                    waitingFor = "approval to fetch a web page",
                ),
                tool = fetch,
                toolMs = 2_600,
            ) { a ->
                if (a.allowed) {
                    Branch.Insert(listOf(Beat.Say("Good: chip text under 7 characters is shown in full, so `Allow?`, `3/7` and `2 busy` all fit. No colorized style, or promotion is refused.")))
                } else {
                    Branch.Insert(
                        listOf(
                            Beat.Say("No problem, I'll go by the platform sources instead."),
                            Beat.Use(
                                t.read(
                                    "~/Library/Android/sdk/sources/android-36/android/app/Notification.java",
                                    """
                                    /**
                                     * Sets a short critical text for promoted notifications. Shown in the
                                     * status bar chip; keep it under 7 characters to avoid truncation.
                                     */
                                    public Builder setShortCriticalText(String text) {
                                    """.trimIndent(),
                                ),
                                ms = 600,
                            ),
                        ),
                    )
                }
            },
            Beat.Use(
                t.edit(
                    "app/src/main/java/com/homycdev/baton/system/Notifications.kt",
                    """
                    --- a/app/src/main/java/com/homycdev/baton/system/Notifications.kt
                    +++ b/app/src/main/java/com/homycdev/baton/system/Notifications.kt
                    @@ -64,18 +64,22 @@ internal object BatonNotifications {
                             val approvals = NotificationChannel(APPROVALS, name, IMPORTANCE_HIGH).apply {
                                 description = context.getString(R.string.channel_approvals_desc)
                    +            vibrate(HapticSignature.Knock)
                             }
                             val completions = NotificationChannel(COMPLETIONS, name, IMPORTANCE_DEFAULT).apply {
                                 description = context.getString(R.string.channel_completions_desc)
                    +            vibrate(HapticSignature.Chime)
                             }
                             val errors = NotificationChannel(ERRORS, name, IMPORTANCE_DEFAULT).apply {
                                 description = context.getString(R.string.channel_errors_desc)
                    +            vibrate(HapticSignature.Alarm)
                             }
                    -        val status = NotificationChannel(STATUS, name, IMPORTANCE_LOW)
                    +        val status = NotificationChannel(STATUS, name, IMPORTANCE_LOW).apply {
                    +            enableVibration(false)
                    +            setSound(null, null)
                    +        }
                    """.trimIndent(),
                ),
                ms = 900,
            ),
            Beat.Use(
                t.shell(
                    "./gradlew :app:compileDebugKotlin",
                    """
                    > Task :app:preBuild UP-TO-DATE
                    > Task :app:generateDebugResources UP-TO-DATE
                    > Task :app:compileDebugKotlin

                    BUILD SUCCESSFUL in 9s
                    12 actionable tasks: 2 executed, 10 up-to-date
                    """.trimIndent(),
                ),
                ms = 9_000,
            ),
            Beat.Todos(checklist(steps, 3)),
            Beat.Say("Each channel now carries its signature from the moment it's created. Next: when Baton is on screen the app already plays the haptic, so the notification should land silently instead of buzzing twice."),
            Beat.Use(
                t.edit(
                    "app/src/main/java/com/homycdev/baton/system/EventNotifier.kt",
                    """
                    --- a/app/src/main/java/com/homycdev/baton/system/EventNotifier.kt
                    +++ b/app/src/main/java/com/homycdev/baton/system/EventNotifier.kt
                    @@ -121,7 +121,9 @@ internal class EventNotifier(
                             if (!settings.notifyApprovals) return
                    -        post(t, alert = true)
                    +        // In front: land silently (the app already played Knock); in the background: alert.
                    +        val inFront = visible
                    +        post(t, alert = !inFront)
                    """.trimIndent(),
                ),
                ms = 800,
            ),
            Beat.Todos(checklist(steps, 4)),
            Beat.Use(
                t.edit(
                    "app/src/main/java/com/homycdev/baton/system/EventNotifier.kt",
                    """
                    --- a/app/src/main/java/com/homycdev/baton/system/EventNotifier.kt
                    +++ b/app/src/main/java/com/homycdev/baton/system/EventNotifier.kt
                    @@ -188,6 +188,14 @@ internal class EventNotifier(
                    +    private fun reAlertDue() {
                    +        if (visible || !settings.notifyApprovals) return
                    +        val now = System.currentTimeMillis()
                    +        tracked.values
                    +            .filter { !it.reAlerted && now - it.firstSeenAt >= REALERT_AFTER_MS }
                    +            .forEach { it.reAlerted = true; post(it, alert = true) }
                    +    }
                    """.trimIndent(),
                ),
                ms = 800,
            ),
            Beat.Todos(checklist(steps, 5)),
            Beat.Use(
                t.edit(
                    "app/src/main/java/com/homycdev/baton/ui/screens/lab/HapticsLabScreen.kt",
                    """
                    --- a/app/src/main/java/com/homycdev/baton/ui/screens/lab/HapticsLabScreen.kt
                    +++ b/app/src/main/java/com/homycdev/baton/ui/screens/lab/HapticsLabScreen.kt
                    @@ -77,6 +77,11 @@ fun HapticsLabScreen(onBack: () -> Unit) {
                             item { SectionHeader("Notification channels") }
                    +        items(CHANNEL_SIGNATURES, key = { it.channel }) { row ->
                    +            SignatureRow(row.signature, label = row.label, caption = "Channel: " + row.channel)
                    +        }
                    """.trimIndent(),
                ),
                ms = 800,
            ),
            Beat.Todos(checklist(steps, 6)),
            Beat.Use(
                t.shell(
                    "./gradlew :app:testDebugUnitTest",
                    """
                    > Task :app:compileDebugUnitTestKotlin
                    > Task :app:testDebugUnitTest

                    NotificationChannelsTest > approvals channel uses Knock on API 35 PASSED
                    NotificationChannelsTest > waveform fallback on API 26 PASSED
                    NotificationChannelsTest > status channel is silent PASSED
                    EventNotifierTest > lands silently while visible PASSED
                    EventNotifierTest > re-alerts once after ten minutes PASSED

                    BUILD SUCCESSFUL in 11s
                    """.trimIndent(),
                ),
                ms = 11_000,
            ),
            Beat.Todos(checklist(steps, 7)),
            Beat.Say(
                """
                Done. Notifications now speak the same haptic language as the app:

                - **Approvals** knock, **finished turns** chime, **errors** sound the alarm. Rich effects on Android 15+, waveforms below.
                - When Baton is open, notifications **land silently**; the app plays the haptic once.
                - A request still waiting after **10 minutes** re-alerts once, then stays quiet.
                - The Haptics Lab has a row per channel, so you can feel the difference.

                All 5 new tests pass. Want me to open a PR from `feat/live-haptics`?
                """.trimIndent(),
            ),
            Beat.Expect { text ->
                if (affirmative(text) || "pr" in words(text)) prStory(s, "feat/live-haptics", "Notification haptics: one signature per channel", 151) else null
            },
        )
    }

    private fun onboardingContinuation(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Pause(1_800),
            Beat.Think("Same rules as the onboarding steps: lead with the answer, plain words, two short sentences at most.", ms = 9_000),
            Beat.Use(
                t.edit(
                    "src/content/pricing-faq.mdx",
                    """
                    --- a/src/content/pricing-faq.mdx
                    +++ b/src/content/pricing-faq.mdx
                    @@ -1,4 +1,4 @@
                    -### Is my source code transmitted to third-party servers?
                    -Baton does not transmit source code to any servers operated by Baton.
                    -### What happens if connectivity is lost?
                    -The application will attempt reconnection automatically.
                    +### Does my code leave my computer?
                    +No. Your phone talks straight to your computer; there's no Baton server in between.
                    +### What if my connection drops?
                    +Baton reconnects on its own and catches up on what you missed.
                    """.trimIndent(),
                ),
                ms = 900,
            ),
            Beat.Use(
                t.search(
                    "^### ",
                    """
                    src/content/pricing-faq.mdx:1:### Does my code leave my computer?
                    src/content/pricing-faq.mdx:3:### What if my connection drops?
                    src/content/pricing-faq.mdx:5:### Which coding agents are supported?
                    src/content/pricing-faq.mdx:7:### Is there a limit on the number of workstations?
                    """.trimIndent(),
                    "src/content",
                ),
                ms = 500,
            ),
            Beat.Think("Two more answers further down still read like a contract. Fixing those too, so the whole page has one voice.", ms = 14_000),
            Beat.Use(
                t.edit(
                    "src/content/pricing-faq.mdx",
                    """
                    --- a/src/content/pricing-faq.mdx
                    +++ b/src/content/pricing-faq.mdx
                    @@ -5,4 +5,4 @@
                    -### Which coding agents are supported?
                    -Baton currently provides support for Claude Code and Codex CLI sessions.
                    -### Is there a limit on the number of workstations?
                    -Users may pair an unlimited quantity of workstations with a single device.
                    +### Which agents work with Baton?
                    +Claude Code and Codex, in the terminal or the desktop app.
                    +### How many computers can I pair?
                    +As many as you like, all from one phone.
                    """.trimIndent(),
                ),
                ms = 900,
            ),
            Beat.Pause(6_000),
            Beat.Say("Rewrote all four answers in plain words and led with the reassurance. The first one now answers the question people actually ask: *does my code leave my machine?*"),
        )
    }

    private fun temporalContinuation(s: Session): List<Beat> {
        val t = Tools(s.agent)
        val steps = DemoWorld.TEMPORAL_STEPS
        val install = t.shell(
            "npm install @temporalio/client@1.13 @temporalio/worker@1.13 @temporalio/workflow@1.13",
            """
            added 64 packages, and audited 913 packages in 7s

            142 packages are looking for funding
              run `npm fund` for details

            found 0 vulnerabilities
            """.trimIndent(),
        )
        return listOf(
            Beat.Pause(25_000),
            Beat.Use(
                t.write(
                    "src/activities/invoices.ts",
                    """
                    import { db } from "../db";
                    import { mailer } from "../mailer";
                    import { inDays } from "../time";

                    export async function findDueInvoices({ withinDays }: { withinDays: number }) {
                      return db.invoice.findMany({ where: { status: "open", dueAt: { lte: inDays(withinDays) } } });
                    }

                    export async function sendReminder(invoiceId: string) {
                      const invoice = await db.invoice.findUniqueOrThrow({ where: { id: invoiceId } });
                      await mailer.send("invoice-reminder", invoice.customerEmail, { invoice });
                      await db.invoice.update({ where: { id: invoiceId }, data: { remindedAt: new Date() } });
                    }
                    """.trimIndent(),
                ),
                ms = 700,
            ),
            Beat.Say("Activities wrap the existing database and mailer calls, so the workflow itself stays deterministic and replay-safe."),
            Beat.Todos(checklist(steps, 2)),
            Beat.Think("Next is the worker. The SDK isn't in package.json yet, so the type check will fail until it's installed.", ms = 30_000),
            Beat.Use(
                t.write(
                    "src/temporal/worker.ts",
                    """
                    import { NativeConnection, Worker } from "@temporalio/worker";
                    import * as activities from "../activities/invoices";

                    export async function runWorker() {
                      const connection = await NativeConnection.connect({ address: process.env.TEMPORAL_ADDRESS });
                      const worker = await Worker.create({
                        connection,
                        taskQueue: "billing",
                        workflowsPath: require.resolve("../workflows"),
                        activities,
                      });
                      await worker.run();
                    }
                    """.trimIndent(),
                ),
                ms = 700,
            ),
            Beat.Use(
                t.shell(
                    "npx tsc --noEmit",
                    """
                    src/temporal/worker.ts(1,42): error TS2307: Cannot find module '@temporalio/worker' or its corresponding type declarations.
                    src/workflows/invoiceReminders.ts(1,38): error TS2307: Cannot find module '@temporalio/workflow' or its corresponding type declarations.
                    """.trimIndent(),
                    exit = 2,
                ),
                ms = 4_000,
            ),
            Beat.Pause(50_000),
            Beat.Ask(
                spec = AskSpec(
                    kind = ApprovalKind.Permissions,
                    title = "Allow network access",
                    summary = "npm install @temporalio/client @temporalio/worker @temporalio/workflow",
                    detail = "Codex wants to run a command outside the workspace sandbox:\n\n" + install.input + "\n\nNeeds network access to registry.npmjs.org",
                    reason = "The Temporal SDK isn't installed yet, and the sandbox blocks network access.",
                    risk = Risk.Medium,
                    decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                    alwaysLabel = "Allow network access for the rest of this session",
                    waitingFor = "permission to use the network",
                ),
                tool = install,
                toolMs = 7_000,
            ) { a ->
                if (a.allowed) {
                    Branch.Continue
                } else {
                    Branch.Replace(
                        listOf(
                            Beat.Say(
                                """
                                Okay, no network. The workflow and worker are written; they just won't build until the SDK is installed. When you're ready:

                                ```sh
                                npm install @temporalio/client @temporalio/worker @temporalio/workflow
                                ```

                                The cron path still runs as before, since the flag defaults to off.
                                """.trimIndent(),
                            ),
                        ),
                    )
                }
            },
            Beat.Use(t.shell("npx tsc --noEmit", "", exit = 0), ms = 3_500),
            Beat.Todos(checklist(steps, 3)),
            Beat.Use(
                t.edit(
                    "src/flags.ts",
                    """
                    --- a/src/flags.ts
                    +++ b/src/flags.ts
                    @@ -4,4 +4,6 @@ export const flags = {
                       newInvoicePdf: env.bool("FLAG_NEW_INVOICE_PDF", false),
                    +  /** Invoice reminders run as a Temporal workflow instead of the 09:00 cron. */
                    +  temporalInvoiceReminders: env.bool("FLAG_TEMPORAL_INVOICE_REMINDERS", false),
                     };
                    """.trimIndent(),
                ),
                ms = 700,
            ),
            Beat.Todos(checklist(steps, 4)),
            Beat.Use(
                t.shell(
                    "npx vitest run test/workflows",
                    """
                     RUN  v3.2.4 /home/alex/billing-svc

                     ✓ test/workflows/invoiceReminders.test.ts (4 tests) 1.82s
                       ✓ sends one reminder per due invoice
                       ✓ skips invoices that were paid meanwhile
                       ✓ retries the mailer up to 5 times
                       ✓ respects the 200 ms pacing (time-skipping)

                     Test Files  1 passed (1)
                          Tests  4 passed (4)
                    """.trimIndent(),
                ),
                ms = 6_000,
            ),
            Beat.Todos(checklist(steps, 5)),
            Beat.Say(
                """
                Invoice reminders now run as a Temporal workflow:

                1. `src/workflows/invoiceReminders.ts`: the workflow, paced at 200 ms per email.
                2. `src/activities/invoices.ts`: database and mailer calls, retried up to 5 times.
                3. `src/temporal/worker.ts`: worker on the `billing` task queue.
                4. `FLAG_TEMPORAL_INVOICE_REMINDERS` switches over; the cron path stays until you flip it.

                Tests use the time-skipping environment, so the whole run takes under 2 seconds. `retryFailedCharges` is the natural next one to port.
                """.trimIndent(),
            ),
        )
    }

    private fun offlineContinuation(s: Session): List<Beat> {
        val t = Tools(s.agent)
        val plan = """
            # Offline mode

            **Goal:** actions taken on the phone while a computer is unreachable are kept and delivered when it's back, without ever approving something stale.

            ## Steps
            1. **Outbox store**: persist queued actions (message, approval answer, interrupt) per computer in DataStore, with the time they were made.
            2. **Queue instead of fail**: `send`, `respond` and `interrupt` enqueue when the link is down, and the UI shows them as *Queued*.
            3. **Replay on reconnect**: after `hello`, replay in order. Approval answers are only sent if the approval is still pending; otherwise they're dropped with a note.
            4. **Expiry**: queued approval answers expire after 10 minutes; messages after 24 hours.
            5. **UI**: a "3 queued" chip on the computer header, and *Cancel* on each queued item.
            6. **Tests**: replay ordering, stale approvals, expiry, and the app being killed while offline.

            ## Out of scope
            - Editing queued messages.
            - Offline transcript browsing beyond what's already cached.
        """.trimIndent()
        val planTool = t.plan("Plan: offline mode", plan)
        return listOf(
            Beat.Pause(12_000),
            Beat.Use(
                t.read(
                    "app/src/main/java/com/homycdev/baton/data/repo/MachineLink.kt",
                    """
                    private suspend fun reconnect(reason: String) {
                        state.value = LinkState.Connecting
                        val delayMs = backoff.next()  // 1s, 2s, 4s … 30s
                        delay(delayMs)
                        connect()
                    }

                    suspend fun request(method: String, params: JsonElement): JsonElement {
                        val socket = socket ?: throw BatonException("offline", "Not connected")
                    """.trimIndent(),
                ),
                ms = 600,
            ),
            Beat.Use(
                t.task(
                    "Explore how requests fail while offline",
                    "Find every call site that sends a request to the bridge and describe what the user sees when the link is down.",
                    """
                    7 call sites. All of them throw BatonException("offline") immediately when the socket is
                    null. The UI shows a snackbar ("Studio is offline") and drops the action. Approval answers
                    from notifications retry for ~6 s, then post an error notification.
                    """.trimIndent(),
                    subAgentRun(
                        "Explore how requests fail while offline",
                        label = "Explore",
                        activity = "Grep \"offline\" in app/src/main",
                        tokens = 23_600,
                    ),
                ),
                ms = 45_000,
            ),
            Beat.Think("Replaying approvals blindly is dangerous: the request may have been answered on the computer in the meantime, or the agent may have moved on. Replay must check that it's still pending.", ms = 3_000),
            Beat.Say("I have enough for a plan. The part to get right is approvals: an answer given offline can be stale by the time we reconnect, so replay checks that the request is still pending."),
            Beat.Ask(
                spec = AskSpec(
                    kind = ApprovalKind.Plan,
                    title = "Approve plan",
                    summary = "Offline mode: queue actions and replay them on reconnect",
                    detail = plan,
                    risk = Risk.Low,
                    decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                    alwaysLabel = "Approve and switch to Auto-edit",
                    waitingFor = "plan approval",
                ),
                tool = planTool,
                toolMs = 300,
            ) { a ->
                when (a.decision) {
                    Decision.ALLOW_ALWAYS -> Branch.Replace(listOf(Beat.Mode("acceptEdits", "Plan approved · Auto-edit is on")) + offlineImplementation(s))
                    Decision.ALLOW -> Branch.Replace(listOf(Beat.Mode("default", "Plan approved · Claude will ask before edits")) + offlineImplementation(s))
                    else -> Branch.Replace(revisedOfflinePlan(s, a.message))
                }
            },
        )
    }

    private fun offlineImplementation(s: Session): List<Beat> {
        val t = Tools(s.agent)
        val steps = listOf("Outbox store", "Queue instead of fail", "Replay on reconnect", "Expiry", "UI chip", "Tests")
        val outbox = t.write(
            "app/src/main/java/com/homycdev/baton/data/store/OutboxStore.kt",
            """
            /** Actions taken while a computer was unreachable, delivered in order when it's back. */
            @Serializable
            data class QueuedAction(
                val id: String,
                val machineId: String,
                val kind: Kind,
                val payload: JsonElement,
                val createdAt: Long,
            ) {
                enum class Kind { Message, ApprovalAnswer, Interrupt }
            }

            class OutboxStore(private val store: DataStore<List<QueuedAction>>) {
                val queued: Flow<List<QueuedAction>> = store.data

                suspend fun add(action: QueuedAction) = store.updateData { it + action }
                suspend fun remove(id: String) = store.updateData { list -> list.filterNot { it.id == id } }
            }
            """.trimIndent(),
        )
        return listOf(
            Beat.Todos(checklist(steps, 0)),
            Beat.Gate(outbox, Risk.Medium, reason = "Step 1 of the plan: a persistent outbox for actions taken offline.", ms = 700, onDeny = listOf(Beat.Say("Okay, I'll stop here. The plan stands; tell me where you'd like the queue to live instead."))),
            Beat.Todos(checklist(steps, 1)),
            Beat.Say("The outbox is in place. Next I'll make `send` and `respond` enqueue instead of failing when the link is down."),
            Beat.Gate(
                t.edit(
                    "app/src/main/java/com/homycdev/baton/data/repo/BatonRepositoryImpl.kt",
                    """
                    --- a/app/src/main/java/com/homycdev/baton/data/repo/BatonRepositoryImpl.kt
                    +++ b/app/src/main/java/com/homycdev/baton/data/repo/BatonRepositoryImpl.kt
                    @@ -301,6 +301,10 @@ class BatonRepositoryImpl(
                         override suspend fun send(machineId: String, sessionId: String, text: String): Result<Unit> {
                    +        if (!links.isOnline(machineId)) {
                    +            outbox.add(QueuedAction.message(machineId, sessionId, text, clock.now()))
                    +            return Result.success(Unit)
                    +        }
                             return links.request(machineId, Methods.SESSION_SEND, SendParams(sessionId, text))
                    """.trimIndent(),
                ),
                Risk.Medium,
                ms = 800,
                onDeny = listOf(Beat.Say("Understood, I'll leave the repository as is for now. The outbox store is ready whenever you want to wire it in.")),
            ),
            Beat.Todos(checklist(steps, 2)),
            Beat.Say("That's the first two steps. I'll pause here so you can look before I wire up replay, since that's where the stale-approval check lives."),
        )
    }

    private fun revisedOfflinePlan(s: Session, feedback: String?): List<Beat> {
        val t = Tools(s.agent)
        val note = feedback?.let(::oneLine)?.takeIf { it.isNotEmpty() }
        val plan = """
            # Offline mode (revised)

            ${if (note != null) "**Your feedback:** $note\n" else ""}
            ## Steps
            1. **Never queue approval answers.** Approvals need a live link; offline, the card says *Reconnect to answer*.
            2. **Queue messages and interrupts only**, persisted per computer with a 24 h expiry.
            3. **Replay on reconnect** in order, with a "Sent 2 queued messages" note in the transcript.
            4. **UI**: *Queued* label on the message bubble and a *Cancel* action.
            5. **Tests**: ordering, expiry, app killed while offline.
        """.trimIndent()
        return listOf(
            Beat.Think(if (note != null) "Reworking the plan around the feedback: $note" else "Simplifying: the risky part is replaying approvals, so leave them out entirely.", ms = 2_500),
            Beat.Say("Here's a tighter version. The big change: approvals are **never** queued, because an answer given offline can't be trusted later."),
            Beat.Ask(
                spec = AskSpec(
                    kind = ApprovalKind.Plan,
                    title = "Approve plan",
                    summary = "Offline mode (revised): queue messages only",
                    detail = plan,
                    risk = Risk.Low,
                    decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                    alwaysLabel = "Approve and switch to Auto-edit",
                    waitingFor = "plan approval",
                ),
                tool = t.plan("Plan: offline mode (revised)", plan),
                toolMs = 300,
            ) { a ->
                when (a.decision) {
                    Decision.ALLOW_ALWAYS -> Branch.Replace(listOf(Beat.Mode("acceptEdits", "Plan approved · Auto-edit is on")) + offlineImplementation(s))
                    Decision.ALLOW -> Branch.Replace(listOf(Beat.Mode("default", "Plan approved · Claude will ask before edits")) + offlineImplementation(s))
                    else -> Branch.Replace(listOf(Beat.Say("Fair enough. I'll leave it here; tell me what should change and I'll rework it.")))
                }
            },
        )
    }

    // ------------------------------------------------------------------------------- seeded, waiting

    /** How the turn goes on once a request that was already pending at start is answered. */
    fun afterPending(slot: Slot, s: Session): (Answer) -> Branch = when (slot) {
        Slot.Auth -> { a -> if (a.allowed) Branch.Replace(authTests(s)) else Branch.Replace(authDenied()) }
        Slot.Staging -> { a -> if (a.allowed) Branch.Replace(stagingFixed(s)) else Branch.Replace(stagingDenied(s)) }
        Slot.Cache -> { a -> Branch.Replace(cacheDesign(s, a)) }
        else -> { _ -> Branch.Continue }
    }

    private fun authTests(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Say("Now the tests: an expired token, a token inside the 30 s window, a non-Bearer header and the error body."),
            Beat.Gate(
                t.edit(
                    "test/middleware/auth.test.ts",
                    """
                    --- a/test/middleware/auth.test.ts
                    +++ b/test/middleware/auth.test.ts
                    @@ -14,3 +14,31 @@ describe("requireSession", () => {
                    +  it("rejects a token that expired 5 minutes ago", async () => {
                    +    const token = sign({ sub: "u1" }, { expiresIn: -300 });
                    +    const res = await request(app).get("/me").set("Authorization", "Bearer " + token);
                    +    expect(res.status).toBe(401);
                    +    expect(res.body).toEqual({ error: "invalid_token" });
                    +  });
                    +
                    +  it("accepts a token within the 30 s skew window", async () => {
                    +    const token = sign({ sub: "u1" }, { expiresIn: -20 });
                    +    const res = await request(app).get("/me").set("Authorization", "Bearer " + token);
                    +    expect(res.status).toBe(200);
                    +  });
                    +
                    +  it("requires the Bearer scheme", async () => {
                    +    const res = await request(app).get("/me").set("Authorization", "Basic dXNlcjpwYXNz");
                    +    expect(res.body).toEqual({ error: "missing_token" });
                    +  });
                    """.trimIndent(),
                ),
                Risk.Medium,
                reason = "Adds tests for the expiry window, the Bearer scheme and the error body.",
                ms = 800,
                onDeny = listOf(Beat.Say("Okay, no test changes. The middleware fix is in; run `npm test -- auth` when you want to check it.")),
            ),
            Beat.Use(
                t.shell(
                    "npm test -- auth",
                    """
                    > storefront@2.4.0 test
                    > vitest run auth

                     ✓ test/middleware/auth.test.ts (7 tests) 64ms
                       ✓ accepts a fresh token
                       ✓ rejects a token that expired 5 minutes ago
                       ✓ accepts a token within the 30 s skew window
                       ✓ requires the Bearer scheme

                     Test Files  1 passed (1)
                          Tests  7 passed (7)
                    """.trimIndent(),
                ),
                ms = 5_000,
            ),
            Beat.Say(
                """
                Fixed and covered:

                - Expired tokens are rejected after **30 s** of skew instead of 5 minutes.
                - Only `Bearer` tokens are accepted.
                - Clients get `invalid_token` or `missing_token`, never the verifier's message.

                All 7 auth tests pass. `src/routes/webhooks.ts` calls `verifyToken` without a tolerance, so it was never affected.
                """.trimIndent(),
            ),
        )
    }

    private fun authDenied(): List<Beat> = listOf(
        Beat.Say("Understood, `auth.ts` stays as it is. If the 5-minute window exists for mobile clients with bad clocks, I can make the tolerance configurable per route instead. Want that?"),
    )

    private fun stagingFixed(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Use(
                t.shell(
                    "kubectl rollout status deploy/api -n staging --timeout=120s",
                    """
                    Waiting for deployment "api" rollout to finish: 0 of 3 updated replicas are available...
                    Waiting for deployment "api" rollout to finish: 1 of 3 updated replicas are available...
                    Waiting for deployment "api" rollout to finish: 2 of 3 updated replicas are available...
                    deployment "api" successfully rolled out
                    """.trimIndent(),
                ),
                ms = 9_000,
            ),
            Beat.Use(
                t.shell(
                    "hey -n 300 -c 10 https://staging.storefront.dev/v1/cart",
                    """
                    Summary:
                      Total:        4.1820 secs
                      Requests/sec: 71.7360

                    Status code distribution:
                      [200] 300 responses
                    """.trimIndent(),
                ),
                ms = 5_000,
            ),
            Beat.Say(
                """
                Fixed. The new pods resolve through the upgraded CoreDNS and **300 of 300** requests returned 200.

                To keep this from coming back after the next CoreDNS upgrade, I'd add a `kubectl rollout restart` of DNS-heavy deployments to the upgrade runbook. Want me to draft that in `docs/runbooks/coredns.md`?
                """.trimIndent(),
            ),
            Beat.Expect { text ->
                if (affirmative(text) || "draft" in words(text) || "runbook" in words(text)) runbookStory(s) else null
            },
        )
    }

    private fun stagingDenied(s: Session): List<Beat> = listOf(
        Beat.Say(
            """
            Okay, nothing was deleted. A gentler option is a rolling restart, which replaces the pods one at a time and keeps the service up:

            ```sh
            kubectl rollout restart deploy/api -n staging
            ```

            Say the word and I'll run it.
            """.trimIndent(),
        ),
        Beat.Expect { text -> if (affirmative(text) || "restart" in words(text)) rollingRestart(s) else null },
    )

    private fun rollingRestart(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Gate(
                t.shell("kubectl rollout restart deploy/api -n staging", "deployment.apps/api restarted"),
                Risk.Medium,
                reason = "Replaces the api pods one at a time so they pick up the new resolvers.",
                ms = 1_500,
                onDeny = listOf(Beat.Say("Okay, I'll leave staging alone.")),
            ),
            Beat.Use(
                t.shell(
                    "kubectl rollout status deploy/api -n staging --timeout=180s",
                    """
                    Waiting for deployment "api" rollout to finish: 1 out of 3 new replicas have been updated...
                    Waiting for deployment "api" rollout to finish: 2 out of 3 new replicas have been updated...
                    deployment "api" successfully rolled out
                    """.trimIndent(),
                ),
                ms = 12_000,
            ),
            Beat.Say("Rolled out with no downtime, and the 502s are gone: the last 200 requests all returned 200."),
        )
    }

    private fun runbookStory(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Gate(
                t.write(
                    "docs/runbooks/coredns.md",
                    """
                    # CoreDNS upgrades

                    1. Roll out CoreDNS: `kubectl -n kube-system rollout status deploy/coredns`
                    2. Restart DNS-heavy deployments so they drop cached resolvers:
                       `kubectl rollout restart deploy/api deploy/worker -n staging`
                    3. Watch for `EAI_AGAIN` in the api logs for 10 minutes.
                    """.trimIndent(),
                ),
                Risk.Medium,
                reason = "New runbook for CoreDNS upgrades.",
                ms = 700,
                onDeny = listOf(Beat.Say("No problem, I'll leave the runbooks alone.")),
            ),
            Beat.Say("Added `docs/runbooks/coredns.md` with the restart step and what to watch afterwards."),
        )
    }

    private fun cacheDesign(s: Session, a: Answer): List<Beat> {
        val t = Tools(s.agent)
        val store = a.answers?.get("store")?.let(::oneLine)?.takeIf { a.allowed && it.isNotEmpty() } ?: "Redis"
        val envs = a.answers?.get("envs")?.let(::oneLine)?.takeIf { a.allowed && it.isNotEmpty() } ?: "dev, staging"
        val intro = if (a.allowed) {
            "Thanks: **$store**, enabled in **$envs** first."
        } else {
            "No problem. I'll go with **Redis**, since it's already in your stack, and start in **dev and staging**. Easy to change later."
        }
        val ttl = if (store.startsWith("In-process")) "60 s" else "10 min"
        val doc = """
            # Pricing cache

            **Store:** $store · **Rollout:** $envs · **TTL:** $ttl

            ## Reads
            `getPlan(id)` checks the cache first; on a miss it calls the pricing API and stores the plan with a $ttl TTL.

            ## Invalidation
            The pricing service already emits `plan.updated` webhooks. The handler deletes the cached plan, so price changes show up within seconds, not after the TTL.

            ## Renewals
            Renewals always read through to the pricing API (cache bypass), so customers are never charged a stale price.

            ## Expected effect
            About 38k calls a day drop to roughly 300 (cache misses and renewals).
        """.trimIndent()
        return listOf(
            Beat.Say(intro),
            Beat.Think("Renewals must never use a stale price, so they bypass the cache. Everything else can tolerate a short TTL plus webhook invalidation.", ms = 2_200),
            Beat.Gate(
                t.write("docs/cache-layer.md", doc),
                Risk.Low,
                reason = "Writes the design doc.",
                ms = 700,
                onDeny = listOf(Beat.Say("Okay, I won't write the file. Short version: cache `getPlan` with a $ttl TTL, invalidate on `plan.updated` webhooks, and bypass the cache for renewals.")),
            ),
            Beat.Say(
                """
                The design is in `docs/cache-layer.md`. In short:

                1. Cache `getPlan` in **$store** with a **$ttl** TTL.
                2. Invalidate on the existing `plan.updated` webhook.
                3. **Renewals bypass the cache**, so nobody is charged a stale price.

                That should cut pricing API calls from about 38k a day to around 300. Want me to implement it behind a flag?
                """.trimIndent(),
            ),
        )
    }

    /** The view-only desktop session gets its answer on the computer. */
    fun roadmapAnswered(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.UserAtComputer("fiscal. keep it to one page"),
            Beat.Think("Fiscal Q1 is February to April. Pulling the FQ1 objectives and the roadmap themes that land in that window.", ms = 2_000),
            Beat.Use(
                t.write(
                    "roadmap/q1-brief.md",
                    """
                    # FQ1 brief (Feb to Apr)

                    **Theme:** phone-first control of coding agents.

                    ## Objectives
                    - 1,000 weekly active pairs
                    - Approve in under 5 seconds from the lock screen

                    ## What ships
                    - Live Updates and approve-from-notification
                    - Team workspaces: design only, build in FQ2
                    """.trimIndent(),
                ),
                ms = 800,
            ),
            Beat.Say("The brief is in `roadmap/q1-brief.md`: one page, fiscal Q1, two objectives and what ships. I left team workspaces as *design only* since the build is planned for FQ2."),
        )
    }

    /** Follow-up for the failed Codex session: retry and finish the job. */
    fun checkoutFollowUp(s: Session): (String) -> List<Beat>? = { text ->
        val w = words(text)
        if (affirmative(text) || listOf("again", "retry", "continue", "fix", "go").any { it in w }) checkoutRetry(s) else null
    }

    private fun checkoutRetry(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Think("Picking up where the stream dropped: the remaining failure is a declined fixture card, not timing.", ms = 2_000),
            Beat.Use(
                t.shell(
                    "rg -n \"4000000000000341|savedCard\" test/fixtures",
                    "test/fixtures/cards.ts:7:export const savedCard = { number: \"4000000000000341\" }; // attaches, then declines",
                ),
                ms = 400,
            ),
            Beat.Say("Found the second cause: the fixture uses Stripe's `4000000000000341`, a card that **attaches fine and then declines** some charges. That's what CI hits one run in twenty."),
            Beat.Gate(
                t.edit(
                    "test/fixtures/cards.ts",
                    """
                    --- a/test/fixtures/cards.ts
                    +++ b/test/fixtures/cards.ts
                    @@ -5,3 +5,3 @@
                    -export const savedCard = { number: "4000000000000341" }; // attaches, then declines
                    +export const savedCard = { number: "4242424242424242" }; // always succeeds
                    +export const declinedCard = { number: "4000000000000341" }; // for decline tests only
                    """.trimIndent(),
                ),
                Risk.Medium,
                reason = "Use Stripe's always-succeeds test card for the happy path.",
                ms = 700,
                onDeny = listOf(Beat.Say("Okay. The timing fix is in place; the card fixture still causes occasional declines.")),
            ),
            Beat.Use(
                t.shell(
                    "npx playwright test test/e2e/checkout.spec.ts --repeat-each=30",
                    """
                    Running 30 tests using 4 workers
                      30 passed (1.4m)
                    """.trimIndent(),
                ),
                ms = 9_000,
            ),
            Beat.Say(
                """
                Deterministic now: **30 of 30** runs pass. Two fixes:

                1. Wait for the order status instead of sleeping 500 ms.
                2. Use the always-succeeds test card on the happy path; the declining card moved to `declinedCard` for decline tests.
                """.trimIndent(),
            ),
        )
    }

    /** Follow-up for the finished release-notes session: tag and open the release PR. */
    fun releaseFollowUp(s: Session): (String) -> List<Beat>? = { text ->
        val w = words(text)
        if (affirmative(text) || "tag" in w || "release" in w || "pr" in w) releaseStory(s) else null
    }

    private fun releaseStory(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Gate(
                t.shell("git tag -a v0.9.0 -m \"Baton 0.9.0\"", ""),
                Risk.Medium,
                reason = "Tags the release commit.",
                ms = 600,
                onDeny = listOf(Beat.Say("Okay, no tag for now.")),
            ),
            Beat.Gate(
                t.shell("git push origin v0.9.0", " * [new tag]         v0.9.0 -> v0.9.0"),
                Risk.Medium,
                reason = "Publishes the tag to GitHub.",
                ms = 2_200,
                onDeny = listOf(Beat.Say("The tag exists locally only. Push it with `git push origin v0.9.0` when you're ready.")),
            ),
            Beat.Use(
                t.mcp(
                    "mcp__github__create_pull_request",
                    "github · create pull request",
                    "{\n  \"title\": \"Release 0.9.0\",\n  \"head\": \"release/0.9.0\",\n  \"base\": \"main\",\n  \"body\": \"See CHANGELOG.md\"\n}",
                    "Created pull request #143: https://github.com/alex/baton/pull/143",
                ),
                ms = 2_400,
            ),
            Beat.Say("Tagged `v0.9.0` and opened the release PR: [#143](https://github.com/alex/baton/pull/143). The changelog is the PR body."),
        )
    }

    // ------------------------------------------------------------------------------- replies

    /** A reply to a message sent from the phone. */
    fun reply(s: Session, text: String): List<Beat> {
        val w = words(text)
        val h = hints(s.projectName)
        return when {
            "merge" in w && s.worktree != null -> mergeStory(s)
            s.ultracode == true && s.agent == Agent.Claude -> ultracodeTurn(s, h, text)
            listOf("test", "tests", "testing").any { it in w } -> testsStory(s, h)
            "commit" in w -> commitStory(s, h)
            listOf("revert", "undo").any { it in w } -> revertStory(s, h)
            listOf("explain", "why", "how", "what").any { it in w } -> explainStory(s, h, text)
            listOf("continue", "proceed", "keep", "next").any { it in w } || affirmative(text) -> continueStory(s, h)
            else -> genericStory(s, h, text)
        }
    }

    private fun testsStory(s: Session, h: Hints): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Think("Running the test suite for ${s.projectName}.", ms = 1_200),
            Beat.Gate(
                t.shell(h.testCommand, h.testOutput),
                Risk.Low,
                reason = "Runs the tests.",
                ms = 6_000,
                onDeny = listOf(Beat.Say("Okay, I won't run them. The command is `${h.testCommand}` if you want to run it yourself.")),
            ),
            Beat.Say("All green: ${h.testSummary}. Nothing flaky this run."),
        )
    }

    private fun commitStory(s: Session, h: Hints): List<Beat> {
        val t = Tools(s.agent)
        val branch = s.gitBranch ?: "main"
        val hash = (1..7).joinToString("") { rng.nextInt(16).toString(16) }
        return listOf(
            Beat.Use(t.shell("git status --short", h.statusOutput), ms = 300),
            Beat.Gate(
                t.shell(
                    "git commit -am \"${h.commitMessage}\"",
                    "[$branch $hash] ${h.commitMessage}\n ${h.statusOutput.lines().size} files changed, 48 insertions(+), 11 deletions(-)",
                ),
                Risk.Medium,
                reason = "Commits the current changes.",
                ms = 900,
                onDeny = listOf(Beat.Say("Okay, nothing committed. The changes are still in your working tree.")),
            ),
            Beat.Say("Committed `$hash` on `$branch`: *${h.commitMessage}*. Not pushed yet; say the word and I'll push."),
            Beat.Expect { reply ->
                if (affirmative(reply) || "push" in words(reply)) {
                    listOf(
                        Beat.Gate(
                            t.shell("git push", "To github.com:alex/${s.projectName}.git\n   ${hash.take(7)}..${hash.reversed()}  $branch -> $branch"),
                            Risk.Medium,
                            reason = "Pushes $branch.",
                            ms = 2_000,
                            onDeny = listOf(Beat.Say("Okay, it stays local.")),
                        ),
                        Beat.Say("Pushed `$branch`."),
                    )
                } else {
                    null
                }
            },
        )
    }

    private fun revertStory(s: Session, h: Hints): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Gate(
                t.shell("git restore ${h.file}", ""),
                Risk.Medium,
                reason = "Discards the uncommitted changes to ${h.file}.",
                ms = 400,
                onDeny = listOf(Beat.Say("Okay, I'll keep the changes.")),
            ),
            Beat.Say("Reverted `${h.file}` to the last commit. Everything else is untouched."),
        )
    }

    private fun explainStory(s: Session, h: Hints, question: String): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Think("Re-reading ${h.file} to answer: ${question.take(80)}", ms = 1_800),
            Beat.Use(t.read(h.file, h.excerpt), ms = 500),
            Beat.Say(h.explanation),
        )
    }

    private fun continueStory(s: Session, h: Hints): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Think("Next step for ${s.projectName}: ${h.nextStep}.", ms = 1_600),
            Beat.Gate(
                t.edit(h.file, h.diff),
                Risk.Medium,
                reason = h.nextStep.replaceFirstChar { it.uppercase() } + ".",
                ms = 900,
                onDeny = listOf(Beat.Say("Okay, I'll hold off on that change. What would you like instead?")),
            ),
            Beat.Gate(
                t.shell(h.testCommand, h.testOutput),
                Risk.Low,
                reason = "Checks the change.",
                ms = 5_000,
                onDeny = listOf(Beat.Say("Change made; tests not run.")),
            ),
            Beat.Say("Done: ${h.nextStep}. ${h.testSummary.replaceFirstChar { it.uppercase() }}."),
        )
    }

    private fun genericStory(s: Session, h: Hints, text: String): List<Beat> {
        val t = Tools(s.agent)
        val topic = oneLine(text).trimEnd('.', '!', '?').let { if (it.length > 60) it.take(57).trimEnd() + "…" else it }
        val keyword = text.split(Regex("[^A-Za-z0-9_]+")).filter { it.length >= 4 }.maxByOrNull { it.length } ?: s.projectName
        return listOf(
            Beat.Think("The user asked: \"$topic\". Looking for the relevant code first.", ms = 1_800),
            Beat.Use(t.search(keyword, h.searchOutput(keyword)), ms = 600),
            Beat.Use(t.read(h.file, h.excerpt), ms = 500),
            Beat.Say(
                """
                Got it: *$topic*.

                The relevant code is in `${h.file}`. Here's how I'd approach it:

                1. Make the change there, keeping the public API the same.
                2. Add a test next to the existing ones.
                3. Run `${h.testCommand}` to check nothing else moved.

                Should I go ahead?
                """.trimIndent(),
            ),
            Beat.Expect { reply -> if (affirmative(reply)) continueStory(s, h) else null },
        )
    }

    private fun prStory(s: Session, branch: String, title: String, number: Int): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.Gate(
                t.shell("git push -u origin $branch", "branch '$branch' set up to track 'origin/$branch'."),
                Risk.Medium,
                reason = "Pushes the branch so the PR can be opened.",
                ms = 2_000,
                onDeny = listOf(Beat.Say("Okay, nothing pushed.")),
            ),
            Beat.Use(
                t.mcp(
                    "mcp__github__create_pull_request",
                    "github · create pull request",
                    "{\n  \"title\": \"$title\",\n  \"head\": \"$branch\",\n  \"base\": \"main\"\n}",
                    "Created pull request #$number: https://github.com/alex/${s.projectName}/pull/$number",
                ),
                ms = 2_400,
            ),
            Beat.Say("Opened [#$number](https://github.com/alex/${s.projectName}/pull/$number): *$title*."),
        )
    }

    // ------------------------------------------------------------------------------- new sessions

    /** The first turn of a session started from the phone. */
    fun opening(s: Session, prompt: String): List<Beat> {
        val h = hints(s.projectName)
        val t = Tools(s.agent)
        val w = words(prompt)
        if (s.agent == Agent.Claude && s.mode == "plan") return planningOpening(s, h, prompt)
        if (s.agent == Agent.Claude && s.ultracode == true) return ultracodeTurn(s, h, prompt)
        val explore = listOf(
            Beat.Think("Getting oriented in ${s.projectName} before changing anything.", ms = 1_800),
            Beat.Use(t.search(h.searchTerm, h.searchOutput(h.searchTerm)), ms = 700),
            Beat.Use(t.read(h.file, h.excerpt), ms = 500),
        )
        return when {
            listOf("explain", "summarize", "summary", "review", "what", "how", "why").any { it in w } ->
                explore + Beat.Say(h.explanation)
            listOf("test", "tests").any { it in w } && listOf("add", "write", "cover").any { it in w } ->
                explore + listOf(
                    Beat.Say("I'll add tests around `${h.file}` first, then run the suite."),
                    Beat.Gate(t.edit(h.testFile, h.testDiff), Risk.Medium, reason = "Adds tests.", ms = 900, onDeny = listOf(Beat.Say("Okay, no new tests then. Tell me what you'd like covered instead."))),
                    Beat.Gate(t.shell(h.testCommand, h.testOutput), Risk.Low, reason = "Runs the tests.", ms = 5_000, onDeny = listOf(Beat.Say("Tests written but not run."))),
                    Beat.Say("Added tests in `${h.testFile}`. ${h.testSummary.replaceFirstChar { it.uppercase() }}."),
                )
            else -> explore + listOf(
                Beat.Say("Here's the plan: ${h.nextStep}, then run the tests. Small and reversible."),
                Beat.Gate(t.edit(h.file, h.diff), Risk.Medium, reason = h.nextStep.replaceFirstChar { it.uppercase() } + ".", ms = 900, onDeny = listOf(Beat.Say("Okay, I won't edit `${h.file}`. Want me to propose the change as a diff instead?"))),
                Beat.Gate(t.shell(h.testCommand, h.testOutput), Risk.Low, reason = "Checks the change.", ms = 5_000, onDeny = listOf(Beat.Say("Changed, but tests not run."))),
                Beat.Say("Done. ${h.nextStep.replaceFirstChar { it.uppercase() }}, and ${h.testSummary}. Want me to commit it?"),
                Beat.Expect { reply -> if (affirmative(reply) || "commit" in words(reply)) commitStory(s, h) else null },
            )
        }
    }

    private fun planningOpening(s: Session, h: Hints, prompt: String): List<Beat> {
        val t = Tools(s.agent)
        val goal = oneLine(prompt).trimEnd('.').let { if (it.length > 90) it.take(87).trimEnd() + "…" else it }
        val plan = """
            # Plan

            **Goal:** $goal

            1. Read `${h.file}` and its callers to map the current behaviour.
            2. ${h.nextStep.replaceFirstChar { it.uppercase() }}.
            3. Add tests in `${h.testFile}`.
            4. Run `${h.testCommand}`.
        """.trimIndent()
        return listOf(
            Beat.Think("Plan mode: reading only, then proposing a plan.", ms = 1_600),
            Beat.Use(t.search(h.searchTerm, h.searchOutput(h.searchTerm)), ms = 700),
            Beat.Use(t.read(h.file, h.excerpt), ms = 500),
            Beat.Ask(
                spec = AskSpec(
                    kind = ApprovalKind.Plan,
                    title = "Approve plan",
                    summary = goal,
                    detail = plan,
                    risk = Risk.Low,
                    decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                    alwaysLabel = "Approve and switch to Auto-edit",
                    waitingFor = "plan approval",
                ),
                tool = t.plan("Plan", plan),
                toolMs = 300,
            ) { a ->
                val implement = listOf(
                    Beat.Gate(t.edit(h.file, h.diff), Risk.Medium, reason = h.nextStep.replaceFirstChar { it.uppercase() } + ".", ms = 900, onDeny = listOf(Beat.Say("Okay, stopping before any edits."))),
                    Beat.Gate(t.shell(h.testCommand, h.testOutput), Risk.Low, reason = "Checks the change.", ms = 5_000, onDeny = listOf(Beat.Say("Edited, not tested."))),
                    Beat.Say("Plan carried out: ${h.nextStep}, and ${h.testSummary}."),
                )
                when (a.decision) {
                    Decision.ALLOW_ALWAYS -> Branch.Replace(listOf(Beat.Mode("acceptEdits", "Plan approved · Auto-edit is on")) + implement)
                    Decision.ALLOW -> Branch.Replace(listOf(Beat.Mode("default", "Plan approved · Claude will ask before edits")) + implement)
                    else -> Branch.Replace(listOf(Beat.Say("Okay, back to planning. What should change?")))
                }
            },
        )
    }


    // ------------------------------------------------------------------------------- ultracode

    /** The seeded Ultracode session: its workflow plays to the end, then Claude reports. */
    fun ultracodeContinuation(s: Session, seeded: SeededWorkflow): List<Beat> = listOf(
        Beat.Orchestrate(seeded.script, seeded.title, itemId = seeded.itemId, fromMs = seeded.elapsedMs, startedAt = seeded.startedAt),
        Beat.Say(
            """
            Storefront is on the design tokens now:

            - **214 colors** and **38 spacing values** in 61 files became references to 23 tokens.
            - Checkout, account and the shared components were migrated in parallel, so no file was touched twice.
            - Visual check: **48 of 50** screenshots match. The other two differ by under 1% (font anti-aliasing in the order badge).

            Want me to open a PR from `${s.gitBranch ?: "chore/design-tokens"}`?
            """.trimIndent(),
        ),
        Beat.Expect { text ->
            if (affirmative(text) || "pr" in words(text)) {
                prStory(s, s.gitBranch ?: "chore/design-tokens", "Move storefront to design tokens", 212)
            } else {
                null
            }
        },
    )

    /** A turn with Ultracode on: Claude splits the work across a small workflow of sub-agents. */
    private fun ultracodeTurn(s: Session, h: Hints, text: String): List<Beat> {
        val goal = oneLine(text).trimEnd('.', '!', '?').ifEmpty { h.nextStep }
        val script = DemoWorkflows.forTask(goal, h.file, h.testFile, h.testCommand, h.searchTerm)
        return listOf(
            Beat.Think("This splits cleanly: explore the code and tests, change both in parallel, then run the suite.", ms = 1_600),
            Beat.Say("Running this as a workflow: two agents explore, two make the change and add tests, one runs `${h.testCommand}`."),
            Beat.Orchestrate(script, "Workflow: ${script.name}"),
            Beat.Say("Workflow done: ${script.summary} ${h.testSummary.replaceFirstChar { it.uppercase() }}."),
        )
    }

    // ------------------------------------------------------------------------------- fan-out

    /**
     * One run of a fan-out started from the phone (PROTOCOL §6). The same task goes differently depending on [outcome]:
     * a quick minimal change, a steady one, a thorough one, or one that fails its tests.
     */
    fun fanOutRun(s: Session, prompt: String, outcome: RunOutcome): List<Beat> {
        val h = hints(s.projectName)
        val t = Tools(s.agent)
        val goal = oneLine(prompt.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()).trimEnd('.').ifEmpty { h.nextStep }
        val test = Beat.Gate(t.shell(h.testCommand, h.testOutput), Risk.Low, reason = "Runs the tests.", ms = 5_000, onDeny = listOf(Beat.Say("Changed, but not tested.")))
        val noEdit = listOf(Beat.Say("Okay, no changes in this run."))
        return when (outcome) {
            RunOutcome.Quick -> listOf(
                Beat.Think("Smallest change that does it: ${h.nextStep}.", ms = 1_200),
                Beat.Use(t.search(h.searchTerm, h.searchOutput(h.searchTerm)), ms = 600),
                Beat.Gate(t.edit(h.file, h.diff), Risk.Medium, reason = "One focused change.", ms = 800, onDeny = noEdit),
                test,
                Beat.Say("Done: ${h.nextStep}. ${DiffStats.of(h.diff).describe()}; ${h.testSummary}."),
            )
            RunOutcome.Steady -> listOf(
                Beat.Think("Reading the code around `${h.file}` before changing it.", ms = 2_000),
                Beat.Use(t.search(h.searchTerm, h.searchOutput(h.searchTerm)), ms = 700),
                Beat.Use(t.read(h.file, h.excerpt), ms = 500),
                Beat.Pause(9_000),
                Beat.Gate(t.edit(h.file, h.diff), Risk.Medium, reason = h.nextStep.replaceFirstChar { it.uppercase() } + ".", ms = 900, onDeny = noEdit),
                Beat.Gate(t.edit(h.testFile, h.testDiff), Risk.Medium, reason = "Covers the change with a test.", ms = 900, onDeny = noEdit),
                test,
                Beat.Say("Done: ${h.nextStep}, with a test. ${(DiffStats.of(h.diff) + DiffStats.of(h.testDiff)).describe()}; ${h.testSummary}."),
            )
            RunOutcome.Thorough -> {
                val notes = changelogDiff(goal)
                listOf(
                    Beat.Think("Mapping every caller first, so the change is complete rather than quick.", ms = 2_400),
                    Beat.Use(t.search(h.searchTerm, h.searchOutput(h.searchTerm)), ms = 700),
                    Beat.Use(
                        t.task(
                            "Find every caller of ${h.searchTerm}",
                            "List every place that depends on ${h.searchTerm} and what each expects.",
                            "4 callers, all in ${h.file.substringBeforeLast('/')}; none depend on the current edge-case behaviour.",
                            subAgentRun("Find every caller of ${h.searchTerm}", label = "Explore", activity = "Grep \"${h.searchTerm}\"", tokens = 17_200),
                        ),
                        ms = 18_000,
                    ),
                    Beat.Use(t.read(h.file, h.excerpt), ms = 500),
                    Beat.Pause(12_000),
                    Beat.Gate(t.edit(h.file, h.diff), Risk.Medium, reason = h.nextStep.replaceFirstChar { it.uppercase() } + ".", ms = 900, onDeny = noEdit),
                    Beat.Gate(t.edit(h.testFile, h.testDiff), Risk.Medium, reason = "Covers the change with tests.", ms = 900, onDeny = noEdit),
                    Beat.Gate(t.edit("CHANGELOG.md", notes), Risk.Medium, reason = "Notes the change for the release.", ms = 600, onDeny = noEdit),
                    Beat.Pause(6_000),
                    test,
                    Beat.Say(
                        """
                        Done, end to end: ${h.nextStep}.

                        - Checked all 4 callers first; none rely on the old behaviour.
                        - Added tests in `${h.testFile}` and a changelog entry.

                        ${(DiffStats.of(h.diff) + DiffStats.of(h.testDiff) + DiffStats.of(notes)).describe()}; ${h.testSummary}.
                        """.trimIndent(),
                    ),
                )
            }
            RunOutcome.Fails -> {
                val failing = t.shell(h.testCommand, failingTests(h, 2), exit = 1)
                listOf(
                    Beat.Think("Trying a broader rewrite of `${h.file}` instead of a patch.", ms = 1_600),
                    Beat.Use(t.read(h.file, h.excerpt), ms = 500),
                    Beat.Gate(t.edit(h.file, rewriteDiff(h)), Risk.Medium, reason = "Rewrites the function in one go.", ms = 900, onDeny = noEdit),
                    Beat.Gate(failing, Risk.Low, reason = "Runs the tests.", ms = 5_000, onDeny = listOf(Beat.Say("Okay, stopping here."))),
                    Beat.Think("Two tests fail: the rewrite changed an edge case. Restoring that branch should fix both.", ms = 2_000),
                    Beat.Pause(8_000),
                    Beat.Gate(t.edit(h.file, fixAttemptDiff(h)), Risk.Medium, reason = "Restores the edge case.", ms = 900, onDeny = noEdit),
                    Beat.Gate(t.shell(h.testCommand, failingTests(h, 1), exit = 1), Risk.Low, reason = "Runs the tests again.", ms = 5_000, onDeny = listOf(Beat.Say("Okay, stopping here."))),
                    Beat.Fail("Reached the turn limit with 1 test still failing in ${h.testFile}."),
                )
            }
        }
    }

    /** "Merge your branch": the winner of a fan-out merges its worktree branch into the base branch. */
    private fun mergeStory(s: Session): List<Beat> {
        val t = Tools(s.agent)
        val wt = s.worktree ?: return emptyList()
        val base = wt.baseBranch ?: "main"
        return listOf(
            Beat.Use(t.shell("git status --short", ""), ms = 300),
            Beat.Gate(
                t.shell(
                    "git -C ${wt.repoPath} merge --no-ff ${wt.branch}",
                    "Merge made by the 'ort' strategy.\n ${wt.branch} -> $base",
                ),
                Risk.Medium,
                reason = "Merges this run's branch into $base.",
                ms = 1_500,
                onDeny = listOf(Beat.Say("Okay, nothing merged. The branch `${wt.branch}` is still there.")),
            ),
            Beat.Say("Merged `${wt.branch}` into `$base`. This worktree isn't needed anymore; you can discard it from Baton."),
        )
    }

    /** An observed session answers a note sent from Baton. */
    fun nudgeReply(note: String): List<Beat> = listOf(
        Beat.Say("Got your note from Baton: \"${oneLine(note).take(80)}\". I'll keep that in mind from here on."),
    )

    private fun changelogDiff(goal: String): String = """
        --- a/CHANGELOG.md
        +++ b/CHANGELOG.md
        @@ -1,2 +1,4 @@
         ## Unreleased
         
        +- ${goal.replaceFirstChar { it.uppercase() }}.
        +
    """.trimIndent()

    private fun rewriteDiff(h: Hints): String {
        val lines = h.excerpt.lines().filter { it.isNotBlank() }.take(3)
        return buildString {
            append("--- a/${h.file}\n+++ b/${h.file}\n")
            append("@@ -1,${lines.size} +1,${lines.size + 2} @@\n")
            lines.forEach { append('-').append(it).append('\n') }
            append("+// Rewritten: ${h.nextStep}\n")
            lines.forEach { append('+').append(it.trimEnd()).append('\n') }
            append("+// Edge cases are handled by the caller now.")
        }
    }

    private fun fixAttemptDiff(h: Hints): String = """
        --- a/${h.file}
        +++ b/${h.file}
        @@ -1,1 +1,2 @@
        -// Edge cases are handled by the caller now.
        +// Edge cases: an empty input keeps the old behaviour.
        +// TODO: ordering of equal items still differs from before.
    """.trimIndent()

    private fun failingTests(h: Hints, failing: Int): String = buildString {
        append("FAIL ${h.testFile}\n")
        append("  ✕ keeps the existing behaviour for equal items\n")
        if (failing > 1) append("  ✕ handles an empty input\n")
        append("\nTests: $failing failed, ${48 - failing} passed, 48 total")
    }

    // ------------------------------------------------------------------------------- ambient

    /** A turn typed in the terminal of the observed CLI session (round-robin variants). */
    fun terminalTurn(n: Int, s: Session): List<Beat> {
        val t = Tools(s.agent)
        return when (n % 3) {
            0 -> listOf(
                Beat.UserAtComputer("build it and make sure nothing broke"),
                Beat.Ask(
                    spec = AskSpec(
                        kind = ApprovalKind.Command,
                        title = "Run command",
                        summary = "npm run build",
                        detail = "npm run build\n\n# Build the site to check the new copy renders",
                        reason = "Build the site to check the new copy renders.",
                        risk = Risk.Medium,
                        decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                        alwaysLabel = "Always allow Bash(npm run:*) in landing",
                        source = ApprovalSource.Hook,
                        waitingFor = "permission prompt in Terminal",
                    ),
                    tool = t.shell(
                        "npm run build",
                        """
                        > landing@1.3.0 build
                        > astro build

                        building client (vite)
                        ✓ 24 page(s) built in 3.12s
                        Complete!
                        """.trimIndent(),
                    ),
                    toolMs = 4_000,
                    localAfterMs = 150_000,
                ) { a ->
                    if (a.allowed) Branch.Continue else Branch.Replace(listOf(Beat.Say("Skipped the build. The copy changes are in place; run `npm run build` when you want to check.")))
                },
                Beat.Say("Build passes: 24 pages, no broken MDX. The new FAQ renders fine on mobile widths too."),
            )
            1 -> listOf(
                Beat.UserAtComputer("tighten the hero headline, 8 words max"),
                Beat.Use(t.read("src/content/hero.mdx", "# Baton lets you monitor and control all of your coding agent sessions from your phone"), ms = 400),
                Beat.Use(
                    t.edit(
                        "src/content/hero.mdx",
                        """
                        --- a/src/content/hero.mdx
                        +++ b/src/content/hero.mdx
                        @@ -1 +1 @@
                        -# Baton lets you monitor and control all of your coding agent sessions from your phone
                        +# Every coding agent, in your pocket.
                        """.trimIndent(),
                    ),
                    ms = 700,
                ),
                Beat.Say("New headline: **Every coding agent, in your pocket.** Six words. The old line moves into the subheading so nothing's lost."),
            )
            else -> listOf(
                Beat.UserAtComputer("check the links on the site"),
                Beat.Ask(
                    spec = AskSpec(
                        kind = ApprovalKind.Command,
                        title = "Run command",
                        summary = "npx linkinator dist --recurse --silent",
                        detail = "npx linkinator dist --recurse --silent",
                        reason = "Crawl the built site for broken links.",
                        risk = Risk.Low,
                        decisions = listOf(Decision.ALLOW, Decision.ALLOW_ALWAYS, Decision.DENY),
                        alwaysLabel = "Always allow Bash(npx linkinator:*) in landing",
                        source = ApprovalSource.Hook,
                        waitingFor = "permission prompt in Terminal",
                    ),
                    tool = t.shell(
                        "npx linkinator dist --recurse --silent",
                        """
                        [404] https://docs.baton.dev/pairing-troubleshooting
                        Scanned 212 links, 1 broken.
                        """.trimIndent(),
                        exit = 1,
                    ),
                    toolMs = 6_000,
                    localAfterMs = 150_000,
                ) { a ->
                    if (a.allowed) Branch.Continue else Branch.Replace(listOf(Beat.Say("Okay, skipping the link check.")))
                },
                Beat.Use(
                    t.edit(
                        "src/content/pricing-faq.mdx",
                        """
                        --- a/src/content/pricing-faq.mdx
                        +++ b/src/content/pricing-faq.mdx
                        @@ -9 +9 @@
                        -[Pairing help](https://docs.baton.dev/pairing-troubleshooting)
                        +[Pairing help](https://docs.baton.dev/pairing#troubleshooting)
                        """.trimIndent(),
                    ),
                    ms = 600,
                ),
                Beat.Say("One broken link out of 212: the pairing help page moved. Fixed it to point at `/pairing#troubleshooting`."),
            )
        }
    }

    /** A short turn in the view-only desktop session. */
    fun desktopTurn(n: Int, s: Session): List<Beat> {
        val t = Tools(s.agent)
        return if (n % 2 == 0) {
            listOf(
                Beat.UserAtComputer("add a line about hiring to the brief"),
                Beat.Use(
                    t.edit(
                        "roadmap/q1-brief.md",
                        """
                        --- a/roadmap/q1-brief.md
                        +++ b/roadmap/q1-brief.md
                        @@ -12,3 +12,6 @@
                         - Team workspaces: design only, build in FQ2
                        +
                        +## Team
                        +- Hiring one Android engineer and one designer this quarter
                        """.trimIndent(),
                    ),
                    ms = 700,
                ),
                Beat.Say("Added a short *Team* section: one Android engineer and one designer this quarter."),
            )
        } else {
            listOf(
                Beat.UserAtComputer("what are the risks we should call out?"),
                Beat.Think("Looking for dependencies and assumptions in the roadmap that could slip.", ms = 1_800),
                Beat.Say(
                    """
                    Three risks worth calling out:

                    1. **Lock-screen approvals** depend on Android 16 adoption; older phones fall back to opening the app.
                    2. **1,000 weekly pairs** assumes the Codex integration ships in February.
                    3. **Team workspaces** need a server component, which the current design avoids on purpose.
                    """.trimIndent(),
                ),
            )
        }
    }

    /** A Codex session started in a terminal on a computer with the shared server on (fully controllable). */
    fun terminalCodexOpening(s: Session): List<Beat> {
        val t = Tools(s.agent)
        return listOf(
            Beat.UserAtComputer("bump node to 22 in the CI images"),
            Beat.Use(t.shell("rg -n \"node:20\" templates images", "images/ci.Dockerfile:1:FROM node:20-bookworm-slim\ntemplates/node.yml:7:          node-version: 20"), ms = 400),
            Beat.Use(
                t.edit(
                    "images/ci.Dockerfile",
                    """
                    --- a/images/ci.Dockerfile
                    +++ b/images/ci.Dockerfile
                    @@ -1 +1 @@
                    -FROM node:20-bookworm-slim
                    +FROM node:22-bookworm-slim
                    """.trimIndent(),
                ),
                ms = 600,
            ),
            Beat.Use(
                t.shell(
                    "docker build -f images/ci.Dockerfile -t ci-node:22 .",
                    """
                    [+] Building 41.2s (9/9) FINISHED
                     => [1/4] FROM docker.io/library/node:22-bookworm-slim
                     => [4/4] RUN npm ci --omit=dev
                     => exporting to image
                    """.trimIndent(),
                ),
                ms = 8_000,
            ),
            Beat.Say("CI image now uses **Node 22** and builds cleanly. `templates/node.yml` already says 22, so only the Dockerfile changed."),
        )
    }

    // ------------------------------------------------------------------------------- helpers

    private data class Hints(
        val file: String,
        val excerpt: String,
        val diff: String,
        val nextStep: String,
        val testCommand: String,
        val testOutput: String,
        val testSummary: String,
        val testFile: String,
        val testDiff: String,
        val searchTerm: String,
        val statusOutput: String,
        val commitMessage: String,
        val explanation: String,
    ) {
        fun searchOutput(term: String): String =
            "$file:12:  // $term\n$testFile:4:describe(\"$term\", () => {"
    }

    private fun hints(project: String): Hints = when (project) {
        "baton" -> Hints(
            file = "app/src/main/java/com/homycdev/baton/system/EventNotifier.kt",
            excerpt = """
                private fun onNotice(event: RepoEvent.NoticeReceived) {
                    val notice = event.notice
                    if (sessionId != null && ForegroundState.isWatching(event.machineId, sessionId)) return
                    if (visible || !BatonNotifications.canPost(context)) return
            """.trimIndent(),
            diff = """
                --- a/app/src/main/java/com/homycdev/baton/system/EventNotifier.kt
                +++ b/app/src/main/java/com/homycdev/baton/system/EventNotifier.kt
                @@ -201,6 +201,8 @@ internal class EventNotifier(
                     private fun onNotice(event: RepoEvent.NoticeReceived) {
                         val notice = event.notice
                +        // Muted sessions never notify; their notices still land in the Inbox.
                +        if (event.notice.sessionId in mutedSessions) return
            """.trimIndent(),
            nextStep = "skip notifications for muted sessions",
            testCommand = "./gradlew :app:testDebugUnitTest",
            testOutput = """
                > Task :app:testDebugUnitTest

                BUILD SUCCESSFUL in 14s
                61 tests completed, 0 failed
            """.trimIndent(),
            testSummary = "61 tests pass",
            testFile = "app/src/test/java/com/homycdev/baton/system/EventNotifierTest.kt",
            testDiff = """
                --- a/app/src/test/java/com/homycdev/baton/system/EventNotifierTest.kt
                +++ b/app/src/test/java/com/homycdev/baton/system/EventNotifierTest.kt
                @@ -40,3 +40,9 @@ class EventNotifierTest {
                +    @Test
                +    fun mutedSessionsDoNotNotify() {
                +        notifier.mute("s1")
                +        notifier.onNotice(turnComplete(sessionId = "s1"))
                +        assertEquals(0, posted.size)
                +    }
            """.trimIndent(),
            searchTerm = "onNotice",
            statusOutput = " M app/src/main/java/com/homycdev/baton/system/EventNotifier.kt\n M app/src/test/java/com/homycdev/baton/system/EventNotifierTest.kt",
            commitMessage = "Skip notifications for muted sessions",
            explanation = """
                Here's how a notice becomes a notification:

                1. The bridge sends a `notice` event (turn finished, failed, needs input).
                2. `EventNotifier.onNotice` drops it if you're **watching that session** or Baton is **on screen**; the app's own haptic covers that case.
                3. Otherwise it goes to the matching channel: *Finished turns*, *Errors* or *Approvals*, each with its own vibration.

                ```kotlin
                if (visible || !BatonNotifications.canPost(context)) return
                ```

                Approvals are separate: they mirror the pending list, so answering one anywhere removes the notification everywhere.
            """.trimIndent(),
        )
        "storefront" -> Hints(
            file = "src/middleware/auth.ts",
            excerpt = """
                export function requireSession(req: Request, res: Response, next: NextFunction) {
                  const [scheme, token] = (req.headers.authorization ?? "").split(" ");
                  if (scheme !== "Bearer" || !token) {
                    return res.status(401).json({ error: "missing_token" });
                  }
            """.trimIndent(),
            diff = """
                --- a/src/middleware/auth.ts
                +++ b/src/middleware/auth.ts
                @@ -9,6 +9,7 @@ export function requireSession(req: Request, res: Response, next: NextFunction) {
                   try {
                     req.user = verifyToken(token, { clockTolerance: CLOCK_TOLERANCE_S });
                +    res.setHeader("Cache-Control", "no-store");
                     next();
            """.trimIndent(),
            nextStep = "mark authenticated responses as no-store",
            testCommand = "npm test",
            testOutput = """
                 Test Files  23 passed (23)
                      Tests  214 passed (214)
                   Duration  8.41s
            """.trimIndent(),
            testSummary = "214 tests pass",
            testFile = "test/middleware/auth.test.ts",
            testDiff = """
                --- a/test/middleware/auth.test.ts
                +++ b/test/middleware/auth.test.ts
                @@ -44,3 +44,8 @@ describe("requireSession", () => {
                +  it("marks authenticated responses as no-store", async () => {
                +    const res = await request(app).get("/me").set("Authorization", "Bearer " + freshToken());
                +    expect(res.headers["cache-control"]).toBe("no-store");
                +  });
            """.trimIndent(),
            searchTerm = "requireSession",
            statusOutput = " M src/middleware/auth.ts\n M test/middleware/auth.test.ts",
            commitMessage = "Harden auth middleware",
            explanation = """
                The middleware now does three things, in order:

                1. **Requires `Bearer`.** Anything else gets `401 missing_token`.
                2. **Verifies with 30 s of skew.** Enough for phones with slightly-off clocks, not enough to replay an expired token.
                3. **Returns a generic error.** The verifier's message (like `jwt expired`) stays in the server log.

                ```ts
                req.user = verifyToken(token, { clockTolerance: CLOCK_TOLERANCE_S });
                ```
            """.trimIndent(),
        )
        "billing-svc" -> Hints(
            file = "src/workflows/invoiceReminders.ts",
            excerpt = """
                export async function invoiceReminders(): Promise<void> {
                  for (const invoice of await findDueInvoices({ withinDays: 3 })) {
                    await sendReminder(invoice.id);
                    await sleep("200 ms");
                  }
                }
            """.trimIndent(),
            diff = """
                --- a/src/workflows/invoiceReminders.ts
                +++ b/src/workflows/invoiceReminders.ts
                @@ -10,6 +10,8 @@ export async function invoiceReminders(): Promise<void> {
                   for (const invoice of await findDueInvoices({ withinDays: 3 })) {
                +    // Skip customers who opted out since the invoice was issued.
                +    if (await isOptedOut(invoice.customerId)) continue;
                     await sendReminder(invoice.id);
            """.trimIndent(),
            nextStep = "skip customers who opted out of reminders",
            testCommand = "npx vitest run",
            testOutput = """
                 Test Files  31 passed (31)
                      Tests  288 passed (288)
                   Duration  12.07s
            """.trimIndent(),
            testSummary = "288 tests pass",
            testFile = "test/workflows/invoiceReminders.test.ts",
            testDiff = """
                --- a/test/workflows/invoiceReminders.test.ts
                +++ b/test/workflows/invoiceReminders.test.ts
                @@ -30,3 +30,8 @@ describe("invoiceReminders", () => {
                +  it("skips customers who opted out", async () => {
                +    optOut("cus_42");
                +    await runWorkflow(invoiceReminders);
                +    expect(mailer.sent).not.toContainEqual(expect.objectContaining({ to: "cus_42" }));
                +  });
            """.trimIndent(),
            searchTerm = "sendReminder",
            statusOutput = " M src/workflows/invoiceReminders.ts\n M test/workflows/invoiceReminders.test.ts",
            commitMessage = "Port invoice reminders to Temporal",
            explanation = """
                The reminder job is now a **Temporal workflow** instead of a cron callback:

                - The **workflow** decides *what* to do and must be deterministic (no direct I/O, no `Date.now()`).
                - **Activities** do the I/O (database, mailer) and are retried up to 5 times.
                - `sleep("200 ms")` is durable: if the worker restarts mid-run, it resumes where it left off without sending duplicates.

                The cron path stays behind `FLAG_TEMPORAL_INVOICE_REMINDERS` until you switch over.
            """.trimIndent(),
        )
        "infra" -> Hints(
            file = "k8s/staging/api.yaml",
            excerpt = """
                spec:
                  replicas: 3
                  template:
                    spec:
                      dnsConfig:
                        options:
                          - name: ndots
                            value: "2"
            """.trimIndent(),
            diff = """
                --- a/k8s/staging/api.yaml
                +++ b/k8s/staging/api.yaml
                @@ -18,6 +18,8 @@ spec:
                       dnsConfig:
                         options:
                           - name: ndots
                             value: "2"
                +          - name: single-request-reopen
                +          - name: timeout
                +            value: "2"
            """.trimIndent(),
            nextStep = "shorten DNS timeouts for the api pods",
            testCommand = "kubectl diff -f k8s/staging/api.yaml",
            testOutput = """
                diff -u -N /tmp/LIVE-1203/apps.v1.Deployment.staging.api /tmp/MERGED-1203/apps.v1.Deployment.staging.api
                +          - name: single-request-reopen
                +          - name: timeout
                +            value: "2"
            """.trimIndent(),
            testSummary = "the diff against staging shows only the DNS options",
            testFile = "k8s/staging/api.test.yaml",
            testDiff = """
                --- a/k8s/staging/api.test.yaml
                +++ b/k8s/staging/api.test.yaml
                @@ -1,2 +1,6 @@
                +- it: sets a 2 s DNS timeout
                +  asserts:
                +    - contains:
                +        path: spec.template.spec.dnsConfig.options
                +        content: { name: timeout, value: "2" }
            """.trimIndent(),
            searchTerm = "dnsConfig",
            statusOutput = " M k8s/staging/api.yaml",
            commitMessage = "Shorten DNS timeouts for api pods",
            explanation = """
                Why the 502s happened, in one picture:

                1. CoreDNS was upgraded at 09:12.
                2. Pods started **before** that kept resolving through the old upstream, which no longer answers.
                3. Each failed lookup waits 5 s, longer than the load balancer's timeout, so the request becomes a **502**.

                Restarting the pods fixes it now; shorter DNS timeouts make it fail fast if it ever happens again.
            """.trimIndent(),
        )
        "landing" -> Hints(
            file = "src/content/pricing-faq.mdx",
            excerpt = """
                ### Does my code leave my computer?
                No. Your phone talks straight to your computer; there's no Baton server in between.
            """.trimIndent(),
            diff = """
                --- a/src/content/pricing-faq.mdx
                +++ b/src/content/pricing-faq.mdx
                @@ -5,0 +6,2 @@
                +### Does it work with Codex?
                +Yes. Claude Code and Codex sessions show up side by side.
            """.trimIndent(),
            nextStep = "add a Codex question to the FAQ",
            testCommand = "npm run build",
            testOutput = "✓ 24 page(s) built in 3.04s\nComplete!",
            testSummary = "the site builds cleanly",
            testFile = "src/content/pricing-faq.test.ts",
            testDiff = """
                --- a/src/content/pricing-faq.test.ts
                +++ b/src/content/pricing-faq.test.ts
                @@ -1,1 +1,4 @@
                +test("every FAQ answer is under 40 words", () => {
                +  for (const a of answers()) expect(words(a)).toBeLessThan(40);
                +});
            """.trimIndent(),
            searchTerm = "FAQ",
            statusOutput = " M src/content/pricing-faq.mdx",
            commitMessage = "Friendlier onboarding and FAQ copy",
            explanation = "The copy follows three rules: lead with what the reader gets, keep each line under 12 words, and avoid words like *utilize* or *execute*. The FAQ answers the worry first (\"No, your code stays on your computer\"), then explains.",
        )
        else -> Hints(
            file = "README.md",
            excerpt = "# $project\n\nSetup: `make setup`. Tests: `make test`.",
            diff = """
                --- a/README.md
                +++ b/README.md
                @@ -3,1 +3,4 @@
                 Setup: `make setup`. Tests: `make test`.
                +
                +## Troubleshooting
                +- Run `make doctor` if setup fails.
            """.trimIndent(),
            nextStep = "add a troubleshooting section to the README",
            testCommand = "make test",
            testOutput = "ok   ./... 2.114s\nPASS",
            testSummary = "tests pass",
            testFile = "tests/smoke_test.sh",
            testDiff = """
                --- a/tests/smoke_test.sh
                +++ b/tests/smoke_test.sh
                @@ -1,1 +1,3 @@
                +make doctor >/dev/null || fail "doctor failed"
            """.trimIndent(),
            searchTerm = "TODO",
            statusOutput = " M README.md",
            commitMessage = "Add troubleshooting notes",
            explanation = "This project is small: setup lives in the `Makefile`, the code in `src/`, and `make test` runs everything. The README is the best entry point; I'd start there.",
        )
    }
}

private val AFFIRMATIVE = setOf(
    "yes", "yep", "yeah", "sure", "ok", "okay", "go", "do", "please", "sounds", "great", "perfect", "ship", "lgtm",
)

/** How a demo fan-out run goes: one quick, one steady, one thorough, one that fails its tests. */
internal enum class RunOutcome { Quick, Steady, Thorough, Fails }

/**
 * The outcome of run [index] of [size] (PROTOCOL §6 group): in any group of two or more, one run fails and one is the
 * quickest; a third is thorough (slowest, biggest change); further runs are steady.
 */
internal fun fanOutOutcome(index: Int, size: Int): RunOutcome {
    val pattern = when {
        size <= 1 -> listOf(RunOutcome.Steady)
        size == 2 -> listOf(RunOutcome.Quick, RunOutcome.Fails)
        else -> listOf(RunOutcome.Thorough, RunOutcome.Quick, RunOutcome.Fails)
    }
    return pattern.getOrElse(index) { RunOutcome.Steady }
}

internal operator fun DiffStat.plus(other: DiffStat): DiffStat =
    DiffStat(files + other.files, added + other.added, removed + other.removed)

/** "3 files changed, +27 −2" */
internal fun DiffStat.describe(): String =
    "$files ${if (files == 1) "file" else "files"} changed, +$added −$removed"

/** Collapses whitespace (incl. newlines) so text can be interpolated into indented templates. */
internal fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()

/** Lowercase words of a message. */
internal fun words(text: String): Set<String> =
    text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }.toSet()

/** "yes", "sure, go ahead", "do it", "ok!" … */
internal fun affirmative(text: String): Boolean {
    val w = words(text)
    if (w.isEmpty()) return false
    if ("no" in w || "don" in w || "not" in w || "stop" in w) return false
    return w.any { it in AFFIRMATIVE } || text.trim().lowercase().startsWith("go ahead")
}

/** A session title from the first prompt, the way agents name sessions. */
internal fun titleFrom(prompt: String): String {
    val first = prompt.trim().lineSequence().firstOrNull().orEmpty()
        .split(Regex("(?<=[.!?])\\s")).first()
        .replace(Regex("^(please|can you|could you|hey|hi)[,\\s]+", RegexOption.IGNORE_CASE), "")
        .trim().trimEnd('.', '!', '?')
    if (first.isEmpty()) return "New session"
    val capped = first.replaceFirstChar { it.uppercase() }
    return if (capped.length <= 48) capped else capped.take(47).substringBeforeLast(' ').trimEnd(',', ';', ':') + "…"
}
