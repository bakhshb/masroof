package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money

/**
 * Canonical outflow breakdown for a current account in a salary period.
 *
 * [coreTotal] sums the standard outflow categories and is used for aggregate
 * net movement. [total] adds [selfTransfersOut] for a single-account remaining view.
 */
data class AccountOutflow(
    val currency: Currency,
    val externalTransfersOut: Money,
    val creditCardPayments: Money,
    val cashWithdrawals: Money,
    val billPayments: Money,
    val posPurchases: Money,
    val fees: Money,
    val loanRepayments: Money,
    val selfTransfersOut: Money,
) {
    val coreTotal: Money
        get() = externalTransfersOut +
            creditCardPayments +
            cashWithdrawals +
            billPayments +
            posPurchases +
            fees +
            loanRepayments

    val total: Money
        get() = coreTotal + selfTransfersOut

    init {
        require(externalTransfersOut.currency == currency)
        require(creditCardPayments.currency == currency)
        require(cashWithdrawals.currency == currency)
        require(billPayments.currency == currency)
        require(posPurchases.currency == currency)
        require(fees.currency == currency)
        require(loanRepayments.currency == currency)
        require(selfTransfersOut.currency == currency)
    }
}
