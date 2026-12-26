package com.baraa.masroof.ledger

import com.baraa.masroof.domain.ids.TransactionIdFactory
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A transfer from the user's AlJazira account to his own STC wallet, each bank naming him (owner, 2026-12-08). Fictional values. */
class LedgerProjectorSameHolderTransferTest {
    private val stc = Bank("BANK_STC")
    private val source = account("3001")
    private val wallet = AccountReference(stc, "5555")
    private val owned = OwnershipFacts(accounts = mapOf(source to OwnershipStatus.OWNED, wallet to OwnershipStatus.OWNED))
    private val local = LocalDateTime.parse("2026-08-01T12:00:00")

    private fun out(name: String = "FIRST PERS**", id: String = "o") = evidence(
        event(id, MessageFamily.TRANSFER_OUT, bank = AJ, source = source, destination = AccountReference(Bank.UNKNOWN, "9999"),
            network = BankNetworkType.INTER_BANK).copy(counterparty = name),
        T0, transactionReference = "2BTMS00000000001", occurredAtLocal = local,
    )
    private fun inn(id: String = "i", minutes: Long = 1) = evidence(
        event(id, MessageFamily.TRANSFER_IN, bank = stc, destination = wallet).copy(counterparty = "FIRST PERSON"),
        T0.plusSeconds(60 * minutes - 20), transactionReference = "*AB1C", occurredAtLocal = local.plusMinutes(minutes),
    )

    @Test
    fun theTwoLegsAreOneSelfTransferFromTheAccountToTheWallet() {
        val row = project(listOf(out(), inn()), registry = owned).rows.single()
        assertEquals(listOf("i", "o"), row.rawSmsIds)
        assertEquals(FinancialTransactionType.SELF_TRANSFER, row.transaction.type)
        assertEquals("account:BANK_ALJAZIRA:3001", row.transaction.sourceContainerId)
        assertEquals("account:BANK_STC:5555", row.transaction.destinationContainerId)
    }

    @Test
    fun storedOutsideTransfersOfBothLegsBecomeTheSelfTransferWithoutAReparse() {
        val stored = StoredFacts(rows = listOf(
            storedRow("o", type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT, source = "account:BANK_ALJAZIRA:3001"),
            storedRow("i", type = FinancialTransactionType.EXTERNAL_TRANSFER_IN),
        ))
        for (minutes in listOf(1L, 14L)) {
            val row = project(listOf(out(), inn(minutes = minutes)), registry = owned, stored = stored).rows.single()
            assertEquals(TransactionIdFactory.fromRawSmsIds(listOf("i", "o")), row.transaction.id)
            assertEquals(FinancialTransactionType.SELF_TRANSFER, row.transaction.type)
        }
    }

    /** Owner, 2026-12-26: a released transfer still joins its other message, also a late one, and never stands beside it. */
    @Test
    fun aTransferReleasedByMarkingItsOtherAccountHisJoinsItsOtherMessage() {
        val named = out().let { it.copy(event = it.event.copy(destinationAccountRef = wallet)) }
        val outRow = storedRow("o", type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT, source = "account:BANK_ALJAZIRA:3001")
        val inRows = listOf(
            storedRow("i", type = FinancialTransactionType.EXTERNAL_TRANSFER_IN),
            storedRow("i", type = FinancialTransactionType.SELF_TRANSFER),
            null,
        )
        for (minutes in listOf(1L, 14L)) for (inRow in inRows) {
            val stored = StoredFacts(rows = listOfNotNull(outRow, inRow))
            val result = project(listOf(named, inn(minutes = minutes)), registry = owned, stored = stored)
            assertEquals(listOf(listOf("i", "o")), result.rows.map { it.rawSmsIds }, "$minutes min, stored $inRow")
            assertEquals(FinancialTransactionType.SELF_TRANSFER, result.rows.single().transaction.type)
            assertEquals(result.rows, project(listOf(named, inn(minutes = minutes)), registry = owned, stored = StoredFacts(rows = result.rows)).rows)
        }
    }

    @Test
    fun aLegTheUserDecidedStaysAsHeDecided() {
        val decided = storedRow("i", type = FinancialTransactionType.INCOME)
        val decisions = fold(listOf(UserDecision("i", UserDecisionKind.FINANCIAL_TYPE, T0)))
        val rows = project(listOf(out(), inn()), decisions, owned, StoredFacts(rows = listOf(decided))).rows
        assertEquals(decided, rows.single { it.rawSmsIds == listOf("i") })
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, rows.single { it.rawSmsIds == listOf("o") }.transaction.type)
    }

    @Test
    fun anotherBeneficiaryOrAnUnownedWalletKeepsBothLegsApart() {
        val other = project(listOf(out("FIRSU PERS**"), inn()), registry = owned).rows
        assertEquals(setOf(listOf("o"), listOf("i")), other.map { it.rawSmsIds }.toSet())
        val unowned = owned.copy(accounts = owned.accounts + (wallet to OwnershipStatus.EXTERNAL))
        val rows = project(listOf(out(), inn()), registry = unowned).rows
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, rows.single { it.rawSmsIds == listOf("o") }.transaction.type)
    }
}
