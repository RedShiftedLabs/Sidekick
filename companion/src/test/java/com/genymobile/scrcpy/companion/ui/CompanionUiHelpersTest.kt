package com.genymobile.scrcpy.companion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionUiHelpersTest {

    @Test
    fun parseValidPort_acceptsBoundaryAndTrimmedPorts() {
        assertEquals(1, CompanionUiHelpers.parseValidPort("1"))
        assertEquals(5555, CompanionUiHelpers.parseValidPort(" 5555 "))
        assertEquals(65535, CompanionUiHelpers.parseValidPort("65535"))
    }

    @Test
    fun parseValidPort_rejectsOutOfRangeAndMalformedInputs() {
        assertNull(CompanionUiHelpers.parseValidPort(""))
        assertNull(CompanionUiHelpers.parseValidPort("   "))
        assertNull(CompanionUiHelpers.parseValidPort("0"))
        assertNull(CompanionUiHelpers.parseValidPort("-1"))
        assertNull(CompanionUiHelpers.parseValidPort("65536"))
        assertNull(CompanionUiHelpers.parseValidPort("999999"))
        assertNull(CompanionUiHelpers.parseValidPort("abc"))
    }

    @Test
    fun isValidEmail_acceptsStandardEmailsAndRejectsInvalidOnes() {
        assertTrue(CompanionUiHelpers.isValidEmail("user@gmail.com"))
        assertTrue(CompanionUiHelpers.isValidEmail(" first.last+tag@sub.domain.org "))
        assertFalse(CompanionUiHelpers.isValidEmail(""))
        assertFalse(CompanionUiHelpers.isValidEmail("notanemail"))
        assertFalse(CompanionUiHelpers.isValidEmail("user@"))
        assertFalse(CompanionUiHelpers.isValidEmail("@domain.com"))
        assertFalse(CompanionUiHelpers.isValidEmail("user@domain"))
        assertFalse(CompanionUiHelpers.isValidEmail("user name@gmail.com"))
    }

    @Test
    fun formatActiveSessionSubtitle_handlesBlankLabelOrIpCleanly() {
        assertEquals(
            "MacBook Air (127.0.0.1)",
            CompanionUiHelpers.formatActiveSessionSubtitle("MacBook Air", "127.0.0.1"),
        )
        assertEquals(
            "MacBook Air",
            CompanionUiHelpers.formatActiveSessionSubtitle("MacBook Air", ""),
        )
        assertEquals(
            "192.168.1.10",
            CompanionUiHelpers.formatActiveSessionSubtitle(null, " 192.168.1.10 "),
        )
        assertEquals(
            "Authenticated client connected",
            CompanionUiHelpers.formatActiveSessionSubtitle("", " "),
        )
    }
}
