package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Money

/**
 * Fleet view across [OwnedAccountPeriodSummary] instances for the salary period.
 *
 * [totalInflow] and [totalOutflow] are external movement only. A transfer
 * between owned accounts is not income and not spending, even when the
 * destination account is at the same bank.
 * [totalRemaining] is all in − all out per account, summed. Those internal
 * legs cancel across the fleet, so remaining still matches external remaining.
 * Per-account cards use [CurrentAccountSummary.cashPosition] (transfers between owned accounts included).
 */
data class AccountsSummary(
    val accounts: List<OwnedAccountPeriodSummary>,
) {
    /** Sum of every account's total in − total out. */
    val totalRemaining: SignedMoneyAmount?
        get() = accounts.map { it.summary.cashPosition().remaining }.reduceOrNull(SignedMoneyAmount::plus)

    /** Salary, other income, external transfers in, and account refunds. Excludes transfers between owned accounts. */
    val totalInflow: Money?
        get() = accounts.map { it.summary.inflow.coreTotal }.reduceOrNull(Money::plus)

    /** Money that left the owned fleet. Excludes transfers between owned accounts. */
    val totalOutflow: Money?
        get() = accounts.map { it.summary.outflow.coreTotal }.reduceOrNull(Money::plus)
}
