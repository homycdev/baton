package com.homycdev.baton.haptics

import android.os.Build
import android.os.VibrationEffect
import android.os.multisensory.MultisensoryManager
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The engine spells out SDK constants so pure-Kotlin code (SignatureBook, Planner) and older API
 * levels never touch the 37.2 classes. These are compile-time constants, inlined from the
 * compileSdk 37.2 android.jar, so this runs on the plain JVM and fails if a value drifts.
 */
class PlatformConstantsTest {

    @Test
    fun sdkFullLevelsMatchThePlatform() {
        assertEquals(Build.VERSION_CODES_FULL.BAKLAVA_1, Sdk.FULL_36_1)
        assertEquals(Build.VERSION_CODES_FULL.CINNAMON_BUN_2, Sdk.FULL_37_2)
    }

    @Test
    fun presetIdsMatchThePlatform() {
        assertEquals(VibrationEffect.Preset.PRESET_CLICK, PresetId.CLICK)
        assertEquals(VibrationEffect.Preset.PRESET_TICK, PresetId.TICK)
        assertEquals(VibrationEffect.Preset.PRESET_LOW_TICK, PresetId.LOW_TICK)
    }

    @Test
    fun primitiveIdsMatchThePlatform() {
        assertEquals(VibrationEffect.Composition.PRIMITIVE_CLICK, PrimitiveId.CLICK)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_THUD, PrimitiveId.THUD)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_SPIN, PrimitiveId.SPIN)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, PrimitiveId.QUICK_RISE)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, PrimitiveId.SLOW_RISE)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, PrimitiveId.QUICK_FALL)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_TICK, PrimitiveId.TICK)
        assertEquals(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, PrimitiveId.LOW_TICK)
    }

    @Test
    fun tokensMatchThePlatform() {
        val expected = mapOf(
            MultisensoryManager.TOKEN_FAILURE_HIGH_EMPHASIS to Token.FAILURE_HIGH_EMPHASIS,
            MultisensoryManager.TOKEN_FAILURE to Token.FAILURE,
            MultisensoryManager.TOKEN_SUCCESS to Token.SUCCESS,
            MultisensoryManager.TOKEN_START to Token.START,
            MultisensoryManager.TOKEN_PAUSE to Token.PAUSE,
            MultisensoryManager.TOKEN_STOP to Token.STOP,
            MultisensoryManager.TOKEN_CANCEL to Token.CANCEL,
            MultisensoryManager.TOKEN_SWITCH_ON to Token.SWITCH_ON,
            MultisensoryManager.TOKEN_SWITCH_OFF to Token.SWITCH_OFF,
            MultisensoryManager.TOKEN_UNLOCK to Token.UNLOCK,
            MultisensoryManager.TOKEN_LOCK to Token.LOCK,
            MultisensoryManager.TOKEN_LONG_PRESS to Token.LONG_PRESS,
            MultisensoryManager.TOKEN_SWIPE_INDICATOR_THRESHOLD_LIMIT to Token.SWIPE_INDICATOR_THRESHOLD_LIMIT,
            MultisensoryManager.TOKEN_TAP_HIGH_EMPHASIS to Token.TAP_HIGH_EMPHASIS,
            MultisensoryManager.TOKEN_TAP_MEDIUM_EMPHASIS to Token.TAP_MEDIUM_EMPHASIS,
            MultisensoryManager.TOKEN_TAP_LOW_EMPHASIS to Token.TAP_LOW_EMPHASIS,
            MultisensoryManager.TOKEN_DRAG_INDICATOR_THRESHOLD_LIMIT to Token.DRAG_INDICATOR_THRESHOLD_LIMIT,
            MultisensoryManager.TOKEN_DRAG_INDICATOR_CONTINUOUS to Token.DRAG_INDICATOR_CONTINUOUS,
            MultisensoryManager.TOKEN_DRAG_INDICATOR_DISCRETE to Token.DRAG_INDICATOR_DISCRETE,
            MultisensoryManager.TOKEN_KEYPRESS_STANDARD to Token.KEYPRESS_STANDARD,
            MultisensoryManager.TOKEN_KEYPRESS_SPACEBAR to Token.KEYPRESS_SPACEBAR,
            MultisensoryManager.TOKEN_KEYPRESS_RETURN to Token.KEYPRESS_RETURN,
            MultisensoryManager.TOKEN_KEYPRESS_DELETE to Token.KEYPRESS_DELETE,
        )
        expected.forEach { (platform, ours) -> assertEquals(platform, ours) }
    }
}
