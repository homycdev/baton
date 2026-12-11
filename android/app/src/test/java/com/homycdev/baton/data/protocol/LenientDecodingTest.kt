package com.homycdev.baton.data.protocol

import org.junit.Assert.assertEquals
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
}
