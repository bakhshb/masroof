package com.baraa.masroof.domain.rules

import com.baraa.masroof.domain.model.FinancialTransactionType

/**
 * Outcome of applying domain financial rules to a [ClassificationEvidence].
 */
sealed interface ClassificationResult {
    val reasons: List<String>

    data class Classified(
        val transactionType: FinancialTransactionType,
        override val reasons: List<String>,
    ) : ClassificationResult

    /**
     * Ownership or meaning is insufficient for a safe automatic classification.
     */
    data class NeedsReview(
        val tentativeType: FinancialTransactionType?,
        override val reasons: List<String>,
    ) : ClassificationResult
}
