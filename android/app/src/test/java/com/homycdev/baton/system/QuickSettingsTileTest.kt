package com.homycdev.baton.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickSettingsTileTest {

    @Test
    fun statusBarManagerCodesMapToResults() {
        assertEquals(TileAddResult.Added, tileAddResult(2))
        assertEquals(TileAddResult.AlreadyAdded, tileAddResult(1))
        assertEquals(TileAddResult.NotAdded, tileAddResult(0))
        for (error in 1000..1005) assertEquals(TileAddResult.Unavailable, tileAddResult(error))
    }

    @Test
    fun everyResultHasAShortMessage() {
        for (result in TileAddResult.entries) {
            val message = tileAddMessage(result)
            assertTrue(message.isNotBlank() && message.length <= 80)
        }
        assertEquals("Added to Quick Settings", tileAddMessage(TileAddResult.Added))
    }
}
