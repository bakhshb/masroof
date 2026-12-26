package com.baraa.masroof.application.dashboard

data class AnalysisDashboardSection(
    val summary: MonthlyFinancialSummary,
    val merchantSpending: MerchantSpendingOverview,
)

/** Period counts and merchant spending for the displayed transactions. */
object AnalysisDashboardProjection {
    fun build(context: DashboardProjectionContext): AnalysisDashboardSection =
        with(context) {
            AnalysisDashboardSection(
                summary = MonthlyFinancialSummaryCalculator.summarize(
                    period = period,
                    transactions = transactions,
                    reviewRequiredCount = reviewRequiredCount,
                    primaryCurrency = primaryCurrency,
                    sarEquivalents = sarEquivalents,
                ),
                merchantSpending = MerchantSpendingOverviewBuilder.build(
                    transactions = expenseTransactions,
                    primaryCurrency = primaryCurrency,
                    sarEquivalents = sarEquivalents,
                ),
            )
        }
}
