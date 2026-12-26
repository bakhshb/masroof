package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.model.FinancialTransaction

/**
 * Leaves the charges and refunds of a card marked not his out of the expense totals; the rows stay stored and listed.
 * A row stays counted when any card on it is his or not decided, when it pays the card's bill, or when his own
 * account paid it (a debit card on his account).
 */
internal object ExpenseTotalScope {
    fun rows(context: DashboardProjectionContext): List<FinancialTransaction> = with(context) {
        val externalCards = debitCardScope.externalCardKeys
        if (externalCards.isEmpty()) return transactions
        val flows = AccountFlowClassifier.buildContext(parsedRecords, primaryCurrency, sarEquivalents)
        val hisAccounts = CurrentAccountTransactionScope(ownedAccountContainerIds, AccountFlowScopeMode.SingleAccount, debitCardScope)
        transactions.filterNot { row ->
            val cards = CardTransactionInvolvementResolver.cardKeys(row, flows.parsedRecordsById)
            cards.isNotEmpty() && externalCards.containsAll(cards) &&
                !hisAccounts.isCreditCardPayment(row, flows.parsedRecordsById) &&
                (ownedAccountContainerIds.isEmpty() || AccountFlowClassifier.classifyWithAmount(row, hisAccounts, flows).isEmpty())
        }
    }
}
