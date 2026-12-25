package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.period.FinancialPeriod

/**
 * Monthly dashboard counts derived from FinancialTransaction rows.
 */
data class MonthlyFinancialSummary(
    val period: FinancialPeriod,
    val transactionCount: Int,
    val reviewRequiredCount: Int,
    val excludedOtherCurrencyCount: Int = 0,
) {
    init {
        require(transactionCount >= 0)
        require(reviewRequiredCount >= 0)
        require(excludedOtherCurrencyCount >= 0)
    }
}
