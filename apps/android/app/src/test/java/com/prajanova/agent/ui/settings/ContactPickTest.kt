package com.prajanova.agent.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContactPickTest {
    private val names = listOf("Alice", "Bob", "Khalid", "Mom")

    @Test
    fun emptyQueryReturnsAllWithoutUseTyped() {
        val picks = filterContacts(names, "")
        assertEquals(names, picks.matches)
        assertNull(picks.useTyped)

        val blank = filterContacts(names, "   ")
        assertEquals(names, blank.matches)
        assertNull(blank.useTyped)
    }

    @Test
    fun filtersByContainsIgnoringCase() {
        val picks = filterContacts(names, "ali")
        assertEquals(listOf("Alice", "Khalid"), picks.matches)
        assertEquals("ali", picks.useTyped)
    }

    @Test
    fun useTypedOmittedOnExactCaseInsensitiveMatch() {
        val exact = filterContacts(names, "Mom")
        assertEquals(listOf("Mom"), exact.matches)
        assertNull(exact.useTyped)

        val lower = filterContacts(names, "alice")
        assertEquals(listOf("Alice"), lower.matches)
        assertNull(lower.useTyped)

        val padded = filterContacts(names, "  BOB  ")
        assertEquals(listOf("Bob"), padded.matches)
        assertNull(padded.useTyped)
    }

    @Test
    fun useTypedShownWhenNoMatchOrListEmpty() {
        val none = filterContacts(names, "Zoe")
        assertEquals(emptyList<String>(), none.matches)
        assertEquals("Zoe", none.useTyped)

        val empty = filterContacts(emptyList(), "Mom")
        assertEquals(emptyList<String>(), empty.matches)
        assertEquals("Mom", empty.useTyped)
    }
}
