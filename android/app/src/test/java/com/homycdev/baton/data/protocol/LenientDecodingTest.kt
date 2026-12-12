package com.homycdev.baton.data.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LenientDecodingTest {

    private fun session(id: String, updatedAt: String) =
        """{"id":"$id","agent":"claude","nativeId":"$id","title":"T","cwd":"/tmp/p","projectName":"p",""" +
            """"status":"idle","control":"history","origin":"terminal","createdAt":1796963000000,"updatedAt":$updatedAt}"""

    @Test
    fun fractionalTimestampsAreTruncatedInsteadOfFailingTheHello() {
        val json = """{"protocol":1,"machine":{"id":"m","name":"Mac","os":"macos","arch":"arm64"},""" +
            """"sessions":[${session("claude:a", "1796963111794.561")}],"serverTime":1796963111800.25}"""
        val hello = BatonJson.decodeFromString(HelloResult.serializer(), json)
        assertEquals(1, hello.sessions.size)
        assertEquals(1796963111794L, hello.sessions[0].updatedAt)
        assertEquals(1796963111800L, hello.serverTime)
    }

    @Test
    fun oneMalformedSessionIsDroppedAndTheRestSurvive() {
        val json = """{"sessions":[${session("claude:good", "1796963111794")},""" +
            """{"id":"claude:bad","agent":"claude","updatedAt":"not a number"}]}"""
        val result = BatonJson.decodeFromString(SessionsResult.serializer(), json)
        assertEquals(listOf("claude:good"), result.sessions.map { it.id })
    }

    @Test
    fun wholeNumbersKeepFullPrecision() {
        val json = """{"now":9007199254740993}"""
        assertEquals(9007199254740993L, BatonJson.decodeFromString(PingResult.serializer(), json).now)
    }

    @Test
    fun fanOutFieldsSurviveFractionalNumbers() {
        val json = """{"id":"claude:a","agent":"claude","effort":"xhigh","ultracode":true,""" +
            """"capabilities":{"send":true,"setEffort":true,"ultracode":true,"discardWorktree":true},""" +
            """"group":{"id":"g1","label":"Speed up search","index":1.0,"size":3.7},""" +
            """"worktree":{"path":"/w/storefront-g1-1","branch":"baton/g1-1","repoPath":"/r/storefront"}}"""
        val session = BatonJson.decodeFromString(Session.serializer(), json)
        assertEquals(SessionGroup("g1", "Speed up search", 1, 3), session.group)
        assertEquals("baton/g1-1", session.worktree?.branch)
        assertNull(session.worktree?.baseBranch)
        assertEquals("xhigh", session.effort)
        assertEquals(true, session.ultracode)
        assertTrue(session.capabilities.setEffort && session.capabilities.ultracode && session.capabilities.discardWorktree)
        // Bridges that predate these fields: everything off.
        val old = BatonJson.decodeFromString(Session.serializer(), """{"id":"codex:b","capabilities":{"send":true}}""")
        assertFalse(old.capabilities.setEffort || old.capabilities.ultracode || old.capabilities.discardWorktree)
        assertNull(old.group)
    }

    @Test
    fun orchestrationsDecodeLeniently() {
        val json = """{"sessionId":"claude:a","item":{"id":"i1","kind":"tool","ts":1796963111794.5,"tool":{"name":"Workflow",""" +
            """"kind":"workflow","title":"Workflow: tokens","status":"running","orchestration":{"name":"tokens","status":"paused",""" +
            """"phases":[{"title":"Inventory","status":"done","done":2.0,"total":2}],""" +
            """"agents":[{"id":"a1","label":"Colors","status":"thinking","startedAt":1796963000000.7,"tokens":2140.9}],""" +
            """"agentsDone":2.2,"agentsTotal":6}}}}"""
        val item = BatonJson.decodeFromString(ItemEvent.serializer(), json).item
        val orchestration = item.tool?.orchestration
        assertEquals(ToolKind.Workflow, item.tool?.kind)
        assertEquals(1796963111794L, item.ts)
        // Unknown states fall back to the defaults instead of dropping the item.
        assertEquals(OrchestrationStatus.Running, orchestration?.status)
        assertEquals(AgentRunStatus.Queued, orchestration?.agents?.single()?.status)
        assertEquals(2140L, orchestration?.agents?.single()?.tokens)
        assertEquals(1796963000000L, orchestration?.agents?.single()?.startedAt)
        assertEquals(2, orchestration?.agentsDone)
        assertEquals(PhaseStatus.Done, orchestration?.phases?.single()?.status)
    }

    @Test
    fun messageLabelsDecodeAndUnknownOnesAreIgnored() {
        fun item(via: String) = BatonJson.decodeFromString(
            TranscriptItem.serializer(),
            """{"id":"u1","kind":"user","ts":1,"text":"hi","via":"$via","from":"Baton"}""",
        )
        assertEquals(MessageVia.Nudge, item("nudge").via)
        assertEquals("Baton", item("nudge").from)
        assertEquals(MessageVia.Queued, item("queued").via)
        assertNull(item("carrier-pigeon").via)
    }

    @Test
    fun machineAddressesDecodeLeniently() {
        val info = BatonJson.decodeFromString(
            MachineInfo.serializer(),
            """{"id":"m","name":"Mac","hosts":["192.168.1.39",{"host":"x"},null,42,["y"],"100.101.102.103","mac.tail1234.ts.net"]}""",
        )
        // A malformed entry costs only itself, never the hello.
        assertEquals(listOf("192.168.1.39", "100.101.102.103", "mac.tail1234.ts.net"), info.hosts)
        assertEquals(emptyList<String>(), BatonJson.decodeFromString(MachineInfo.serializer(), """{"id":"m"}""").hosts)
        assertEquals(emptyList<String>(), BatonJson.decodeFromString(MachineInfo.serializer(), """{"id":"m","hosts":"oops"}""").hosts)
    }

    @Test
    fun trustAndAgentOptionsDecode() {
        val project = BatonJson.decodeFromString(Project.serializer(), """{"path":"/p","name":"p","trusted":false}""")
        assertEquals(false, project.trusted)
        assertNull(BatonJson.decodeFromString(Project.serializer(), """{"path":"/p"}""").trusted)
        val info = BatonJson.decodeFromString(AgentInfo.serializer(), """{"available":true,"efforts":["low","high"],"defaultEffort":"high","ultracode":true}""")
        assertEquals("high", info.defaultEffort)
        assertTrue(info.ultracode)
        assertFalse(BatonJson.decodeFromString(AgentInfo.serializer(), """{"available":true}""").ultracode)
    }
}
