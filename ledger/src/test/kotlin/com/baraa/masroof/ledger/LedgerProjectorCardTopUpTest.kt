package com.baraa.masroof.ledger

import com.baraa.masroof.domain.ids.TransactionIdFactory
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A credit-card purchase at the wallet that paid the wallet's top-up (owner, 2026-12-07). Fictional values. */
class LedgerProjectorCardTopUpTest {
    private val barq = Bank("BANK_BARQ")
    private val card = CardReference(AJ, "4821")
    private val wallet = AccountReference(barq, "5555")
    private val owned = OwnershipFacts(accounts = mapOf(wallet to OwnershipStatus.OWNED), cards = mapOf(card to OwnershipStatus.OWNED))

    private fun purchase(id: String = "p", at: java.time.Instant = T0) =
        evidence(event(id, MessageFamily.PURCHASE, amount = "300", card = card, merchant = "barq"), at)
    private fun topUp(id: String = "t") = evidence(
        event(id, MessageFamily.TRANSFER_IN, amount = "300", bank = barq, source = AccountReference(Bank.UNKNOWN, "4821"),
            destination = wallet),
        T0.plusSeconds(20),
    )

    @Test
    fun aPurchaseAndTheTopUpItPaidAreOneSelfTransferFromTheCardToTheWallet() {
        val row = project(listOf(purchase(), topUp()), registry = owned).rows.single()
        assertEquals(listOf("p", "t"), row.rawSmsIds)
        assertEquals(FinancialTransactionType.SELF_TRANSFER, row.transaction.type)
        assertEquals("card:BANK_ALJAZIRA:4821", row.transaction.sourceContainerId)
        assertEquals("account:BANK_BARQ:5555", row.transaction.destinationContainerId)
        assertEquals(sar("300"), row.transaction.amount)
    }

    @Test
    fun aDebitPurchasePairsOnlyWhenItsAccountIsOwnedAndThenPostsFromIt() {
        val debit = AccountReference(AJ, "3001")
        val events = listOf(evidence(event("p", MessageFamily.PURCHASE, amount = "300", card = card, merchant = "barq", source = debit), T0), topUp())
        for (status in listOf(OwnershipStatus.UNKNOWN, OwnershipStatus.EXTERNAL)) {
            val rows = project(events, registry = owned.copy(accounts = owned.accounts + (debit to status))).rows
            assertEquals(setOf(listOf("p"), listOf("t")), rows.map { it.rawSmsIds }.toSet(), "$status")
        }
        val row = project(events, registry = owned.copy(accounts = owned.accounts + (debit to OwnershipStatus.OWNED))).rows.single()
        assertEquals(FinancialTransactionType.SELF_TRANSFER, row.transaction.type)
        assertEquals("account:BANK_ALJAZIRA:3001", row.transaction.sourceContainerId)
    }

    @Test
    fun theStoredExpenseAndOutsideDepositOfAnUndecidedPairAreReplacedByTheTransfer() {
        val stored = StoredFacts(rows = listOf(
            storedRow("p", source = "card:BANK_ALJAZIRA:4821"),
            storedRow("t", type = FinancialTransactionType.EXTERNAL_TRANSFER_IN),
        ))
        val row = project(listOf(purchase(), topUp()), registry = owned, stored = stored).rows.single()
        assertEquals(TransactionIdFactory.fromRawSmsIds(listOf("p", "t")), row.transaction.id)
        assertEquals(FinancialTransactionType.SELF_TRANSFER, row.transaction.type)
    }

    @Test
    fun aDecidedTopUpStaysAsDecidedAndThePurchaseStaysAnExpense() {
        val income = storedRow("t", type = FinancialTransactionType.INCOME)
        val decisions = fold(listOf(UserDecision("t", UserDecisionKind.FINANCIAL_TYPE, T0)))
        val rows = project(listOf(purchase(), topUp()), decisions, owned, StoredFacts(rows = listOf(income))).rows
        assertEquals(setOf(listOf("p"), listOf("t")), rows.map { it.rawSmsIds }.toSet())
        assertEquals(income, rows.single { it.rawSmsIds == listOf("t") })
        assertEquals(FinancialTransactionType.EXPENSE, rows.single { it.rawSmsIds == listOf("p") }.transaction.type)
    }

    @Test
    fun aStoredRowOfAnotherTypeKeepsBothLegsAsTheyWere() {
        val fee = storedRow("p", type = FinancialTransactionType.FEE)
        val rows = project(listOf(purchase(), topUp()), registry = owned, stored = StoredFacts(rows = listOf(fee))).rows
        assertEquals(fee, rows.single { it.rawSmsIds == listOf("p") })
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_IN, rows.single { it.rawSmsIds == listOf("t") }.transaction.type)
    }

    @Test
    fun aPurchaseAtAnotherMerchantOrASecondFittingPurchaseLeavesTheTopUpAlone() {
        val shop = evidence(event("s", MessageFamily.PURCHASE, amount = "300", card = card, merchant = "SHOP"), T0)
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_IN,
            project(listOf(shop, topUp()), registry = owned).rows.single { it.rawSmsIds == listOf("t") }.transaction.type)
        // The second purchase has a stored row the pair could not replace; it still competes, so nothing pairs.
        val fee = storedRow("q", type = FinancialTransactionType.FEE)
        val rows = project(listOf(purchase(), purchase("q", T0.plusSeconds(40)), topUp()), registry = owned,
            stored = StoredFacts(rows = listOf(fee))).rows
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_IN, rows.single { it.rawSmsIds == listOf("t") }.transaction.type)
        assertEquals(FinancialTransactionType.EXPENSE, rows.single { it.rawSmsIds == listOf("p") }.transaction.type)
    }

    @Test
    fun theScopeOfEitherLegReachesTheOtherButNotAnotherPurchase() {
        val other = purchase("q", T0.plusSeconds(40))
        val events = listOf(purchase(), topUp(), other)
        assertEquals(setOf("t", "p", "q"), LedgerProjector.scope(listOf("t"), events, emptyMap()))
        assertEquals(setOf("p", "t", "q"), LedgerProjector.scope(listOf("p"), events, emptyMap()))
        val far = evidence(event("t2", MessageFamily.TRANSFER_IN, amount = "300", bank = barq,
            source = AccountReference(Bank.UNKNOWN, "4821"), destination = wallet), Instant.parse("2026-08-03T09:00:00Z"))
        assertEquals(setOf("p"), LedgerProjector.scope(listOf("p"), listOf(purchase(), far), emptyMap()))
    }
}
