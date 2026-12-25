package com.baraa.masroof.application.transaction

import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.parsing.repository.ParsedEventRecord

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
        FinancialTransactionType.CASH_WITHDRAWAL,
        FinancialTransactionType.BILL_PAYMENT,
        FinancialTransactionType.FEE,
        -> source to null
        else -> null
    }
}
