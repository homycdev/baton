package com.homycdev.baton.ui.screens.newsession

import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.ModeOption
import com.homycdev.baton.data.protocol.ModelOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RunOptionsTest {

    private val claude = AgentInfo(
        available = true,
        models = listOf(ModelOption("opus", "Opus 5.5", isDefault = true), ModelOption("sonnet", "Sonnet 5")),
        modes = listOf(
            ModeOption("default", "Ask", isDefault = true),
            ModeOption("acceptEdits", "Auto-edit"),
            ModeOption("bypassPermissions", "Full auto"),
        ),
        efforts = listOf("low", "medium", "high", "xhigh", "max"),
        defaultEffort = "high",
        ultracode = true,
    )
    private val codex = AgentInfo(
        available = true,
        models = listOf(ModelOption("gpt-5.5-codex", "GPT-5.5 Codex")),
        modes = listOf(ModeOption("untrusted", "Ask"), ModeOption("on-request", "Auto")),
        efforts = listOf("low", "medium", "high"),
    )

    @Test
    fun settingsAreCheckedAgainstWhatTheAgentOffers() {
        val chosen = RunOptions(model = "sonnet", mode = "acceptEdits", effort = "max", ultracode = true)
        assertEquals(chosen, chosen.validFor(claude))
        // Codex knows none of these: everything falls back to its defaults, and it has no Ultracode.
        assertEquals(RunOptions(), chosen.validFor(codex))
        assertEquals(RunOptions(), chosen.validFor(null))
    }

    @Test
    fun fullAutoIsNeverRemembered() {
        val chosen = RunOptions(model = "opus", mode = "bypassPermissions", effort = "low", ultracode = true)
        assertEquals(RunOptions(model = "opus", mode = null, effort = "low", ultracode = true), chosen.forMemory())
        assertEquals("on-request", RunOptions(mode = "on-request").forMemory().mode)
        assertNull(RunOptions(mode = "never").forMemory().mode)
    }

    @Test
    fun theEffectiveEffortFallsBackToTheAgentsDefault() {
        assertEquals("high", effectiveEffort(null, claude))
        assertEquals("max", effectiveEffort("max", claude))
        assertEquals("high", effectiveEffort("ultra", claude))
        // No default named: the agent decides.
        assertNull(effectiveEffort(null, codex))
        assertNull(effectiveEffort("high", AgentInfo(available = true)))
    }

    @Test
    fun effortMenusMarkTheDefault() {
        val choices = effortChoices(claude)
        assertEquals(listOf("low", "medium", "high", "xhigh", "max"), choices.map { it.id })
        assertEquals("high", choices.single { it.isDefault }.id)
        assertEquals("Extra high", choices.first { it.id == "xhigh" }.label)
        assertTrue(choices.all { it.description != null })
        // Without a named default the menu starts with "Default".
        val codexChoices = effortChoices(codex)
        assertNull(codexChoices.first().id)
        assertTrue(codexChoices.first().isDefault)
        assertTrue(effortChoices(AgentInfo(available = true)).isEmpty())
    }

    @Test
    fun theCurrentChoiceIsTheSelectedOneOrTheDefault() {
        val models = modelChoices(claude)
        assertEquals("opus", currentChoice(models, null)?.id)
        assertEquals("sonnet", currentChoice(models, "sonnet")?.id)
        assertEquals("opus", currentChoice(models, "gone")?.id)
        val codexModels = modelChoices(codex)
        // No model is marked default: a "Default model" entry leads.
        assertNull(codexModels.first().id)
        assertNull(currentChoice(codexModels, null)?.id)
    }

    @Test
    fun trustCommandsQuotePathsThatNeedIt() {
        assertEquals("cd /Users/me/code/baton && claude", trustCommand("/Users/me/code/baton"))
        assertEquals("cd '/Users/me/My Projects/app' && claude", trustCommand("/Users/me/My Projects/app"))
        assertEquals("cd '/tmp/it'\\''s' && claude", trustCommand("/tmp/it's"))
        assertEquals("cd \"C:\\Users\\me\\src\" && claude", trustCommand("C:\\Users\\me\\src"))
        assertFalse(UntrustedFolderWarning.isBlank())
    }
}
