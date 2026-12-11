package com.homycdev.baton.ui.screens.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LabSectionsTest {

    @Test
    fun everyListKeyMapsToItsSection() {
        assertNull(labSectionOf("hero", "Pixel"))
        assertNull(labSectionOf("notes", "Pixel"))
        assertNull(labSectionOf(null, "Pixel"))
        assertNull(labSectionOf(42, "Pixel"))
        assertEquals("This Pixel", labSectionOf("phone-header", "Pixel"))
        assertEquals("This phone", labSectionOf("phone", "phone"))
        assertEquals("Signatures", labSectionOf("gallery-header", "Pixel"))
        assertEquals("Signatures", labSectionOf("tier-caption", "Pixel"))
        assertEquals("Signatures", labSectionOf("group-Agents", "Pixel"))
        assertEquals("Signatures", labSectionOf("signature-Knock", "Pixel"))
        assertEquals("Envelope playground", labSectionOf("playground", "Pixel"))
        assertEquals("System feel", labSectionOf("system-header", "Pixel"))
        assertEquals("Streaming texture", labSectionOf("texture", "Pixel"))
        assertEquals("From a computer", labSectionOf("adb", "Pixel"))
        assertEquals("From a computer", labSectionOf("end", "Pixel"))
    }
}
