package com.baraa.masroof.application.review

import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.ownership.OwnershipConfirmationService
import com.baraa.masroof.domain.ownership.OwnershipResolver
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.domain.repository.UserDecisionRepository

/** «This account is mine» from an external transfer: the other account it names, and marking it the user's own. */
class CounterpartyAccountWorkflow(
    private val transactions: FinancialTransactionRepository,
    private val evidence: EffectiveParsedEventProvider,
    private val decisions: UserDecisionRepository,
    private val reviews: ReviewRepository,
    private val ownership: OwnershipResolver,
    private val confirmation: OwnershipConfirmationService,
    private val reconcile: suspend (ReviewWorkflowService.OwnershipChange) -> Unit,
) {
    /**
     * The other account of a stored external transfer, when marking it the user's own would change that transfer: one
     * message, no decision of the user's on it, his own account on this side, and a known bank and last four digits,
     * not yet his, on the other. Null otherwise.
     */
    suspend fun candidate(transactionId: String): AccountReference? {
        val transaction = transactions.getById(transactionId) ?: return null
        val outgoing = when (transaction.type) {
            FinancialTransactionType.EXTERNAL_TRANSFER_OUT -> true
            FinancialTransactionType.EXTERNAL_TRANSFER_IN -> false
            else -> return null
        }
        val rawSmsId = transactions.listRawSmsIds(transactionId).singleOrNull() ?: return null
        if (ReviewCorrectionClosure.protects(decisions.effectiveFor(rawSmsId), reviews.findByRawSmsId(rawSmsId))) return null
        val event = evidence.findEffectiveByRawSmsId(rawSmsId)?.event ?: return null
        val own = (if (outgoing) event.sourceAccountRef else event.destinationAccountRef) ?: return null
        val other = (if (outgoing) event.destinationAccountRef else event.sourceAccountRef) ?: return null
        if (other.bank == Bank.UNKNOWN || other.maskedNumber?.takeLast(4)?.matches(LAST_FOUR) != true) return null
        return other.takeIf {
            ownership.resolveAccount(own) == OwnershipStatus.OWNED && ownership.resolveAccount(other) != OwnershipStatus.OWNED
        }
    }

    /**
     * Marks [account] the user's own and reconciles every message naming it, as Settings does. Safe to repeat after a
     * failure. False when [transactionId] is gone: it joined its other message, or waits in review.
     */
    suspend fun confirmOwned(transactionId: String, account: AccountReference): Boolean {
        confirmation.confirmAccountOwned(account)
        reconcile(ReviewWorkflowService.OwnershipChange.Account(account))
        return transactions.getById(transactionId) != null
    }

    private companion object {
        val LAST_FOUR = Regex("[0-9]{4}")
    }
}
