package com.baraa.masroof.application.review

import com.baraa.masroof.application.transaction.AutomaticWrite
import com.baraa.masroof.application.transaction.LedgerInputLoader
import com.baraa.masroof.application.transaction.accepts
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.ownership.OwnershipConfirmationService
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.ledger.LedgerProjector

/** «This account is mine» from an external transfer: the other account it names, and marking it the user's own. */
class CounterpartyAccountWorkflow(
    private val transactions: FinancialTransactionRepository,
    private val ledgerInputs: LedgerInputLoader,
    private val automaticWrite: AutomaticWrite,
    private val confirmation: OwnershipConfirmationService,
    private val reconcile: suspend (suspend () -> ReviewWorkflowService.OwnershipChange) -> Unit,
) {
    /**
     * The other account of a stored external transfer, when marking it the user's own would change that transfer: a
     * known bank and last four digits, not yet his, whose answer decides the row ([LedgerProjector.decidingAccount]),
     * and the ledger can post the message again with it marked his, which its write guard accepts. Null otherwise.
     */
    suspend fun candidate(transactionId: String): AccountReference? {
        val rawSmsId = transactions.listRawSmsIds(transactionId).singleOrNull() ?: return null
        val inputs = ledgerInputs.loadScope(listOf(rawSmsId))
        val stored = inputs.storedFacts.rows.firstOrNull { it.transaction.id == transactionId }?.transaction ?: return null
        if (stored.type != FinancialTransactionType.EXTERNAL_TRANSFER_OUT && stored.type != FinancialTransactionType.EXTERNAL_TRANSFER_IN) return null
        val evidence = inputs.events.firstOrNull { it.event.rawSmsId == rawSmsId } ?: return null
        val registry = inputs.registry
        val other = LedgerProjector.decidingAccount(stored, evidence, inputs.decisions, registry, inputs.storedFacts) ?: return null
        if (other.bank == Bank.UNKNOWN || other.maskedNumber?.takeLast(4)?.matches(LAST_FOUR) != true) return null
        if (registry.account(other) == OwnershipStatus.OWNED) return null
        val marked = inputs.copy(registry = registry.copy(accounts = registry.accounts + (other to OwnershipStatus.OWNED)))
        val row = marked.project().rows.firstOrNull { rawSmsId in it.rawSmsIds } ?: return null
        return other.takeIf { row.transaction.type == FinancialTransactionType.SELF_TRANSFER && automaticWrite.accepts(listOf(row), inputs.records) }
    }

    /**
     * Marks [account] the user's own and reconciles every message naming it, as Settings does: the mark is saved with
     * the messages still to reconcile, so a stopped pass is finished later. False when [transactionId] is gone: it joined its other message, or waits in review.
     */
    suspend fun confirmOwned(transactionId: String, account: AccountReference): Boolean {
        reconcile {
            confirmation.confirmAccountOwned(account)
            ReviewWorkflowService.OwnershipChange.Account(account)
        }
        return transactions.getById(transactionId) != null
    }

    private companion object {
        val LAST_FOUR = Regex("[0-9]{4}")
    }
}
