package com.baraa.masroof.domain.repository

import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.ReviewResolutionKind
import java.time.Instant

/**
 * Persistence for durable [ReviewItem] rows (one per RawSms).
 */
interface ReviewRepository {
    suspend fun getById(id: String): ReviewItem?

    suspend fun findByRawSmsId(rawSmsId: String): ReviewItem?

    /** Reviews for [rawSmsIds] by RawSms id, in one batch lookup. Ids without a review are omitted. */
    suspend fun findByRawSmsIds(rawSmsIds: Collection<String>): Map<String, ReviewItem> =
        rawSmsIds.distinct().mapNotNull { id -> findByRawSmsId(id)?.let { id to it } }.toMap()

    suspend fun listRequired(): List<ReviewItem>

    suspend fun countRequired(): Int = listRequired().size

    suspend fun listIgnored(): List<ReviewItem>

    suspend fun listAll(): List<ReviewItem>

    /**
     * RawSms ids whose REQUIRED review is only `processing_error`, oldest receipt first.
     * A resolved user review is not included.
     */
    suspend fun listRetryableProcessingErrorRawSmsIds(): List<String> = emptyList()

    /**
     * Create or refresh a REQUIRED review for [rawSmsId].
     * Preserves [ReviewItem.createdAt] when the row already exists. A resolved row stays resolved, except
     * the row of a message the user restored that no transaction links: it is REQUIRED again.
     */
    suspend fun upsertRequired(
        rawSmsId: String,
        kind: ReviewKind,
        reasons: List<String>,
        now: Instant,
    ): ReviewItem

    /**
     * Puts a review resolved as [from] back in the queue: an automatic settlement whose remembered "not financial"
     * no longer holds, or an ignored message the user restores. Any other resolution stays. Returns whether a row changed.
     */
    suspend fun reopen(rawSmsId: String, from: ReviewResolutionKind, now: Instant): Boolean = false

    suspend fun markResolved(
        id: String,
        resolutionKind: ReviewResolutionKind,
        resolvedAt: Instant,
        resolvedTransactionId: String?,
    ): ReviewItem?
}
