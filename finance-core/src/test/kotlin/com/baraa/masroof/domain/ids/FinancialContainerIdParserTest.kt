package com.baraa.masroof.domain.ids

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FinancialContainerIdParserTest {
    @Test
    fun kindChecks_followThePrefixAndRejectNull() {
        assertEquals(true, FinancialContainerIdParser.isCardContainer("card:BANK_ALJAZIRA:7384"))
        assertEquals(false, FinancialContainerIdParser.isAccountContainer("card:BANK_ALJAZIRA:7384"))
        assertEquals(true, FinancialContainerIdParser.isAccountContainer("account:BANK_SNB:3401"))
        assertEquals(false, FinancialContainerIdParser.isCardContainer(null))
    }

    @Test
    fun cardLast4_parsesCardContainerId() {
        assertEquals("7384", FinancialContainerIdParser.cardLast4("card:BANK_ALJAZIRA:7384"))
    }

    @Test
    fun cardLast4_ignoresAccountContainerId() {
        assertNull(FinancialContainerIdParser.cardLast4("account:BANK_ALJAZIRA:3401"))
    }

    @Test
    fun cardLast4FromContainers_prefersSourceThenDestination() {
        assertEquals(
            "7384",
            FinancialContainerIdParser.cardLast4FromContainers(
                sourceContainerId = "card:BANK_ALJAZIRA:7384",
                destinationContainerId = null,
            ),
        )
        assertEquals(
            "8516",
            FinancialContainerIdParser.cardLast4FromContainers(
                sourceContainerId = null,
                destinationContainerId = "card:BANK_ALJAZIRA:8516",
            ),
        )
    }
}
