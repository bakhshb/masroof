package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.testsupport.tx
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SelfTransferDeduplicatorTest {
  @Test
  fun duplicateSelfTransfers_keepCanonicalWithMoreLinkedEvents() {
    val account1 = "account:bank_aljazira:3001"
    val account3 = "account:bank_aljazira:3003"
    val duplicate = tx(
      id = "self-a",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "4445.67",
      source = account1,
      dest = account3,
      linked = listOf("evt-out"),
    )
    val canonical = tx(
      id = "self-b",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "4445.67",
      source = account1,
      dest = account3,
      linked = listOf("evt-out", "evt-in"),
    )

    val filtered = SelfTransferDeduplicator.filter(
      transactions = listOf(duplicate, canonical),
      parsedRecords = emptyList(),
    )

    assertEquals(listOf("self-b"), filtered.map { it.id })
  }

  @Test
  fun account3003_provenDuplicateInternalTransfers_netToZeroCashPosition() {
    val account1 = "account:bank_aljazira:3001"
    val account3 = "account:bank_aljazira:3003"
    val amounts = listOf("4445.67", "0.33", "28093.33")
  val transactions = amounts.flatMap { amount ->
      listOf(
        tx(
          id = "self-$amount-a",
          type = FinancialTransactionType.SELF_TRANSFER,
          amount = amount,
          source = account1,
          dest = account3,
          linked = listOf("evt-$amount-out"),
        ),
        tx(
          id = "self-$amount-b",
          type = FinancialTransactionType.SELF_TRANSFER,
          amount = amount,
          source = account1,
          dest = account3,
          linked = listOf("evt-$amount-out", "evt-$amount-in"),
        ),
      )
    } + tx(
      id = "external-out",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "32539.33",
      source = account3,
      dest = null,
      linked = listOf("evt-external"),
    )

    val filtered = SelfTransferDeduplicator.filter(transactions, parsedRecords = emptyList())
    assertEquals(4, filtered.size)

    val summary = CurrentAccountSummaryCalculator.summarize(
      transactions = filtered,
      parsedRecords = emptyList(),
      ownedAccountContainerIds = setOf(account3),
      scopeMode = AccountFlowScopeMode.SingleAccount,
    )

    assertEquals(Money.of("32539.33", Currency.SAR), summary.inflow.selfTransfersIn)
    assertEquals(Money.zero(Currency.SAR), summary.outflow.selfTransfersOut)
    assertEquals(SignedMoneyAmount.zero(Currency.SAR), summary.accountFlow().accountSummary().remaining)
  }

  @Test
  fun distinctSameAmountSelfTransfers_bothRemainAndSum() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val first = tx(
      id = "self-day-1",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-day-1-out", "evt-day-1-in"),
    )
    val second = tx(
      id = "self-day-2",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-day-2-out", "evt-day-2-in"),
    )

    val filtered = SelfTransferDeduplicator.filter(listOf(first, second), parsedRecords = emptyList())

    assertEquals(listOf("self-day-1", "self-day-2"), filtered.map { it.id })
    val summary = CurrentAccountSummaryCalculator.summarize(
      transactions = filtered,
      parsedRecords = emptyList(),
      ownedAccountContainerIds = setOf(account1),
      scopeMode = AccountFlowScopeMode.SingleAccount,
    )
    assertEquals(Money.of("4000.00", Currency.SAR), summary.outflow.selfTransfersOut)
  }

  @Test
  fun unrelatedExternalTransfer_staysVisibleWhenAmountMatchesSelfTransfer() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val selfTransfer = tx(
      id = "self",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-self-out", "evt-self-in"),
    )
    val external = tx(
      id = "external-out",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "2000.00",
      source = account1,
      dest = null,
      linked = listOf("evt-external"),
    )

    val filtered = SelfTransferDeduplicator.filter(
      transactions = listOf(selfTransfer, external),
      parsedRecords = emptyList(),
    )

    assertEquals(setOf("self", "external-out"), filtered.map { it.id }.toSet())
    val summary = CurrentAccountSummaryCalculator.summarize(
      transactions = filtered,
      parsedRecords = emptyList(),
      ownedAccountContainerIds = setOf(account1),
      scopeMode = AccountFlowScopeMode.SingleAccount,
    )
    assertEquals(Money.of("2000.00", Currency.SAR), summary.outflow.externalTransfersOut)
    assertEquals(Money.of("2000.00", Currency.SAR), summary.outflow.selfTransfersOut)
  }

  @Test
  fun conflictingSharedEvidence_isNotHidden() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val left = tx(
      id = "self-a",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-shared"),
    )
    val right = tx(
      id = "self-b",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "50.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-shared"),
    )

    val filtered = SelfTransferDeduplicator.filter(listOf(left, right), parsedRecords = emptyList())

    assertEquals(setOf("self-a", "self-b"), filtered.map { it.id }.toSet())
  }

  @Test
  fun conflictingDestinationsLinkedThroughSharedExternal_areNotHidden() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val account3 = "account:bank_aljazira:3003"
    val to3002 = tx(
      id = "self-3002",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-a"),
    )
    val to3003 = tx(
      id = "self-3003",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account3,
      linked = listOf("evt-b"),
    )
    val external = tx(
      id = "external-out",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "2000.00",
      source = account1,
      dest = null,
      linked = listOf("evt-a", "evt-b"),
    )

    val filtered = SelfTransferDeduplicator.filter(
      transactions = listOf(to3002, to3003, external),
      parsedRecords = emptyList(),
    )

    assertEquals(setOf("self-3002", "self-3003", "external-out"), filtered.map { it.id }.toSet())
  }

  @Test
  fun selfAndExternalWithConflictingDestination_areNotHidden() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val account3 = "account:bank_aljazira:3003"
    val selfTransfer = tx(
      id = "self",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-shared"),
    )
    val external = tx(
      id = "external-out",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "2000.00",
      source = account1,
      dest = account3,
      linked = listOf("evt-shared"),
    )

    val filtered = SelfTransferDeduplicator.filter(
      transactions = listOf(selfTransfer, external),
      parsedRecords = emptyList(),
    )

    assertEquals(setOf("self", "external-out"), filtered.map { it.id }.toSet())
  }

  @Test
  fun selfAndExternalOutSharingEvidence_keepOnlyTheSelfTransfer() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val selfTransfer = tx(
      id = "self",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-shared"),
    )
    val external = tx(
      id = "external-out",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "2000.00",
      source = account1,
      dest = null,
      linked = listOf("evt-shared"),
    )

    val filtered = SelfTransferDeduplicator.filter(listOf(selfTransfer, external), parsedRecords = emptyList())

    assertEquals(listOf("self"), filtered.map { it.id })
  }

  @Test
  fun selfTransferToAnotherAccount_doesNotUnhideTheExternalDuplicate() {
    val account1 = "account:bank_aljazira:3001"
    val account2 = "account:bank_aljazira:3002"
    val account3 = "account:bank_aljazira:3003"
    val selfTransfer = tx(
      id = "self",
      type = FinancialTransactionType.SELF_TRANSFER,
      amount = "2000.00",
      source = account1,
      dest = account2,
      linked = listOf("evt-a"),
    )
    val external = tx(
      id = "external-b",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "2000.00",
      source = account1,
      dest = account3,
      linked = listOf("evt-a", "evt-b"),
    )
    val duplicate = tx(
      id = "external-c",
      type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
      amount = "2000.00",
      source = account1,
      dest = account3,
      linked = listOf("evt-b"),
    )

    val filtered = SelfTransferDeduplicator.filter(
      transactions = listOf(selfTransfer, external, duplicate),
      parsedRecords = emptyList(),
    )

    assertEquals(listOf("self", "external-b"), filtered.map { it.id })
  }
}
