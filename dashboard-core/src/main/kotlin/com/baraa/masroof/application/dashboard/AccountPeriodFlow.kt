package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Money

/** Money in, money out and what remains; read from a [CurrentAccountSummary], never stored. */
data class AccountMovement(val inflow: Money, val outflow: Money) {
    val remaining: SignedMoneyAmount get() = SignedMoneyAmount.difference(inflow, outflow)
}

/** Movement with the outside only: transfers between owned accounts are left out. */
fun CurrentAccountSummary.externalMovement() = AccountMovement(inflow.coreTotal, outflow.coreTotal)

/** The account's full position: transfers between owned accounts included. */
fun CurrentAccountSummary.cashPosition() = AccountMovement(inflow.total, outflow.total)
