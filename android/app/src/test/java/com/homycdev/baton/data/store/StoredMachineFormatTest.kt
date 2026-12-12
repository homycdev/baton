package com.homycdev.baton.data.store

import org.junit.Assert.assertEquals
import org.junit.Test

class StoredMachineFormatTest {

    @Test
    fun learnedAddressesAreSavedApartFromThePairingOnes() {
        val stored = StoredMachines(
            machines = listOf(
                StoredMachine(
                    id = "m_1",
                    hosts = listOf("home.example.net"),
                    learnedHosts = listOf("100.101.102.103", "mac.tail1234.ts.net"),
                ),
            ),
        )
        val text = StoreJson.encodeToString(StoredMachines.serializer(), stored)
        assertEquals(stored, StoreJson.decodeFromString(StoredMachines.serializer(), text))
    }

    @Test
    fun filesFromEarlierVersionsStillLoad() {
        val old = StoreJson.decodeFromString(
            StoredMachines.serializer(),
            """{"version":1,"machines":[{"id":"m_1","name":"Mac","hosts":["192.168.1.39","mac.local"],"port":22866}]}""",
        )
        val machine = old.machines.single()
        assertEquals(listOf("192.168.1.39", "mac.local"), machine.hosts)
        assertEquals(emptyList<String>(), machine.learnedHosts)
    }
}
