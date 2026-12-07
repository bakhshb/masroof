package com.baraa.masroof.domain.matching

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.assembly.TransactionAssembler
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A card purchase that paid a top-up of the user's own wallet. Fictional values. */
class CardTopUpMatcherTest {
    private val at = Instant.parse("2026-11-26T15:18:00Z")
    private val barq = Bank("BANK_BARQ")

    @Test
    fun aPurchaseOnTheCardTheTopUpNamesIsOneSelfTransferFromTheCardToTheWallet() {
        val pair = CardTopUpMatcher.findMutuallyUniquePairs(listOf(purchase("p"), topUp("t", at = at.plusSeconds(30)))).single()

        val outcome = TransactionAssembler.assembleCardTopUp(pair) as TransactionAssembler.Outcome.Assembled
        val tx = outcome.transaction
        assertEquals(FinancialTransactionType.SELF_TRANSFER, tx.type)
        assertEquals("card:BANK_ALJAZIRA:4821", tx.sourceContainerId)
        assertEquals("account:BANK_BARQ:5555", tx.destinationContainerId)
        assertEquals(Money.of("300.00", Currency.SAR), tx.amount)
        assertEquals(at, tx.occurredAt)
        assertEquals(listOf("p", "t"), outcome.rawSmsIds)
        assertEquals(listOf("e-p", "e-t"), tx.linkedParsedEventIds)
    }

    @Test
    fun aDebitPurchaseTopUpComesFromItsAccountAsThePurchaseWouldHave() {
        val debit = purchase("p").let { it.copy(event = it.event.copy(sourceAccountRef = AccountReference(Bank.BANK_ALJAZIRA, "3001"))) }
        val pair = CardTopUpMatcher.findMutuallyUniquePairs(listOf(debit, topUp("t"))).single()
        val tx = (TransactionAssembler.assembleCardTopUp(pair) as TransactionAssembler.Outcome.Assembled).transaction
        assertEquals("account:BANK_ALJAZIRA:3001", tx.sourceContainerId)
    }

    @Test
    fun anotherCardAmountOrTimeOrAnUnownedSideIsNoPair() {
        val cases = mapOf(
            "other card" to topUp("t", card = "1111"),
            "other amount" to topUp("t", amount = "250.00"),
            "eleven minutes" to topUp("t", at = at.plusSeconds(660)),
            "wallet not owned" to topUp("t", ownership = OwnershipStatus.UNKNOWN),
            "named bank" to topUp("t", sourceBank = Bank.BANK_ALJAZIRA),
        )
        for ((name, other) in cases) {
            assertTrue(CardTopUpMatcher.findMutuallyUniquePairs(listOf(purchase("p"), other)).isEmpty(), name)
        }
        assertTrue(CardTopUpMatcher.findMutuallyUniquePairs(listOf(purchase("p", ownership = OwnershipStatus.EXTERNAL), topUp("t"))).isEmpty())
        // A purchase at another merchant is not this wallet's top-up, whatever the digits say.
        val shop = purchase("p").let { it.copy(event = it.event.copy(merchant = "Amazon SA")) }
        assertTrue(CardTopUpMatcher.findMutuallyUniquePairs(listOf(shop, topUp("t"))).isEmpty())
        // Exactly ten minutes still pairs.
        assertEquals(1, CardTopUpMatcher.findMutuallyUniquePairs(listOf(purchase("p"), topUp("t", at = at.plusSeconds(600)))).size)
    }

    @Test
    fun twoPurchasesForOneTopUpOrTwoTopUpsForOnePurchaseStayUnpaired() {
        assertTrue(CardTopUpMatcher.findMutuallyUniquePairs(listOf(purchase("p1"), purchase("p2"), topUp("t"))).isEmpty())
        assertTrue(CardTopUpMatcher.findMutuallyUniquePairs(listOf(purchase("p"), topUp("t1"), topUp("t2"))).isEmpty())
    }

    private fun purchase(id: String, ownership: OwnershipStatus = OwnershipStatus.OWNED) = CardTopUpCandidate(
        event(id, MessageFamily.PURCHASE, Bank.BANK_ALJAZIRA, "300.00", card = CardReference(Bank.BANK_ALJAZIRA, "4821")),
        at, ownership,
    )

    @Suppress("LongParameterList")
    private fun topUp(
        id: String,
        card: String = "4821",
        amount: String = "300.00",
        at: Instant = this.at,
        ownership: OwnershipStatus = OwnershipStatus.OWNED,
        sourceBank: Bank = Bank.UNKNOWN,
    ) = CardTopUpCandidate(
        event(id, MessageFamily.TRANSFER_IN, barq, amount, source = AccountReference(sourceBank, card),
            destination = AccountReference(barq, "5555")),
        at, ownership,
    )

    @Suppress("LongParameterList")
    private fun event(
        id: String,
        family: MessageFamily,
        bank: Bank,
        amount: String,
        card: CardReference? = null,
        source: AccountReference? = null,
        destination: AccountReference? = null,
    ) = ParsedEvent(
        id = "e-$id", rawSmsId = id, bank = bank, messageFamily = family, direction = null,
        amount = Money.of(amount, Currency.SAR), purchaseChannel = null, sourceAccountRef = source,
        destinationAccountRef = destination, cardRef = card, merchant = "barq", counterparty = null, occurredAt = null,
        bankNetworkType = null, confidence = Confidence(1.0), parseStatus = ParseStatus.SUCCESS,
    )
}
