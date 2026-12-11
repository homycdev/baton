package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DenyNoteAndFanOutTextTest {

    private fun request(decision: String, answers: Map<String, String>? = null) = RespondRequest(
        machineId = "m1",
        machineName = "Studio",
        sessionId = "s1",
        approvalId = "a1",
        decision = decision,
        answers = answers,
        title = "Claude wants to run a command",
        kind = ApprovalKind.Command,
    )

    @Test
    fun aNoteIsOfferedWhereADenialCanCarryOne() {
        assertEquals(DenyNote("Deny with note", "Tell Claude why, or what to do instead"), NotificationText.denyNote(ApprovalKind.Command, Agent.Claude))
        assertEquals("Deny with note", NotificationText.denyNote(ApprovalKind.Edit, Agent.Codex)?.label)
        assertEquals("Tell Codex why, or what to do instead", NotificationText.denyNote(ApprovalKind.Tool, Agent.Codex)?.hint)
        assertEquals("Deny with note", NotificationText.denyNote(ApprovalKind.Permissions, Agent.Claude)?.label)
        // Denying a plan keeps planning: the note is feedback.
        assertEquals(DenyNote("Give feedback", "What should Claude change?"), NotificationText.denyNote(ApprovalKind.Plan, Agent.Claude))
        // Denying a question only dismisses it.
        assertNull(NotificationText.denyNote(ApprovalKind.Question, Agent.Claude))
    }

    @Test
    fun aDenyWithNoteReplyIsADenialThatCarriesTheNote() {
        val answered = request(Decision.DENY).withDenyNote("  Use pnpm, not npm.\n ")
        assertEquals(Decision.DENY, answered.decision)
        assertEquals("Use pnpm, not npm.", answered.message)
        assertEquals("m1/a1", answered.key)
        // Whatever the intent said, the note action never allows anything.
        val forced = request(Decision.ALLOW, answers = mapOf("q1" to "Yes")).withDenyNote("no")
        assertEquals(Decision.DENY, forced.decision)
        assertNull(forced.answers)
        assertEquals("no", forced.message)
    }

    @Test
    fun aBlankNoteIsAPlainDenial() {
        assertNull(request(Decision.DENY).withDenyNote("   ").message)
        assertNull(request(Decision.DENY).withDenyNote(null).message)
        assertEquals(Decision.DENY, request(Decision.DENY).withDenyNote(null).decision)
    }

    @Test
    fun longNotesAreCapped() {
        val note = NotificationText.denyMessage(Decision.DENY, "a".repeat(NotificationText.NOTE_MAX + 50))
        assertEquals(NotificationText.NOTE_MAX, note?.length)
        // A cut never leaves half an emoji.
        val emoji = "😀".repeat(NotificationText.NOTE_MAX) // two chars each
        val cut = NotificationText.denyMessage(Decision.DENY, "a$emoji")!!
        assertEquals(false, cut.last().isHighSurrogate())
    }

    @Test
    fun onlyDenialsCarryAMessage() {
        assertNull(NotificationText.denyMessage(Decision.ALLOW, "sure"))
        assertNull(NotificationText.denyMessage(Decision.ALLOW_ALWAYS, "sure"))
        assertEquals("nope", NotificationText.denyMessage(Decision.DENY, "nope"))
        // Plain answers from the other actions carry none.
        assertNull(request(Decision.DENY).message)
    }

    @Test
    fun aFinishedFanOutSaysHowManyRunsAndHowTheyEnded() {
        assertEquals("3 runs finished · pick the best", NotificationText.fanOutFinishedTitle(3))
        assertEquals("Both done", NotificationText.fanOutOutcome(done = 2, failed = 0, stopped = 0))
        assertEquals("All 4 done", NotificationText.fanOutOutcome(done = 4, failed = 0, stopped = 0))
        assertEquals("2 done · 1 failed", NotificationText.fanOutOutcome(done = 2, failed = 1, stopped = 0))
        assertEquals("1 done · 1 failed · 1 stopped", NotificationText.fanOutOutcome(done = 1, failed = 1, stopped = 1))
        assertEquals("3 failed", NotificationText.fanOutOutcome(done = 0, failed = 3, stopped = 0))
    }
}
