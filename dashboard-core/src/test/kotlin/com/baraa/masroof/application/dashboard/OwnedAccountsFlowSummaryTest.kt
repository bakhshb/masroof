package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.testsupport.tx
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Scenario: three owned accounts with self-transfers and external outflow.
 *
 * Account 1: 10,000 in → 5,000 self to A2 + 5,000 expense → remaining 0
 * Account 2: 5,000 in + 5,000 from A1 → 1,000 self to A3 + 7,000 external out → remaining 2,000
 * Account 3: 1,000 from A2 → remaining 1,000
 * Fleet total remaining: 3,000
 */
class OwnedAccountsFlowSummaryTest {
  @Test
    fun fleetTotalRemaining_sumsAllInMinusAllOut() {
    val account1 = "account:bank_aljazira:3401"
    val account2 = "account:bank_aljazira:3402"
    val account3 = "account:bank_aljazira:3403"
    val transactions = listOf(
      tx("a1-in", FinancialTransactionType.EXTERNAL_TRANSFER_IN, "10000", dest = account1, linked = listOf("evt-a1-in")),
      tx("a2-in", FinancialTransactionType.EXTERNAL_TRANSFER_IN, "5000", dest = account2, linked = listOf("evt-a2-in")),
      tx("a1-self", FinancialTransactionType.SELF_TRANSFER, "5000", source = account1, dest = account2, linked = listOf("evt-a1-self")),
      tx("a2-self", FinancialTransactionType.SELF_TRANSFER, "1000", source = account2, dest = account3, linked = listOf("evt-a2-self")),
      tx("a1-pos", FinancialTransactionType.EXPENSE, "5000", source = account1, linked = listOf("evt-a1-pos")),
      tx("a2-out", FinancialTransactionType.EXTERNAL_TRANSFER_OUT, "7000", source = account2, linked = listOf("evt-a2-out")),
    )

    val summary1 = summarizeAccount(account1, transactions)
    val summary2 = summarizeAccount(account2, transactions)
    val summary3 = summarizeAccount(account3, transactions)

    assertEquals(
      SignedMoneyAmount.zero(Currency.SAR),
      summary1.cashPosition().remaining,
    )
    assertEquals(
      SignedMoneyAmount.of(Money.of("2000.00", Currency.SAR)),
      summary2.cashPosition().remaining,
    )
    assertEquals(
      SignedMoneyAmount.of(Money.of("1000.00", Currency.SAR)),
      summary3.cashPosition().remaining,
    )

    val fleet = AccountsSummary(
      listOf("3401" to summary1, "3402" to summary2, "3403" to summary3)
        .map { (masked, summary) -> OwnedAccountPeriodSummary(Bank.BANK_ALJAZIRA, masked, summary) },
    )

    assertEquals(
      SignedMoneyAmount.of(Money.of("3000.00", Currency.SAR)),
      fleet.totalRemaining,
    )
    assertEquals(
      SignedMoneyAmount.of(Money.of("3000.00", Currency.SAR)),
      SignedMoneyAmount.difference(fleet.totalInflow!!, fleet.totalOutflow!!),
    )
    assertEquals(fleet.totalRemaining, fleet.accounts.map { it.summary.cashPosition().remaining }.reduce { acc, position -> acc.plus(position) })
  }

  /** A top-up is his own money in both cases: a card has no account leg to cancel the wallet's incoming one. */
  @Test
  fun fleetRemaining_isShownInflowMinusShownOutflow_whetherACardOrAnAccountFundedTheWallet() {
    val account = "account:bank_aljazira:3401"
    val wallet = "account:bank_barq:4001"
    for (source in listOf("card:bank_aljazira:7001", account)) {
      val transactions = listOf(
        tx("salary", FinancialTransactionType.EXTERNAL_TRANSFER_IN, "1000", dest = account),
        tx("bill", FinancialTransactionType.BILL_PAYMENT, "200", source = account),
        tx("top-up", FinancialTransactionType.SELF_TRANSFER, "300", source = source, dest = wallet),
      )
      val fleet = AccountsSummary(listOf(
        OwnedAccountPeriodSummary(Bank.BANK_ALJAZIRA, "3401", summarizeAccount(account, transactions)),
        OwnedAccountPeriodSummary(Bank("BANK_BARQ"), "4001", summarizeAccount(wallet, transactions)),
      ))

      assertEquals(Money.of("1000.00", Currency.SAR), fleet.totalInflow)
      assertEquals(Money.of("200.00", Currency.SAR), fleet.totalOutflow)
      assertEquals(SignedMoneyAmount.of(Money.of("800.00", Currency.SAR)), fleet.totalRemaining, source)
      assertEquals(SignedMoneyAmount.of(Money.of("300.00", Currency.SAR)), fleet.accounts.last().summary.cashPosition().remaining)
    }
  }

  @Test
  fun totalIncome_doesNotCountTransferToAnotherOwnedAccount() {
    val account1 = "account:bank_aljazira:3401"
    val account2 = "account:bank_aljazira:3402"
    val transactions = listOf(
      tx("received", FinancialTransactionType.EXTERNAL_TRANSFER_IN, "10000", dest = account1, linked = listOf("evt-received")),
      tx("moved", FinancialTransactionType.SELF_TRANSFER, "10000", source = account1, dest = account2, linked = listOf("evt-moved")),
    )

    val fleet = AccountsSummary(
      listOf("3401" to account1, "3402" to account2).map { (masked, container) ->
        OwnedAccountPeriodSummary(Bank.BANK_ALJAZIRA, masked, summarizeAccount(container, transactions))
      },
    )

    assertEquals(Money.of("10000.00", Currency.SAR), fleet.totalInflow)
    assertEquals(Money.zero(Currency.SAR), fleet.totalOutflow)
    assertEquals(
      SignedMoneyAmount.of(Money.of("10000.00", Currency.SAR)),
      fleet.totalRemaining,
    )
  }

  @Test
  fun externalMovement_excludesSelfTransferFromAccountRemaining_likeV019() {
    val summary = CurrentAccountSummary.of(
      currency = Currency.SAR,
      salary = Money.of("30985.42", Currency.SAR),
      otherIncome = Money.zero(Currency.SAR),
      externalTransfersIn = Money.of("33158.00", Currency.SAR),
      selfTransfersIn = Money.zero(Currency.SAR),
      creditCardPayments = Money.zero(Currency.SAR),
      billPayments = Money.of("2418.37", Currency.SAR),
      externalTransfersOut = Money.of("5127.00", Currency.SAR),
      cashWithdrawals = Money.zero(Currency.SAR),
      posPurchases = Money.zero(Currency.SAR),
      fees = Money.of("2871.46", Currency.SAR),
      selfTransfersOut = Money.of("71640.00", Currency.SAR),
    )

    assertEquals(
      SignedMoneyAmount.of(Money.of("53726.59", Currency.SAR)),
      summary.externalMovement().remaining,
    )
    assertEquals(
      SignedMoneyAmount.difference(summary.inflow.total, summary.outflow.total),
      summary.cashPosition().remaining,
    )
  }

  @Test
  fun cashPosition_includesSelfTransfers_externalMovement_excludesThem() {
    val summary = CurrentAccountSummary.of(
      currency = Currency.SAR,
      salary = Money.of("1000", Currency.SAR),
      otherIncome = Money.zero(Currency.SAR),
      externalTransfersIn = Money.zero(Currency.SAR),
      selfTransfersIn = Money.zero(Currency.SAR),
      creditCardPayments = Money.zero(Currency.SAR),
      billPayments = Money.of("500", Currency.SAR),
      externalTransfersOut = Money.zero(Currency.SAR),
      cashWithdrawals = Money.zero(Currency.SAR),
      posPurchases = Money.zero(Currency.SAR),
      fees = Money.zero(Currency.SAR),
      selfTransfersOut = Money.of("200", Currency.SAR),
    )

    assertEquals(
      SignedMoneyAmount.of(Money.of("300.00", Currency.SAR)),
      summary.cashPosition().remaining,
    )
    assertEquals(
      SignedMoneyAmount.of(Money.of("500.00", Currency.SAR)),
      summary.externalMovement().remaining,
    )
  }

  private fun summarizeAccount(
    containerId: String,
    transactions: List<FinancialTransaction>,
  ): CurrentAccountSummary =
    CurrentAccountSummaryCalculator.summarize(
      transactions = transactions,
      parsedRecords = emptyList(),
      ownedAccountContainerIds = setOf(containerId),
    )
}
