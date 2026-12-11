package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionCapabilities
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.Usage
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.store.HistoryLimits
import com.homycdev.baton.data.store.JsonListFile
import com.homycdev.baton.data.store.PersistedHistory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DecisionLogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val day = HistoryLimits.DAY_MS
    private val now = 1_800_000_000_000L

    @After
    fun tearDown() {
        DecisionLog.resetForTest()
        io.cancel()
    }

    private val file: File get() = File(tmp.root, "history/decisions.json")

    private fun store() = PersistedHistory(JsonListFile(file, DecisionRecord.serializer()), io, minIntervalMs = 0)

    /** Attaches a fresh store (a new app start) and waits until the stored log is read. */
    private fun restart(): PersistedHistory<DecisionRecord> = runBlocking {
        DecisionLog.resetForTest()
        val store = store()
        DecisionLog.attach(store, io) { now }.join()
        store
    }

    private fun keys() = DecisionLog.records.value.map { it.key }

    @Test
    fun aRecordKeepsWhatWasAskedAndDecided() {
        val r = decisionRecord(entry("a1"), Decision.ALLOW, "phone", viaNotification = true, at = 42)
        assertEquals("m1/a1", r.key)
        assertEquals(ApprovalKind.Command, r.kind)
        assertEquals("kubectl delete pod -l app=api", r.summary)
        assertEquals(Risk.High, r.risk)
        assertEquals("infra", r.session?.projectName)
        assertTrue(r.viaNotification)
        assertEquals(42L, r.at)
    }

    @Test
    fun aRecordKeepsOnlyWhatNamesItsSession() {
        val full = Session(
            id = "s1", title = "Fix the pods", cwd = "/Users/me/infra", projectName = "infra", status = SessionStatus.Running,
            lastActivity = "kubectl get pods", usage = Usage(costUsd = 1.5), capabilities = SessionCapabilities(send = true),
            resumeCommand = "claude --resume s1",
        )
        val r = decisionRecord(entry("a1").copy(session = full), Decision.ALLOW, "phone", false, 1)
        assertEquals(Session(id = "s1", title = "Fix the pods", cwd = "/Users/me/infra", projectName = "infra"), r.session)
    }

    @Test
    fun anAlwaysAnswerKeepsTheBridgesWordsForItsRule() {
        val label = "Allow edits for this session"
        val withLabel = entry("a1").let { it.copy(approval = it.approval.copy(alwaysLabel = label)) }
        assertEquals(label, decisionRecord(withLabel, Decision.ALLOW_ALWAYS, "phone", false, 1).alwaysLabel)
        // Only an "always" answer needs it.
        assertEquals(null, decisionRecord(withLabel, Decision.ALLOW, "phone", false, 1).alwaysLabel)
    }

    @Test
    fun theRuleScopeSurvivesARestart() = runBlocking {
        val store = restart()
        val withLabel = entry("a1").let { it.copy(approval = it.approval.copy(alwaysLabel = "Allow for this session")) }
        DecisionLog.record(withLabel, Decision.ALLOW_ALWAYS, "phone", at = now - 1_000)
        store.flush()
        restart()
        assertEquals("Allow for this session", DecisionLog.records.value.single().alwaysLabel)
    }

    @Test
    fun onlyThePhoneAnswersFromNotifications() {
        assertFalse(decisionRecord(entry("a1"), Decision.ALLOW, "local", viaNotification = true, at = 1).viaNotification)
        assertFalse(decisionRecord(entry("a1"), Decision.DENY, "timeout", viaNotification = true, at = 1).viaNotification)
    }

    @Test
    fun theLogIsNewestFirstWithOneRecordPerRequestAndCapped() {
        var list = emptyList<DecisionRecord>()
        list = appendRecord(list, decisionRecord(entry("a1"), Decision.ALLOW, "phone", false, 1), limit = 3)
        list = appendRecord(list, decisionRecord(entry("a2"), Decision.DENY, "phone", false, 2), limit = 3)
        list = appendRecord(list, decisionRecord(entry("a1"), "cancelled", "cancelled", false, 3), limit = 3)
        assertEquals(listOf("m1/a1", "m1/a2"), list.map { it.key })
        assertEquals("cancelled", list.first().decision)
        list = appendRecord(list, decisionRecord(entry("a3"), Decision.ALLOW, "phone", false, 4), limit = 3)
        list = appendRecord(list, decisionRecord(entry("a4"), Decision.ALLOW, "phone", false, 5), limit = 3)
        assertEquals(listOf("m1/a4", "m1/a3", "m1/a1"), list.map { it.key })
        // Records older than 30 days before the newest one go.
        list = appendRecord(list, decisionRecord(entry("a5"), Decision.ALLOW, "phone", false, 31 * day), limit = 3)
        assertEquals(listOf("m1/a5"), list.map { it.key })
    }

    @Test
    fun notificationMarksAreUsedOnce() {
        DecisionLog.markNotificationAnswer("m1/a1", now = 1_000)
        DecisionLog.record(entry("a1"), Decision.ALLOW, "phone", at = 2_000)
        DecisionLog.record(entry("a2"), Decision.ALLOW, "phone", at = 3_000)
        val records = DecisionLog.records.value
        assertTrue(records.first { it.approvalId == "a1" }.viaNotification)
        assertFalse(records.first { it.approvalId == "a2" }.viaNotification)
        DecisionLog.markNotificationAnswer("m1/a5", now = 4_000)
        DecisionLog.unmarkNotificationAnswer("m1/a5")
        DecisionLog.record(entry("a5"), Decision.DENY, "phone", at = 5_000)
        assertFalse(DecisionLog.records.value.first().viaNotification)
    }

    @Test
    fun answeredRequestsSurviveARestart() = runBlocking {
        val store = restart()
        DecisionLog.markNotificationAnswer("m1/a1")
        DecisionLog.record(entry("a1"), Decision.ALLOW, "phone", at = now - 2_000)
        DecisionLog.record(entry("a2", machine = "m2"), Decision.DENY, "local", at = now - 1_000)
        store.flush()

        restart()
        assertEquals(listOf("m2/a2", "m1/a1"), keys())
        val first = DecisionLog.records.value.last()
        assertTrue(first.viaNotification)
        assertEquals("infra", first.session?.projectName)
        assertEquals(Risk.High, first.risk)
    }

    @Test
    fun requestsAnsweredWhileTheLogIsReadAreKeptToo() = runBlocking {
        JsonListFile(file, DecisionRecord.serializer()).write(listOf(decisionRecord(entry("old"), Decision.ALLOW, "phone", false, now - day)))
        DecisionLog.resetForTest()
        // Answered right at startup, before the stored log was read: neither may overwrite the other.
        DecisionLog.record(entry("early"), Decision.DENY, "phone", at = now)
        val store = store()
        DecisionLog.attach(store, io) { now }.join()
        assertEquals(listOf("m1/early", "m1/old"), keys())
        store.flush()
        restart()
        assertEquals(listOf("m1/early", "m1/old"), keys())
    }

    @Test
    fun theStoredLogIsCappedByCountAndAge() = runBlocking {
        val records = (1..1_050).map { i -> decisionRecord(entry("n$i"), Decision.ALLOW, "phone", false, now - i * 60_000L) } +
            decisionRecord(entry("ancient"), Decision.ALLOW, "phone", false, now - 31 * day)
        JsonListFile(file, DecisionRecord.serializer()).write(records)
        val store = restart()
        assertEquals(DecisionLog.LIMIT, DecisionLog.records.value.size)
        assertEquals("m1/n1", keys().first())
        assertFalse("m1/ancient" in keys())
        store.flush()
        // The file was trimmed too.
        assertEquals(DecisionLog.LIMIT, JsonListFile(file, DecisionRecord.serializer()).read().size)
    }

    @Test
    fun aDamagedLogStartsOverWithoutLosingNewAnswers() = runBlocking {
        file.parentFile!!.mkdirs()
        file.writeText("{ this is not json")
        val store = restart()
        assertTrue(DecisionLog.records.value.isEmpty())
        assertTrue(File(file.parentFile, "decisions.json.corrupt").exists())
        DecisionLog.record(entry("a1"), Decision.ALLOW, "phone", at = now)
        store.flush()
        restart()
        assertEquals(listOf("m1/a1"), keys())
    }

    @Test
    fun theDemoHasItsOwnLogThatIsNeverStored() = runBlocking {
        val store = restart()
        DecisionLog.record(entry("real"), Decision.ALLOW, "phone", at = now)
        DecisionLog.setDemo(true)
        assertTrue(DecisionLog.records.value.isEmpty())
        DecisionLog.record(entry("demo", machine = "m_demo"), Decision.DENY, "phone", at = now + 1)
        assertEquals(listOf("m_demo/demo"), keys())
        DecisionLog.setDemo(false)
        assertEquals(listOf("m1/real"), keys())
        // A new demo starts empty again.
        DecisionLog.setDemo(true)
        assertTrue(DecisionLog.records.value.isEmpty())
        DecisionLog.setDemo(false)
        store.flush()
        restart()
        assertEquals(listOf("m1/real"), keys())
    }

    @Test
    fun aForgottenComputersRecordsGoWithIt() = runBlocking {
        val store = restart()
        DecisionLog.record(entry("a1"), Decision.ALLOW, "phone", at = now - 2)
        DecisionLog.record(entry("b1", machine = "m2"), Decision.ALLOW, "phone", at = now - 1)
        DecisionLog.forgetMachine("m1")
        assertEquals(listOf("m2/b1"), keys())
        store.flush()
        restart()
        assertEquals(listOf("m2/b1"), keys())
    }

    @Test
    fun aComputerForgottenBeforeTheLogIsReadLosesItsStoredRecordsToo() = runBlocking {
        JsonListFile(file, DecisionRecord.serializer()).write(
            listOf(
                decisionRecord(entry("a1"), Decision.ALLOW, "phone", false, now - 2),
                decisionRecord(entry("b1", machine = "m2"), Decision.ALLOW, "phone", false, now - 1),
            ),
        )
        DecisionLog.resetForTest()
        DecisionLog.forgetMachine("m1")
        DecisionLog.attach(store(), io) { now }.join()
        assertEquals(listOf("m2/b1"), keys())
    }

    @Test
    fun recordsFollowARenamedComputer() = runBlocking {
        val store = restart()
        DecisionLog.record(entry("a1"), Decision.ALLOW, "phone", at = now)
        DecisionLog.renameMachine("m1", "Mac Studio")
        assertEquals("Mac Studio", DecisionLog.records.value.single().machineName)
        store.flush()
        restart()
        assertEquals("Mac Studio", DecisionLog.records.value.single().machineName)
    }

    @Test
    fun aNameLearnedBeforeTheLogIsReadAppliesToStoredRecords() = runBlocking {
        JsonListFile(file, DecisionRecord.serializer()).write(listOf(decisionRecord(entry("a1"), Decision.ALLOW, "phone", false, now)))
        DecisionLog.resetForTest()
        // Renamed while Baton wasn't running: the computers load before the log does.
        DecisionLog.renameMachine("m1", "Mac Studio")
        DecisionLog.attach(store(), io) { now }.join()
        assertEquals("Mac Studio", DecisionLog.records.value.single().machineName)
    }

    @Test
    fun clearingEmptiesTheStoredLog() = runBlocking {
        val store = restart()
        DecisionLog.record(entry("a1"), Decision.ALLOW, "phone", at = now)
        DecisionLog.clear()
        assertTrue(DecisionLog.records.value.isEmpty())
        store.flush()
        restart()
        assertTrue(DecisionLog.records.value.isEmpty())
        assertNull(DecisionLog.records.value.firstOrNull())
    }

    private fun entry(id: String, machine: String = "m1") = ApprovalEntry(
        machineId = machine,
        machineName = "devbox",
        approval = Approval(
            id = id, sessionId = "s1", kind = ApprovalKind.Command, title = "Run command",
            summary = "kubectl delete pod -l app=api", risk = Risk.High,
        ),
        session = Session(id = "s1", projectName = "infra"),
    )
}
