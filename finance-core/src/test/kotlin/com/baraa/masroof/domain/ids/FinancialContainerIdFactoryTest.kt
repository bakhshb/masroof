package com.baraa.masroof.domain.ids

import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

class FinancialContainerIdFactoryTest {

    @Test
    fun d360_6724_isDurableDeterministicAccountId() {
        val id = FinancialContainerIdFactory.accountId(Bank("D360"), "6724")
        assertEquals("account:D360:6724", id)
        assertEquals(id, FinancialContainerIdFactory.accountId(AccountReference(Bank("D360"), "6724")))
    }

    @Test
    fun bankUnknown_6724_doesNotGenerateDurableAccountId() {
        assertNull(FinancialContainerIdFactory.accountId(AccountReference(Bank.UNKNOWN, "6724")))
        try {
            FinancialContainerIdFactory.accountId(Bank.UNKNOWN, "6724")
            fail<Unit>("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertNotEquals(
            FinancialContainerIdFactory.accountId(Bank("D360"), "6724"),
            "account:UNKNOWN:6724",
        )
    }

    @Test
    fun bankUnknown_card_doesNotGenerateDurableCardId() {
        assertNull(FinancialContainerIdFactory.cardId(CardReference(Bank.UNKNOWN, "7384")))
        try {
            FinancialContainerIdFactory.cardId(Bank.UNKNOWN, "7384")
            fail<Unit>("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
