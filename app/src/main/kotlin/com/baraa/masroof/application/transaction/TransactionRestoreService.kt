package com.baraa.masroof.application.transaction

import com.baraa.masroof.application.ingestion.ProcessingRecovery
import com.baraa.masroof.application.logging.AppLogCategories
import com.baraa.masroof.application.logging.AppLogFormatting
import com.baraa.masroof.application.logging.AppLog
import com.baraa.masroof.application.review.ReviewQueueUpdater
import com.baraa.masroof.application.review.ReviewWorkflowResult
import kotlinx.coroutines.CancellationException
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.model.ReviewStatus
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.domain.repository.UserDecisionRepository
import com.baraa.masroof.sms.time.InstantClock
import java.time.Instant

sealed interface RestoreResult {
    data class Success(val transaction: FinancialTransaction) : RestoreResult

    data class Rejected(val reason: String) : RestoreResult

    /** Restored as financial but not posted yet: it is back in the review list until a later pass or the user posts it. */
    data object AwaitingReview : RestoreResult

    /** Restored and posted, but the chosen type could not be applied; the user can change it on the transaction. */
    data class TypeNotChanged(val transaction: FinancialTransaction) : RestoreResult
}

/**
 * Restores a user-ignored SMS as a financial transaction with an optional type override.
 */
class TransactionRestoreService(
    private val reviewRepository: ReviewRepository,
    private val userDecisionRepository: UserDecisionRepository,
    private val financialTransactionRepository: FinancialTransactionRepository,
    private val reconciliation: TransactionReconciliationService,
    private val reclassification: TransactionReclassificationService,
    private val clock: InstantClock,
    private val appLogService: AppLog,
    private val reviewQueueUpdater: ReviewQueueUpdater,
    private val processingRecovery: ProcessingRecovery,
    /** The review screen's own type choice, [com.baraa.masroof.application.review.ReviewWorkflowService.resolveAsFinancialType]. */
    private val chooseReviewType: suspend (reviewId: String, type: FinancialTransactionType) -> ReviewWorkflowResult,
) {
    suspend fun restore(
        rawSmsId: String,
        newType: FinancialTransactionType? = null,
    ): RestoreResult {
        val review = reviewRepository.findByRawSmsId(rawSmsId)
            ?: return RestoreResult.Rejected("review_not_found")
        if (review.status != ReviewStatus.RESOLVED ||
            review.resolutionKind != ReviewResolutionKind.USER_NON_FINANCIAL
        ) {
            return RestoreResult.Rejected("not_ignored")
        }

        // From here on the message is in the review list until a transaction links it, and recovery finishes a cut pass.
        recordOutcome(review.id, rawSmsId, UserDecisionKind.RESTORE) { now ->
            reviewRepository.reopenIgnored(rawSmsId, now).also { if (it) processingRecovery.markPending(listOf(rawSmsId)) }
        } ?: return RestoreResult.Rejected("review_clear_failed")

        val marks = processingRecovery.marks(listOf(rawSmsId))
        val report = try {
            reconciliation.reconcileAffectedRawSmsIds(listOf(rawSmsId))
        } catch (e: CancellationException) {
            processingRecovery.scheduleBatchRecovery()
            throw e
        } catch (_: Exception) {
            null
        }
        // An incomplete pass keeps the financial decision and the RawSms durably retryable; it never rolls back.
        val completeReport = report?.takeIf(ReconciliationCompletionPolicy::isComplete)
        if (completeReport == null) retainRetry(rawSmsId, report?.summary?.failed ?: 1, ReconciliationCompletionPolicy.STAGE_RECONCILIATION)
        val tx = financialTransactionRepository.findByRawSmsId(rawSmsId)
        // Settled without a transaction: the message is informational, and there is nothing to review in it.
        if (tx == null && completeReport != null && rawSmsId in completeReport.settledRawSmsIds) {
            return RestoreResult.Rejected(rollbackToIgnored(review.id, rawSmsId) ?: "reconcile_failed")
        }

        try {
            // His restore, not the pass, closes the review of the row it posted.
            if (tx != null) reviewRepository.markResolved(review.id, ReviewResolutionKind.USER_FINANCIAL_TYPE, clock.now(), null)
            report?.let { reviewQueueUpdater.applyReport(it) }
            if (completeReport != null) processingRecovery.clear(marks)
        } catch (e: CancellationException) {
            processingRecovery.scheduleBatchRecovery()
            throw e
        } catch (_: Exception) {
            // The message is posted or in review; only the queue refresh retries. A type change below saves its own user decision.
            retainRetry(rawSmsId, failureCount = 1, stage = ReconciliationCompletionPolicy.STAGE_REVIEW_UPDATE)
        }
        if (tx == null) return postFromReview(review, newType)
        if (newType == null || newType == tx.type) {
            logRestore(rawSmsId, tx.id, newType)
            return RestoreResult.Success(tx)
        }

        return when (val result = reclassification.reclassify(tx.id, newType)) {
            is ReclassificationResult.Success -> {
                logRestore(rawSmsId, result.transaction.id, newType)
                RestoreResult.Success(result.transaction)
            }
            // The restore itself succeeded: keep the posted row and the financial decision; only the type change failed.
            is ReclassificationResult.Rejected -> {
                logRestore(rawSmsId, tx.id, null)
                RestoreResult.TypeNotChanged(tx)
            }
        }
    }

    /** Posts the waiting message with [newType] if that choice can; else it stays in review. */
    private suspend fun postFromReview(review: ReviewItem, newType: FinancialTransactionType?): RestoreResult {
        val chosen = newType?.let { chooseReviewType(review.id, it) } as? ReviewWorkflowResult.Success
        val posted = chosen?.transaction ?: return RestoreResult.AwaitingReview
        logRestore(review.rawSmsId, posted.id, newType)
        return RestoreResult.Success(posted)
    }

    private suspend fun retainRetry(rawSmsId: String, failureCount: Int, stage: String) {
        appLogService.error(
            AppLogCategories.TRANSACTION,
            "Derived $stage incomplete failures=$failureCount " +
                "id=${AppLogFormatting.maskId(rawSmsId)} retry_state=historical_batch",
        )
        processingRecovery.retryLater(listOf(rawSmsId))
    }

    /** Returns a failure reason when rollback could not complete; null on success. */
    private suspend fun rollbackToIgnored(reviewId: String, rawSmsId: String): String? {
        // No link means nothing was posted; the production delete reports false for that case.
        if (financialTransactionRepository.isRawSmsLinked(rawSmsId) &&
            !financialTransactionRepository.deleteIfExclusiveRawSmsLink(rawSmsId)
        ) {
            return "rollback_delete_failed"
        }
        recordOutcome(reviewId, rawSmsId, UserDecisionKind.RESTORE_REVERTED) { now ->
            (reviewRepository.markResolved(reviewId, ReviewResolutionKind.USER_NON_FINANCIAL, now, null) != null)
                .also { if (it) processingRecovery.clear(listOf(rawSmsId)) }
        } ?: return "rollback_review_failed"
        return null
    }

    /** The review change and its `user_decision` row commit together; null when [change] changed nothing. */
    private suspend fun recordOutcome(
        reviewId: String,
        rawSmsId: String,
        kind: UserDecisionKind,
        change: suspend (now: Instant) -> Boolean,
    ): ReviewItem? {
        val now = clock.now()
        return userDecisionRepository.recordWith(UserDecision(rawSmsId, kind, now), { reviewRepository.getById(reviewId) }) {
            if (change(now)) reviewRepository.getById(reviewId) else null
        }
    }

    private fun logRestore(
        rawSmsId: String,
        transactionId: String,
        newType: FinancialTransactionType?,
    ) {
        val typeSuffix = newType?.name?.lowercase()?.let { " as $it" } ?: ""
        appLogService.info(
            AppLogCategories.TRANSACTION,
            "Restored SMS ${AppLogFormatting.maskId(rawSmsId)} to transaction ${AppLogFormatting.maskId(transactionId)}$typeSuffix",
        )
    }
}
