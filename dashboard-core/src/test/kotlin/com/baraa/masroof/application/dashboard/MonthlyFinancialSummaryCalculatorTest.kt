package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.period.FinancialPeriod
import com.baraa.masroof.testsupport.tx
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.LocalDate

class MonthlyFinancialSummaryCalculatorTest {
    private val period = FinancialPeriod(
        startDate = LocalDate.parse("2026-07-27"),
        endDateExclusive = LocalDate.parse("2026-08-27"),
    )

    @Test
    fun adjustmentAndUnknown_countedInTransactionCount() {
        val summary = summarize(
            tx(id = "tx-15", type = FinancialTransactionType.ADJUSTMENT, amount = "40"),
            tx(id = "tx-16", type = FinancialTransactionType.UNKNOWN, amount = "10"),
            tx(id = "tx-17", type = FinancialTransactionType.EXPENSE, amount = "5"),
        )
        assertEquals(3, summary.transactionCount)
        assertEquals(0, summary.excludedOtherCurrencyCount)
    }

    @Test
    fun transactionCount_isTotalPeriodSize_notOnlyPrimaryTotalsContributors() {
        // Currency enum is SAR-only today; structural count uses full list size so a
        // future non-SAR currency can set excludedOtherCurrencyCount without changing
        // "how many transactions exist" semantics.
        val summary = summarize(
            tx(id = "tx-18", type = FinancialTransactionType.EXPENSE, amount = "10"),
            tx(id = "tx-19", type = FinancialTransactionType.SELF_TRANSFER, amount = "20"),
        )
        assertEquals(2, summary.transactionCount)
        assertEquals(0, summary.excludedOtherCurrencyCount)
    }

    private fun summarize(vararg transactions: FinancialTransaction): MonthlyFinancialSummary =
        MonthlyFinancialSummaryCalculator.summarize(
            period = period,
            transactions = transactions.toList(),
            reviewRequiredCount = 0,
        )
}
