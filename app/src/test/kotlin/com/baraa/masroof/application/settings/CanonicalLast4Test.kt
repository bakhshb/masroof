package com.baraa.masroof.application.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CanonicalLast4Test {
    @Test
    fun typedSuffix_becomesFourWesternDigits() {
        listOf("1234", "\u0661\u0662\u0663\u0664", "\u06F1\u06F2\u06F3\u06F4", "1\u06623\u06F4",
            "  1234 ", "\t\u0661234\n", "\u00A01234\u00A0").forEach { typed ->
            assertEquals(typed, "1234", canonicalLast4(typed))
        }
    }

    @Test
    fun anythingElse_isRefused() {
        // The last one is fullwidth digits: the typing filter lets them through, the suffix check does not.
        listOf("", "123", "12345", "12 34", "12a4", "*1234", "-123", "\uFF11\uFF12\uFF13\uFF14").forEach { typed ->
            assertThrows(typed, IllegalArgumentException::class.java) { canonicalLast4(typed) }
        }
    }
}
