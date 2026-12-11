package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.Agent
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewSessionPrefsTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    @Test
    fun aStartIsRememberedPerComputerAgentAndProjectButNeverFullAuto() {
        val prefs = NewSessionPrefs().withSingleStart(
            machineId = "m1",
            agent = Agent.Claude,
            cwd = "/Users/me/code/baton/",
            chosen = RunOptions(model = "opus", mode = "bypassPermissions", effort = "max", ultracode = true),
        )
        assertEquals("m1", prefs.machineId)
        assertEquals(Agent.Claude, prefs.agent)
        assertEquals("/Users/me/code/baton/", prefs.folders["m1"])
        val expected = RunOptions(model = "opus", mode = null, effort = "max", ultracode = true)
        assertEquals(expected, prefs.optionsFor("m1", Agent.Claude, "/Users/me/code/baton"))
        // Another project on that computer falls back to the computer + agent choice.
        assertEquals(expected, prefs.optionsFor("m1", Agent.Claude, "/Users/me/code/site"))
        assertNull(prefs.optionsFor("m1", Agent.Codex, null))
        assertNull(prefs.optionsFor("m2", Agent.Claude, null))
    }

    @Test
    fun projectChoicesBeatTheComputerDefault() {
        val prefs = NewSessionPrefs()
            .withSingleStart("m1", Agent.Claude, "/w/api", RunOptions(effort = "low"))
            .withSingleStart("m1", Agent.Claude, "/w/web", RunOptions(effort = "max"))
        assertEquals("low", prefs.optionsFor("m1", Agent.Claude, "/w/api")?.effort)
        assertEquals("max", prefs.optionsFor("m1", Agent.Claude, "/w/web")?.effort)
        // The last start wins for projects without their own choice.
        assertEquals("max", prefs.optionsFor("m1", Agent.Claude, "/w/other")?.effort)
    }

    @Test
    fun rememberedChoicesStayBounded() {
        var prefs = NewSessionPrefs()
        repeat(300) { i -> prefs = prefs.withSingleStart("m${i % 50}", Agent.Codex, "/w/p$i", RunOptions(effort = "high")) }
        assertTrue(prefs.options.size <= 160)
        assertTrue(prefs.folders.size <= 40)
        // The newest survive.
        assertEquals("/w/p299", prefs.folders["m49"])
        assertEquals("high", prefs.optionsFor("m49", Agent.Codex, "/w/p299")?.effort)
    }

    @Test
    fun aFanOutRemembersItsRunsWithoutFullAuto() {
        val prefs = NewSessionPrefs().withFanOutStart(
            runs = listOf(SavedRunCount("m1", Agent.Claude, 2), SavedRunCount("m2", Agent.Codex, 1), SavedRunCount("m2", Agent.Claude, 0)),
            folders = mapOf("m1" to "/w/baton", "m2" to "/home/me/baton"),
            isolate = false,
            sameSettings = true,
            shared = mapOf("claude" to RunOptions(mode = "bypassPermissions", effort = "xhigh")),
        )
        assertEquals(listOf(SavedRunCount("m1", Agent.Claude, 2), SavedRunCount("m2", Agent.Codex, 1)), prefs.fanOut.runs)
        assertEquals(false, prefs.fanOut.isolate)
        assertEquals(RunOptions(effort = "xhigh"), prefs.fanOut.options["claude"])
        assertEquals("/home/me/baton", prefs.folders["m2"])
    }

    @Test
    fun prefsSurviveAJsonRoundTripAndOldFiles() {
        val prefs = NewSessionPrefs()
            .withSingleStart("m1", Agent.Codex, "/w/api", RunOptions(model = "gpt-5.5", effort = "high"))
            .withFanOutStart(listOf(SavedRunCount("m1", Agent.Claude, 1)), mapOf("m1" to "/w/api"), true, false, emptyMap())
        val text = json.encodeToString(NewSessionPrefs.serializer(), prefs)
        assertEquals(prefs, json.decodeFromString(NewSessionPrefs.serializer(), text))
        // A file written before fan-outs existed still reads.
        val old = json.decodeFromString(NewSessionPrefs.serializer(), """{"machineId":"m1","agent":"claude"}""")
        assertEquals(Agent.Claude, old.agent)
        assertEquals(FanOutPrefs(), old.fanOut)
    }
}
