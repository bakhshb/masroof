package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.parsing.repository.ParsedEventRecord

/** One owned account and its figures for the salary period. */
data class OwnedAccountPeriodSummary(
    val bank: Bank,
    val maskedNumber: String,
    val summary: CurrentAccountSummary,
)

object OwnedAccountPeriodSummaryCalculator {
    fun summarize(
        ownedAccounts: List<com.baraa.masroof.domain.model.AccountRegistryEntry>,
        transactions: List<FinancialTransaction>,
        parsedRecords: List<ParsedEventRecord>,
        primaryCurrency: Currency,
        sarEquivalents: Map<String, Money>,
        debitCardScope: DebitCardScopeFacts = DebitCardScopeFacts(),
    ): List<OwnedAccountPeriodSummary> =
        ownedAccounts.map { account ->
            val containerId = FinancialContainerIdFactory.accountId(account.bank, account.maskedNumber)
            val summary = CurrentAccountSummaryCalculator.summarize(
                transactions = transactions,
                parsedRecords = parsedRecords,
                primaryCurrency = primaryCurrency,
                sarEquivalents = sarEquivalents,
                ownedAccountContainerIds = setOf(containerId),
                scopeMode = AccountFlowScopeMode.SingleAccount,
                debitCardScope = debitCardScope,
            )
            OwnedAccountPeriodSummary(
                bank = account.bank,
                maskedNumber = account.maskedNumber,
                summary = summary,
            )
        }
}
