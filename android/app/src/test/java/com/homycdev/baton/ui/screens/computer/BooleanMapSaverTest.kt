package com.homycdev.baton.ui.screens.computer

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BooleanMapSaverTest {

    private val scope = object : SaverScope {
        override fun canBeSaved(value: Any): Boolean = true
    }

    @Test
    fun openAndClosedChoicesSurviveARoundTrip() {
        val choices = mapOf(
            "m_studio" to true,
            "/Users/me/code/alpha" to false,
            "name:+weird-key" to true,
            OtherProjectKey to false,
        )
        val saved = with(BooleanMapSaver) { scope.save(choices) }!!
        assertEquals(choices, BooleanMapSaver.restore(saved))
    }

    @Test
    fun emptyChoicesSaveNothing() {
        // Nothing to save: the screen starts again from its defaults.
        assertNull(with(BooleanMapSaver) { scope.save(emptyMap()) })
    }
}
