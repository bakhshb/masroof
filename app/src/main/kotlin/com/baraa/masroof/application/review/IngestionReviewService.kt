package com.baraa.masroof.application.review

import com.baraa.masroof.domain.model.ExplicitBankSelection
import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.sms.time.InstantClock

/**
 * Durable review rows for recognized-bank RawSms that ingestion could not turn
 * into a ParsedEvent (an ambiguous or suspected bank route, or a processing
 * failure after RawSms persistence). Older rows may hold other reasons.
 *
 * Keyed by rawSmsId like every other review; a RESOLVED row is reopened only for a restored
 * message with no transaction ([ReviewRepository.upsertRequired]).
 * Never parses text or assembles transactions. Reconciliation only
 * auto-resolves these rows once later evidence (e.g. a successful reparse)
 * settles the same RawSms.
 */
class IngestionReviewService(
    private val reviewRepository: ReviewRepository,
    private val clock: InstantClock,
) {
    suspend fun requireReview(rawSmsId: String, reason: String): ReviewItem =
        reviewRepository.upsertRequired(
            rawSmsId = rawSmsId,
            kind = ReviewKind.NEEDS_REVIEW,
            reasons = listOf(reason),
            now = clock.now(),
        )

    companion object {
        const val REASON_PROCESSING_ERROR = "processing_error"
        const val REASON_AMBIGUOUS_BANK_ROUTE = ExplicitBankSelection.REASON_AMBIGUOUS_BANK_ROUTE
        const val REASON_SUSPECTED_BANK = ExplicitBankSelection.REASON_SUSPECTED_BANK
    }
}
