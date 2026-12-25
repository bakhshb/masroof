package com.baraa.masroof.domain.rules

import com.baraa.masroof.domain.model.FinancialTransactionType

/**
 * Says whether a classified [FinancialTransactionType] counts as an expense
 * using DOMAIN rules (D-001, D-004…D-008, §11–12).
 */
object FinancialImpactCalculator {
    fun countsAsExpense(type: FinancialTransactionType): Boolean =
        when (type) {
            FinancialTransactionType.SELF_TRANSFER,
            FinancialTransactionType.CREDIT_CARD_PAYMENT,
            FinancialTransactionType.LOAN_REPAYMENT,
            FinancialTransactionType.CASH_WITHDRAWAL,
            ->
                // Moving cash between owned containers or settling principal.
                false

            FinancialTransactionType.EXPENSE,
            FinancialTransactionType.BILL_PAYMENT,
            FinancialTransactionType.FEE,
            -> true

            FinancialTransactionType.INCOME -> false

            // Offsets a prior purchase (D-008, §12).
            FinancialTransactionType.REFUND -> false

            FinancialTransactionType.EXTERNAL_TRANSFER_IN,
            FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
            FinancialTransactionType.ADJUSTMENT,
            FinancialTransactionType.UNKNOWN,
            ->
                // Cash direction alone does not establish an expense
                // (loan, gift, reimbursement, investment, etc.).
                false
        }
}
