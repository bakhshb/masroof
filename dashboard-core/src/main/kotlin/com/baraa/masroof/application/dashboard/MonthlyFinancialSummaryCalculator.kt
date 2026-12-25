package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.period.FinancialPeriod

/**
 * Pure FinancialTransaction → monthly dashboard projection.
 *
 * No Android / Room / Compose dependencies.
 */
object MonthlyFinancialSummaryCalculator {
    fun summarize(
        period: FinancialPeriod,
        transactions: List<FinancialTransaction>,
        reviewRequiredCount: Int,
        primaryCurrency: Currency = Currency.SAR,
        sarEquivalents: Map<String, Money> = emptyMap(),
    ): MonthlyFinancialSummary =
        MonthlyFinancialSummary(
            period = period,
            transactionCount = transactions.size,
            reviewRequiredCount = reviewRequiredCount,
            excludedOtherCurrencyCount = transactions.count { tx ->
                tx.amount.currency != primaryCurrency && tx.id !in sarEquivalents
            },
        )
}
