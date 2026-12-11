package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Approval
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionLogTest {

    @After
    fun tearDown() = DecisionLog.clear()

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

    private fun entry(id: String) = ApprovalEntry(
        machineId = "m1",
        machineName = "devbox",
        approval = Approval(
            id = id, sessionId = "s1", kind = ApprovalKind.Command, title = "Run command",
            summary = "kubectl delete pod -l app=api", risk = Risk.High,
        ),
        session = Session(id = "s1", projectName = "infra"),
    )
}
