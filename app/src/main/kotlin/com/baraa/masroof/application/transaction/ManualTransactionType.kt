package com.baraa.masroof.application.transaction

import com.baraa.masroof.application.logging.AppLog
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.LoanReference
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.ownership.OwnershipConfirmationService
import com.baraa.masroof.domain.ownership.OwnershipResolver
import com.baraa.masroof.parsing.model.isDebitCardSms
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import kotlinx.coroutines.CancellationException

/**
 * Where a type the user picked takes the money from and to, the same from the review and the transaction screen; null
 * for a type each screen checks itself. Automatic posting keeps its own order (`TransactionAssembler`).
 */
internal fun manualEndpoints(type: FinancialTransactionType, record: ParsedEventRecord): Pair<String?, String?>? {
    val event = record.event
    val source = event.sourceAccountRef?.let(FinancialContainerIdFactory::accountId)
    val destination = event.destinationAccountRef?.let(FinancialContainerIdFactory::accountId)
    val card = event.cardRef?.let(FinancialContainerIdFactory::cardId)
    return when (type) {
        FinancialTransactionType.EXPENSE -> (card ?: source) to null
        FinancialTransactionType.INCOME -> null to destination
        FinancialTransactionType.CREDIT_CARD_PAYMENT -> source to card
        FinancialTransactionType.REFUND -> null to (destination ?: card)
        FinancialTransactionType.CASH_WITHDRAWAL -> source to null
        // Paid by credit card, it counts in that card's spending. A Mada card is not where the money came from.
        FinancialTransactionType.BILL_PAYMENT,
        FinancialTransactionType.FEE,
        -> (source ?: card.takeUnless { record.details.isDebitCardSms() }) to null
        else -> null
    }
}

/** A loan repayment leaves an account the user owns and names its loan; without both it is [rejected] with the reason. */
internal suspend inline fun loanRepaymentEndpoints(
    record: ParsedEventRecord,
    ownershipResolver: OwnershipResolver,
    rejected: (String) -> Nothing,
): Pair<String, String> {
    val source = record.event.sourceAccountRef ?: rejected("loan_missing_source")
    val sourceId = FinancialContainerIdFactory.accountId(source) ?: rejected("loan_missing_source")
    if (ownershipResolver.resolveAccount(source) != OwnershipStatus.OWNED) rejected("loan_source_not_owned")
    val loanType = record.details.loanType ?: rejected("loan_type_missing")
    return sourceId to FinancialContainerIdFactory.loanId(record.event.bank, loanType)
}

/**
 * Marks the loan of a saved repayment as the user's. Call it only after the save: a rejected write must not confirm
 * the loan, and a failure here leaves the loan for the user to confirm, it does not report the save as failed.
 */
internal suspend fun OwnershipConfirmationService.confirmRepaidLoan(record: ParsedEventRecord, log: AppLog, logCategory: String) {
    val loanType = record.details.loanType ?: return
    try {
        confirmLoanOwnedIfUnknown(LoanReference(record.event.bank, loanType))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn(logCategory, "Loan ownership confirmation failed after a manual repayment (${e::class.java.simpleName})")
    }
}
