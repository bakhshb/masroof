package com.baraa.masroof.ledger

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.ids.TransactionIdFactory
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** One refund the bank told twice: in the shop's currency, and in riyals with the fee (owner, 2026-12-26). Fictional values. */
class LedgerProjectorRefundPairTest {
    private val card = CardReference(AJ, "4821")
    private val otherCard = CardReference(AJ, "4822")
    private val owned = OwnershipFacts(cards = mapOf(card to OwnershipStatus.OWNED, otherCard to OwnershipStatus.OWNED))
    private val local = LocalDateTime.parse("2026-08-01T12:00:10")

    private fun refund(
        id: String, amount: Money, card: CardReference = this.card, merchant: String? = "SAMPLE SHOP",
        at: LocalDateTime? = local, balance: Money? = sar("5000"), seconds: Long = 0,
    ) = evidence(event(id, MessageFamily.REFUND, card = card, merchant = merchant).copy(amount = amount), T0.plusSeconds(seconds),
        occurredAtLocal = at).copy(availableBalance = balance)

    private val foreign = refund("f", Money.of("25", Currency.USD))
    private val riyals = refund("r", sar("96.10"), merchant = " Sample  shop", at = local.plusSeconds(30), seconds = 3)

    @Test
    fun theTwoMessagesAreOneRefundOfTheRiyalAmountOnTheCard() {
        for (events in listOf(listOf(foreign, riyals), listOf(riyals, foreign))) {
            val row = project(events, registry = owned).rows.single()
            assertEquals(listOf("f", "r"), row.rawSmsIds)
            assertEquals(FinancialTransactionType.REFUND, row.transaction.type)
            assertEquals(sar("96.10"), row.transaction.amount)
            assertEquals("card:BANK_ALJAZIRA:4821", row.transaction.destinationContainerId)
            assertEquals(listOf("e-f", "e-r"), row.transaction.linkedParsedEventIds)
            assertEquals(TransactionIdFactory.fromRawSmsIds(listOf("f", "r")), row.transaction.id)
        }
    }

    @Test
    fun anyFactThatDiffersOrIsMissingKeepsTwoRefunds() {
        val apart = mapOf(
            "card" to refund("r", sar("96.10"), card = otherCard),
            "merchant" to refund("r", sar("96.10"), merchant = "OTHER SHOP"),
            "no merchant" to refund("r", sar("96.10"), merchant = null),
            "minute" to refund("r", sar("96.10"), at = local.plusMinutes(1)),
            "no time" to refund("r", sar("96.10"), at = null),
            "balance" to refund("r", sar("96.10"), balance = sar("5000.01")),
            "no balance" to refund("r", sar("96.10"), balance = null),
            "both foreign" to refund("r", Money.of("96.10", Currency.EUR)),
        )
        apart.forEach { (fact, other) ->
            assertEquals(setOf(listOf("f"), listOf("r")), project(listOf(foreign, other), registry = owned).rows.map { it.rawSmsIds }.toSet(), fact)
        }
        val bothRiyals = project(listOf(refund("f", sar("25")), riyals), registry = owned).rows
        assertEquals(2, bothRiyals.size)
    }

    @Test
    fun aThirdFittingMessageLeavesAllApart() {
        val third = refund("s", sar("96.10"), seconds = 9)
        assertEquals(3, project(listOf(foreign, riyals, third), registry = owned).rows.size)
    }

    @Test
    fun storedSingleRefundsBecomeOneAndARefundTheUserDecidedStays() {
        fun stored(id: String) = storedRow(id, type = FinancialTransactionType.REFUND)
        val both = StoredFacts(rows = listOf(stored("f"), stored("r")))
        val row = project(listOf(foreign, riyals), registry = owned, stored = both).rows.single()
        assertEquals(listOf("f", "r"), row.rawSmsIds)
        // Settled once: the next pass keeps the pair as it is.
        assertEquals(listOf(row), project(listOf(foreign, riyals), registry = owned, stored = StoredFacts(rows = listOf(row))).rows)

        val decisions = fold(listOf(UserDecision("f", UserDecisionKind.FINANCIAL_TYPE, T0)))
        val rows = project(listOf(foreign, riyals), decisions, owned, both).rows
        assertEquals(stored("f"), rows.single { it.rawSmsIds == listOf("f") })
        assertEquals(1, rows.count { it.rawSmsIds == listOf("r") })
        // A stored row of another type is not this refund's; both messages stay as they were.
        val fee = storedRow("f", type = FinancialTransactionType.FEE)
        assertEquals(fee, project(listOf(foreign, riyals), registry = owned, stored = StoredFacts(rows = listOf(fee))).rows
            .single { it.rawSmsIds == listOf("f") })
    }

    @Test
    fun theScopeOfOneMessageReachesOnlyTheOther() {
        val unrelated = refund("u", sar("96.10"), balance = sar("1"))
        assertEquals(setOf("f", "r"), LedgerProjector.scope(listOf("r"), listOf(foreign, riyals, unrelated), emptyMap()))
    }
}
