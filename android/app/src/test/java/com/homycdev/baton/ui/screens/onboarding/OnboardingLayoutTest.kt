package com.homycdev.baton.ui.screens.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingLayoutTest {

    @Test
    fun heroesKeepTheirSizeWhenThereIsRoom() {
        assertEquals(1f, heroScale(pageHeight = 640f, fontScale = 1f), 0f)
        assertEquals(1f, heroScale(pageHeight = 2000f, fontScale = 2f), 0f)
    }

    @Test
    fun heroesGiveWayToLargeText() {
        val normal = heroScale(pageHeight = 600f, fontScale = 1f)
        val large = heroScale(pageHeight = 600f, fontScale = 2f)
        assertTrue(large < normal)
        assertTrue(large >= 0.5f)
    }

    @Test
    fun heroesNeverShrinkBelowHalf() {
        assertEquals(0.5f, heroScale(pageHeight = 200f, fontScale = 2f), 0f)
        assertEquals(0.5f, heroScale(pageHeight = 0f, fontScale = 1f), 0f)
    }
}
