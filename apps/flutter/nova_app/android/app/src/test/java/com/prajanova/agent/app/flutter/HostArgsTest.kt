package com.prajanova.agent.app.flutter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class HostArgsTest {

    @Test
    fun longAcceptsLongIntAndNumericString() {
        val args: HostArgs = mapOf(
            "long" to 42L,
            "int" to 7,
            "str" to "123",
            "padded" to "  99  ",
            "neg" to "-5",
        )
        assertEquals(42L, args.long("long"))
        assertEquals(7L, args.long("int"))
        assertEquals(123L, args.long("str"))
        assertEquals(99L, args.long("padded"))
        assertEquals(-5L, args.long("neg"))

        assertEquals(42L, args.longOrNull("long"))
        assertEquals(7L, args.longOrNull("int"))
        assertEquals(123L, args.longOrNull("str"))
        assertEquals(99L, args.longOrNull("padded"))
        assertEquals(-5L, args.longOrNull("neg"))
    }

    @Test
    fun longRejectsBadStringAndMissingKey() {
        val args: HostArgs = mapOf(
            "bad" to "abc",
            "empty" to "",
            "blank" to "   ",
            "bool" to true,
        )
        for (key in listOf("bad", "empty", "blank", "bool", "missing")) {
            assertNull(args.longOrNull(key))
            try {
                args.long(key)
                fail("Expected HostException for $key")
            } catch (e: HostException) {
                assertEquals("badArgs", e.code)
                assertEquals("Missing $key", e.message)
            }
        }
    }
}
