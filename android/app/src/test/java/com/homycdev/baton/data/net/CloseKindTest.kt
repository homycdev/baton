package com.homycdev.baton.data.net

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Only `baton devices revoke` (close 4001 "Device revoked") makes the phone delete what it kept from a computer; other
 * refusals (a reset bridge answers 401 too) keep the history and just ask to pair again.
 */
class CloseKindTest {

    @Test
    fun aRevocationIsToldApartFromOtherRefusals() {
        assertEquals(CloseKind.Revoked, closeKind(4001, "Device revoked"))
        assertEquals(CloseKind.Revoked, closeKind(4001, ""))
        assertEquals(CloseKind.Revoked, closeKind(1008, "device revoked"))
        assertEquals(CloseKind.Unauthorized, closeKind(4401, ""))
        assertEquals(CloseKind.Unauthorized, closeKind(4403, "forbidden"))
        assertEquals(CloseKind.Unauthorized, closeKind(1008, "auth failed"))
        assertEquals(CloseKind.Unauthorized, closeKind(1000, "Unauthorized"))
        assertEquals(CloseKind.Other, closeKind(1001, "Bridge shutting down"))
        assertEquals(CloseKind.Other, closeKind(1000, ""))
    }
}
