package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Money

/**
 * Fleet view across [OwnedAccountPeriodSummary] instances for the salary period.
 *
 * [totalInflow] and [totalOutflow] are external movement only. A transfer
 * between owned accounts is not income and not spending, even when the
 * destination account is at the same bank.
 * [totalRemaining] is [totalInflow] − [totalOutflow]. Internal legs stay out of it because they need not
 * cancel: a wallet topped up from a credit card has an incoming leg and no outgoing one on any account.
 * Per-account cards use [CurrentAccountSummary.cashPosition] (transfers between owned accounts included).
 */
data class AccountsSummary(
    val accounts: List<OwnedAccountPeriodSummary>,
) {
    /** The shown inflow minus the shown outflow. */
    val totalRemaining: SignedMoneyAmount?
        get() = accounts.map { it.summary.externalMovement().remaining }.reduceOrNull(SignedMoneyAmount::plus)

    /** Salary, other income, external transfers in, and account refunds. Excludes transfers between owned accounts. */
    val totalInflow: Money?
        get() = accounts.map { it.summary.inflow.coreTotal }.reduceOrNull(Money::plus)

    /** Money that left the owned fleet. Excludes transfers between owned accounts. */
    val totalOutflow: Money?
        get() = accounts.map { it.summary.outflow.coreTotal }.reduceOrNull(Money::plus)
}
