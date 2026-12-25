package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.model.Bank

/**
 * Period cash-flow view for one owned current account (e.g. last4 `3001`).
 *
 * Buckets and totals live on [flow]. Credit-card **purchases** (card container)
 * are excluded; only the card payment from this account is tracked.
 */
data class OwnedAccount(
    val bank: Bank,
    val maskedNumber: String,
    val summary: CurrentAccountSummary,
) {
    val flow: AccountFlow get() = summary.accountFlow()
}
