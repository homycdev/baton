package com.homycdev.baton.ui.screens.offline

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneConnectivityTest {

    @Test
    fun aShortDropWhileSwitchingNetworksIsNotOffline() = runBlocking {
        val source = flow {
            emit(true)
            emit(false) // Wi-Fi lost…
            delay(20)
            emit(true) // …mobile data arrived
            delay(20)
        }
        assertEquals(listOf(true), PhoneConnectivity.debounced(source, graceMs = 200).toList())
    }

    @Test
    fun offlineCountsAfterTheGraceAndOnlineAtOnce() = runBlocking {
        val source = flow {
            emit(true)
            emit(false)
            delay(150)
            emit(true)
        }
        assertEquals(listOf(true, false, true), PhoneConnectivity.debounced(source, graceMs = 50).toList())
    }

    @Test
    fun repeatedValuesAreDropped() = runBlocking {
        val source = flow {
            emit(true)
            emit(true)
            delay(5)
            emit(true)
        }
        assertEquals(listOf(true), PhoneConnectivity.debounced(source, graceMs = 50).toList())
    }
}
