package com.baraa.masroof.application.review

import com.baraa.masroof.application.ingestion.ProcessingRecovery
import com.baraa.masroof.application.logging.AppLogCategories
import com.baraa.masroof.application.logging.AppLogFormatting
import com.baraa.masroof.application.logging.AppLog
import com.baraa.masroof.application.transaction.ReconciliationCompletionPolicy
import com.baraa.masroof.application.transaction.ReconciliationIncompleteException
import com.baraa.masroof.application.transaction.ReconciliationReport
import com.baraa.masroof.application.transaction.TransactionReconciliationService
import com.baraa.masroof.application.transaction.confirmRepaidLoan
import com.baraa.masroof.application.transaction.loanRepaymentEndpoints
import com.baraa.masroof.application.transaction.manualEndpoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.assembly.BankTransactionTimePolicy
import com.baraa.masroof.domain.assembly.TransactionAssembler
import com.baraa.masroof.domain.assembly.TransactionTiming
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.matching.TransferMatchCandidate
import com.baraa.masroof.domain.matching.TransferMatchPair
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.LoanReference
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.model.ReviewStatus
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.domain.ownership.OwnershipConfirmationService
import com.baraa.masroof.domain.ownership.OwnershipResolver
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.ManualReviewResolutionRepository
import com.baraa.masroof.domain.repository.ManualReviewResolutionResult
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.domain.repository.UserDecisionRepository
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import com.baraa.masroof.sms.time.InstantClock
import java.time.Instant

/** Direction explicitly displayed by the review action when the user confirms it. */
enum class ExternalTransferDirection(val family: MessageFamily) {
    INCOMING(MessageFamily.TRANSFER_IN), OUTGOING(MessageFamily.TRANSFER_OUT),
}

/**
 * The user's decisions on a review, for the review screen: its type, its values, ownership and dismissal.
 * No Compose. No automatic guessing beyond reconciliation + explicit human decisions.
 */
class ReviewWorkflowService(
    private val reviewRepository: ReviewRepository,
    private val financialTransactionRepository: FinancialTransactionRepository,
    private val rawSmsRepository: RawSmsRepository,
    private val ownershipResolver: OwnershipResolver,
    private val ownershipConfirmationService: OwnershipConfirmationService,
    private val effectiveParsedEventProvider: EffectiveParsedEventProvider,
    private val parsedEventRepository: ParsedEventRepository,
    private val reconciliationService: TransactionReconciliationService,
    private val reviewQueueUpdater: ReviewQueueUpdater,
    private val manualReviewResolutionRepository: ManualReviewResolutionRepository,
    private val userDecisionRepository: UserDecisionRepository,
    private val clock: InstantClock,
    private val appLogService: AppLog,
    private val processingRecovery: ProcessingRecovery,
    private val inTransaction: suspend (suspend () -> Unit) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * Full-history reconciliation and review-queue refresh.
     *
     * Maintenance, recovery, reparse, and import finalization use this sweep.
     * Opening the review list only reads the queue. Interactive correction,
     * restore, ownership changes, and other resolved review actions reconcile
     * at most the affected RawSms ids, then reload that queue without a second sweep.
     */
    // Full-history reconcile; never on the caller's (often main) thread.
    suspend fun refreshReviewQueue(): Unit = withContext(ioDispatcher) {
        val report = try {
            reconciliationService.reconcileStoredEventsDetailed()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw ReconciliationIncompleteException(failureCount = 1, maskedRawSmsId = AppLogFormatting.maskId("none"))
        }
        completeReconciliation(report)
    }

    /** Completes a maintenance pass that already reconciled; never starts a second sweep. */
    internal suspend fun completeReconciliation(report: ReconciliationReport) {
        applyReportOrRetry(report, affected = null)?.let { throw it }
    }

    /**
     * Runs [write], which saves an ownership change, and saves the RawSms ids it affects as retryable in the same
     * transaction: a failure there keeps neither. Then reconciles those ids and applies the report to the review
     * queue; a finished pass clears them, a stopped one leaves them to the historical recovery pass.
     *
     * Account and card matches are exact bank-scoped references. Loan matches
     * are the bank plus loan type. Unrelated history is not loaded.
     */
    suspend fun reconcileOwnershipChange(write: suspend () -> OwnershipChange): Unit = withContext(ioDispatcher) {
        var rawSmsIds = emptyList<String>()
        var pending = emptyList<String>()
        var marks = emptyMap<String, Instant>()
        inTransaction {
            rawSmsIds = when (val change = write()) {
                is OwnershipChange.Account ->
                    parsedEventRepository.listRawSmsIdsReferencingAccount(change.account)
                is OwnershipChange.Card ->
                    parsedEventRepository.listRawSmsIdsReferencingCard(change.card)
                is OwnershipChange.Loan ->
                    parsedEventRepository.listRawSmsIdsReferencingLoan(change.loan)
            }
            val decisions = userDecisionRepository.effectiveFor(rawSmsIds)
            pending = rawSmsIds.filterNot { decisions.getValue(it).isNonFinancial }
            marks = processingRecovery.markPending(pending)
        }
        var finished = false
        val incomplete = try {
            reconcileAffectedAndUpdateReviews(rawSmsIds)
                .also { if (it == null) processingRecovery.clear(marks) }
                // A message that already waited for another pass stays for recovery.
                .also { finished = it != null || marks.size == pending.size }
        } finally {
            if (!finished) processingRecovery.scheduleBatchRecovery()
        }
        incomplete?.let { throw it }
    }

    private suspend fun reconcileAffectedAndUpdateReviews(rawSmsIds: Collection<String>): ReconciliationIncompleteException? {
        val report = try {
            reconciliationService.reconcileAffectedRawSmsIds(rawSmsIds)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return retained(rawSmsIds, rawSmsIds.size.coerceAtLeast(1))
        }
        return applyReportOrRetry(report, rawSmsIds)
    }

    /**
     * Brings the review queue in line with [report]. A failed update, or a report with failures, leaves its rows
     * retryable and is returned, not thrown. [affected] are the ids of a scoped pass, null after a full one.
     */
    private suspend fun applyReportOrRetry(report: ReconciliationReport, affected: Collection<String>?): ReconciliationIncompleteException? {
        try {
            reviewQueueUpdater.applyReport(report)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // With no failed write, the rows still waiting are the ones whose review this report updates.
            val waiting = affected ?: report.failedRawSmsIds.ifEmpty {
                report.reviewCandidates.mapTo(linkedSetOf()) { it.rawSmsId } + report.settledRawSmsIds
            }
            return retained(waiting, report.summary.failed.coerceAtLeast(1), ReconciliationCompletionPolicy.STAGE_REVIEW_UPDATE)
        }
        if (ReconciliationCompletionPolicy.isComplete(report)) return null
        return retained(report.failedRawSmsIds.ifEmpty { affected.orEmpty() }, report.summary.failed)
    }

    suspend fun listRequiredReviews(): List<ReviewItem> =
        reviewRepository.listRequired()

    suspend fun listIgnoredReviews(): List<ReviewItem> =
        reviewRepository.listIgnored()

    suspend fun getReview(reviewId: String): ReviewItem? =
        reviewRepository.getById(reviewId)

    /** The review of [reviewId] while it still waits for a decision; anything else is [rejected]. */
    private suspend inline fun openReview(reviewId: String, rejected: (ReviewWorkflowResult.Rejected) -> Nothing): ReviewItem {
        val review = reviewRepository.getById(reviewId)
            ?: rejected(ReviewWorkflowResult.Rejected("review_not_found"))
        if (review.status != ReviewStatus.REQUIRED) rejected(ReviewWorkflowResult.Rejected("review_not_required"))
        if (financialTransactionRepository.isRawSmsLinked(review.rawSmsId)) {
            rejected(ReviewWorkflowResult.Rejected("raw_sms_already_finalized"))
        }
        return review
    }

    suspend fun applyCorrection(
        reviewId: String,
        correctedType: MessageFamily? = null,
        correctedAmount: Money? = null,
        correctedMerchant: String? = null,
        correctedCounterparty: String? = null,
    ): ReviewWorkflowResult {
        val review = openReview(reviewId) { return it }
        if (correctedType == null &&
            correctedAmount == null &&
            correctedMerchant == null &&
            correctedCounterparty == null
        ) {
            return ReviewWorkflowResult.Rejected("empty_correction")
        }

        val now = clock.now()
        val correction = UserDecision(
            rawSmsId = review.rawSmsId,
            kind = UserDecisionKind.CORRECTION,
            decidedAt = now,
            messageFamily = correctedType,
            amount = correctedAmount,
            merchant = correctedMerchant,
            counterparty = correctedCounterparty,
        )
        var refused: ReviewWorkflowResult.Rejected? = null
        userDecisionRepository.recordWith(correction, before = { null }) {
            // Read again inside the write: a pass may have posted it since the check above.
            openReview(reviewId) { refused = it; return@recordWith null }
        }
        refused?.let { return it }

        val incomplete = reconcileAffectedAndUpdateReviews(listOf(review.rawSmsId))
        val tx = financialTransactionRepository.findByRawSmsId(review.rawSmsId)
        val onlyReviewWaits = incomplete?.stage == ReconciliationCompletionPolicy.STAGE_REVIEW_UPDATE
        if (incomplete != null && (tx == null || !onlyReviewWaits)) {
            return ReviewWorkflowResult.Rejected(if (onlyReviewWaits) "review_update_incomplete" else "reconciliation_incomplete")
        }

        val updated = reviewRepository.findByRawSmsId(review.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("review_missing_after_refresh")
        // When only the queue update failed, the row is recorded and this closes its review.
        if (tx != null && (updated.status == ReviewStatus.RESOLVED || onlyReviewWaits)) {
            val marked = reviewRepository.markResolved(
                id = updated.id,
                resolutionKind = ReviewResolutionKind.USER_CORRECTION,
                resolvedAt = clock.now(),
                resolvedTransactionId = tx.id,
            ) ?: return ReviewWorkflowResult.Rejected("review_resolution_failed")
            logReviewAction("Correction applied", reviewId)
            return ReviewWorkflowResult.Success(
                review = marked,
                transaction = tx,
                correction = correction,
            )
        }
        logReviewAction("Correction saved", reviewId)
        return ReviewWorkflowResult.Success(
            review = updated,
            transaction = tx,
            correction = correction,
        )
    }

    suspend fun resolveTransferAsExternal(reviewId: String, confirmedDirection: ExternalTransferDirection): ReviewWorkflowResult {
        val review = openReview(reviewId) { return it }
        val record = effectiveParsedEventProvider.findEffectiveByRawSmsId(review.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("parsed_event_missing")
        val event = record.event
        if (event.messageFamily != confirmedDirection.family) {
            return ReviewWorkflowResult.Rejected("transfer_evidence_changed")
        }
        val raw = rawSmsRepository.getById(review.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("raw_sms_missing")
        val (type, sourceId, destId) = externalTransferSides(event) { return ReviewWorkflowResult.Rejected(it) }

        return saveSingle(review, record, raw.receivedAt, type, sourceId, destId,
            ReviewResolutionKind.USER_EXTERNAL_TRANSFER, "Resolved external transfer")
    }

    /** True when [resolveTransferAsExternal] would record this transfer, so the action is offered only then. */
    suspend fun canResolveTransferAsExternal(rawSmsId: String): Boolean {
        val event = effectiveParsedEventProvider.findEffectiveByRawSmsId(rawSmsId)?.event ?: return false
        externalTransferSides(event) { return false }
        return true
    }

    /** The recorded type with its source and destination; a transfer that names no owned side of the user is [refused]. */
    private suspend inline fun externalTransferSides(
        event: ParsedEvent,
        refused: (String) -> Nothing,
    ): Triple<FinancialTransactionType, String?, String?> {
        if ((event.amount?.amount?.signum() ?: 0) <= 0) refused("missing_amount")
        val sides = when (event.messageFamily) {
            MessageFamily.TRANSFER_OUT -> {
                val sourceRef = event.sourceAccountRef ?: refused("missing_source")
                if (ownershipResolver.resolveAccount(sourceRef) != OwnershipStatus.OWNED) refused("source_not_owned")
                Triple(
                    transferTypeFor(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, event.destinationAccountRef),
                    FinancialContainerIdFactory.accountId(sourceRef) ?: refused("source_not_durable"),
                    event.destinationAccountRef?.let(FinancialContainerIdFactory::accountId),
                )
            }

            MessageFamily.TRANSFER_IN -> {
                val destRef = event.destinationAccountRef ?: refused("missing_destination")
                if (ownershipResolver.resolveAccount(destRef) != OwnershipStatus.OWNED) refused("destination_not_owned")
                Triple(
                    transferTypeFor(FinancialTransactionType.EXTERNAL_TRANSFER_IN, event.sourceAccountRef),
                    event.sourceAccountRef?.let(FinancialContainerIdFactory::accountId),
                    FinancialContainerIdFactory.accountId(destRef) ?: refused("destination_not_durable"),
                )
            }

            else -> refused("not_a_transfer")
        }
        if (sides.first == FinancialTransactionType.SELF_TRANSFER && sides.second == sides.third) refused("same_transfer_account")
        return sides
    }

    /** True when resolving this transfer review records a movement between two owned accounts. */
    suspend fun transferResolvesBetweenOwnAccounts(rawSmsId: String): Boolean {
        val event = effectiveParsedEventProvider.findEffectiveByRawSmsId(rawSmsId)?.event ?: return false
        val counterpart = when (event.messageFamily) {
            MessageFamily.TRANSFER_OUT -> event.destinationAccountRef
            MessageFamily.TRANSFER_IN -> event.sourceAccountRef
            else -> return false
        }
        return transferTypeFor(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, counterpart) == FinancialTransactionType.SELF_TRANSFER
    }

    /** Money moving to or from another owned account leaves one account and enters the other; it is never spending or income. */
    private suspend fun transferTypeFor(external: FinancialTransactionType, counterpart: AccountReference?) =
        if (counterpart != null && FinancialContainerIdFactory.accountId(counterpart) != null &&
            ownershipResolver.resolveAccount(counterpart) == OwnershipStatus.OWNED) FinancialTransactionType.SELF_TRANSFER
        else external

    suspend fun resolveSelfTransferPair(
        outgoingReviewId: String,
        incomingReviewId: String,
    ): ReviewWorkflowResult {
        val outReview = reviewRepository.getById(outgoingReviewId)
            ?: return ReviewWorkflowResult.Rejected("outgoing_review_not_found")
        val inReview = reviewRepository.getById(incomingReviewId)
            ?: return ReviewWorkflowResult.Rejected("incoming_review_not_found")
        if (outReview.status != ReviewStatus.REQUIRED || inReview.status != ReviewStatus.REQUIRED) {
            return ReviewWorkflowResult.Rejected("review_not_required")
        }
        if (outReview.rawSmsId == inReview.rawSmsId) {
            return ReviewWorkflowResult.Rejected("same_raw_sms")
        }
        if (financialTransactionRepository.isRawSmsLinked(outReview.rawSmsId) ||
            financialTransactionRepository.isRawSmsLinked(inReview.rawSmsId)
        ) {
            return ReviewWorkflowResult.Rejected("raw_sms_already_finalized")
        }

        val outRecord = effectiveParsedEventProvider.findEffectiveByRawSmsId(outReview.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("outgoing_event_missing")
        val inRecord = effectiveParsedEventProvider.findEffectiveByRawSmsId(inReview.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("incoming_event_missing")
        val outEvent = outRecord.event
        val inEvent = inRecord.event
        if (outEvent.messageFamily != MessageFamily.TRANSFER_OUT ||
            inEvent.messageFamily != MessageFamily.TRANSFER_IN
        ) {
            return ReviewWorkflowResult.Rejected("pair_family_mismatch")
        }
        val outAmount = outEvent.amount
            ?: return ReviewWorkflowResult.Rejected("missing_amount")
        val inAmount = inEvent.amount
            ?: return ReviewWorkflowResult.Rejected("missing_amount")
        if (outAmount.amount.signum() <= 0) return ReviewWorkflowResult.Rejected("missing_amount")
        if (outAmount != inAmount) {
            return ReviewWorkflowResult.Rejected("amount_mismatch")
        }

        val outSource = outEvent.sourceAccountRef
            ?: return ReviewWorkflowResult.Rejected("missing_source")
        val inDest = inEvent.destinationAccountRef
            ?: return ReviewWorkflowResult.Rejected("missing_destination")
        if (ownershipResolver.resolveAccount(outSource) != OwnershipStatus.OWNED) {
            return ReviewWorkflowResult.Rejected("source_not_owned")
        }
        if (ownershipResolver.resolveAccount(inDest) != OwnershipStatus.OWNED) {
            return ReviewWorkflowResult.Rejected("destination_not_owned")
        }
        if (FinancialContainerIdFactory.accountId(outSource) == null ||
            FinancialContainerIdFactory.accountId(inDest) == null
        ) {
            return ReviewWorkflowResult.Rejected("endpoints_not_durable")
        }

        val outRaw = rawSmsRepository.getById(outReview.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("outgoing_raw_sms_missing")
        val inRaw = rawSmsRepository.getById(inReview.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("incoming_raw_sms_missing")

        val pair = TransferMatchPair(
            outgoing = TransferMatchCandidate(
                event = outEvent,
                transactionReference = outRecord.details.transactionReference,
                occurredAtLocal = outRecord.details.occurredAtLocal,
                receivedAt = outRaw.receivedAt,
                sourceOwnership = OwnershipStatus.OWNED,
                destinationOwnership = OwnershipStatus.UNKNOWN,
            ),
            incoming = TransferMatchCandidate(
                event = inEvent,
                transactionReference = inRecord.details.transactionReference,
                occurredAtLocal = inRecord.details.occurredAtLocal,
                receivedAt = inRaw.receivedAt,
                sourceOwnership = OwnershipStatus.UNKNOWN,
                destinationOwnership = OwnershipStatus.OWNED,
            ),
        )
        val outcome = TransactionAssembler.assembleMatchedPair(
            pair = pair,
            outgoingSourceOwnership = OwnershipStatus.OWNED,
            incomingDestinationOwnership = OwnershipStatus.OWNED,
        )
        if (outcome !is TransactionAssembler.Outcome.Assembled) {
            return ReviewWorkflowResult.Rejected("pair_assembly_failed")
        }

        return mapPersistResult(
            manualReviewResolutionRepository.persistPairResolution(
                transaction = outcome.transaction,
                rawSmsIds = outcome.rawSmsIds,
                firstReviewId = outReview.id,
                secondReviewId = inReview.id,
                resolutionKind = ReviewResolutionKind.USER_SELF_TRANSFER_PAIR,
                resolvedAt = clock.now(),
                validateBeforeWrite = { isCurrent(outRecord) && isCurrent(inRecord) },
            ),
        ).also { result ->
            if (result is ReviewWorkflowResult.Success) {
                logReviewAction(
                    "Resolved self-transfer pair",
                    "${AppLogFormatting.maskId(outgoingReviewId)}/${AppLogFormatting.maskId(incomingReviewId)}",
                )
            }
        }
    }

    suspend fun resolveAsNonFinancial(reviewId: String): ReviewWorkflowResult {
        val review = openReview(reviewId) { return it }
        val now = clock.now()
        val decision = UserDecision(review.rawSmsId, UserDecisionKind.NON_FINANCIAL, now)
        val marked = userDecisionRepository.recordWith(decision, { reviewRepository.getById(review.id) }) {
            // Read again inside the write: a pass may have posted it since the check above.
            if (financialTransactionRepository.isRawSmsLinked(review.rawSmsId)) null
            else reviewRepository.markResolved(
                id = review.id,
                resolutionKind = ReviewResolutionKind.USER_NON_FINANCIAL,
                resolvedAt = now,
                resolvedTransactionId = null,
            )?.also {
                // No pass lists the retry row of a dismissed message, so none would clear it.
                processingRecovery.clear(listOf(review.rawSmsId))
            }
        } ?: return ReviewWorkflowResult.Rejected("review_resolution_failed")
        logReviewAction("Dismissed as non-financial", reviewId)
        return ReviewWorkflowResult.Success(review = marked, transaction = null)
    }

    suspend fun resolveAsFinancialType(
        reviewId: String,
        type: FinancialTransactionType,
    ): ReviewWorkflowResult {
        if (type !in ALLOWED_MANUAL_SINGLE_TYPES) {
            return ReviewWorkflowResult.Rejected("type_not_allowed_for_single_resolution")
        }
        val review = openReview(reviewId) { return it }
        val record = effectiveParsedEventProvider.findEffectiveByRawSmsId(review.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("parsed_event_missing")
        val event = record.event
        val amount = event.amount
            ?: return ReviewWorkflowResult.Rejected("missing_amount")
        // A zero amount posts nothing real, whatever type the user chose.
        if (amount.amount.signum() <= 0) return ReviewWorkflowResult.Rejected("missing_amount")
        val raw = rawSmsRepository.getById(review.rawSmsId)
            ?: return ReviewWorkflowResult.Rejected("raw_sms_missing")

        val sourceAccountId = event.sourceAccountRef?.let(FinancialContainerIdFactory::accountId)
        val destAccountId = event.destinationAccountRef?.let(FinancialContainerIdFactory::accountId)

        // An explicit type may repair an unknown family; it cannot invent an owned endpoint.
        if (type in setOf(FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
                FinancialTransactionType.EXTERNAL_TRANSFER_IN, FinancialTransactionType.SELF_TRANSFER)) {
            val sourceOwned = event.sourceAccountRef?.let { ownershipResolver.resolveAccount(it) == OwnershipStatus.OWNED } == true
            val destinationOwned = event.destinationAccountRef?.let { ownershipResolver.resolveAccount(it) == OwnershipStatus.OWNED } == true
            if (type != FinancialTransactionType.EXTERNAL_TRANSFER_IN && (sourceAccountId == null || !sourceOwned))
                return ReviewWorkflowResult.Rejected(if (sourceAccountId == null) "missing_source" else "source_not_owned")
            if (type != FinancialTransactionType.EXTERNAL_TRANSFER_OUT && (destAccountId == null || !destinationOwned))
                return ReviewWorkflowResult.Rejected(if (destAccountId == null) "missing_destination" else "destination_not_owned")
            if ((type == FinancialTransactionType.EXTERNAL_TRANSFER_OUT && destinationOwned) ||
                (type == FinancialTransactionType.EXTERNAL_TRANSFER_IN && sourceOwned))
                return ReviewWorkflowResult.Rejected("owned_transfer_requires_self_type")
            if (type == FinancialTransactionType.SELF_TRANSFER && sourceAccountId == destAccountId)
                return ReviewWorkflowResult.Rejected("same_transfer_account")
        }
        val (sourceId, destId) = when (type) {
            FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
            FinancialTransactionType.EXTERNAL_TRANSFER_IN,
            FinancialTransactionType.SELF_TRANSFER -> sourceAccountId to destAccountId

            FinancialTransactionType.LOAN_REPAYMENT ->
                loanRepaymentEndpoints(record, ownershipResolver) { return ReviewWorkflowResult.Rejected(it) }

            FinancialTransactionType.ADJUSTMENT ->
                sourceAccountId to destAccountId

            else -> manualEndpoints(type, record)
                ?: return ReviewWorkflowResult.Rejected("type_not_allowed_for_single_resolution")
        }

        return saveSingle(review, record, raw.receivedAt, type, sourceId, destId,
            ReviewResolutionKind.USER_FINANCIAL_TYPE, "Resolved as ${type.name.lowercase()}").also { result ->
            if (result is ReviewWorkflowResult.Success && type == FinancialTransactionType.LOAN_REPAYMENT) {
                ownershipConfirmationService.confirmRepaidLoan(record, appLogService, AppLogCategories.REVIEW)
            }
        }
    }

    /**
     * Posts the one message of [review] as the user decided and closes the review in the same write, at the instant
     * and zone automatic reconciliation gives it ([TransactionTiming]).
     */
    private suspend fun saveSingle(
        review: ReviewItem,
        record: ParsedEventRecord,
        receivedAt: Instant,
        type: FinancialTransactionType,
        sourceId: String?,
        destinationId: String?,
        resolutionKind: ReviewResolutionKind,
        action: String,
    ): ReviewWorkflowResult {
        val transaction = FinancialTransaction.fromSingleEvent(
            event = record.event,
            type = type,
            occurredAt = TransactionTiming.effectiveOccurredAt(record.event, record.details.occurredAtLocal, receivedAt),
            sourceContainerId = sourceId,
            destinationContainerId = destinationId,
            occurredAtZone = BankTransactionTimePolicy.RIYADH.id,
        )
        return mapPersistResult(
            manualReviewResolutionRepository.persistSingleResolution(
                transaction = transaction,
                rawSmsIds = listOf(review.rawSmsId),
                reviewId = review.id,
                resolutionKind = resolutionKind,
                resolvedAt = clock.now(),
                validateBeforeWrite = { isCurrent(record) },
            ),
        ).also { if (it is ReviewWorkflowResult.Success) logReviewAction(action, review.id) }
    }

    /** The message still reads as it did when the user's choice was built from [record]. */
    private suspend fun isCurrent(record: ParsedEventRecord): Boolean =
        effectiveParsedEventProvider.findEffectiveByRawSmsId(record.event.rawSmsId) == record

    /**
     * Keeps an already saved manual decision and records the failed RawSms ids for
     * one historical recovery pass. Does not reopen a non-financial resolution.
     */
    private suspend fun retained(
        rawSmsIds: Collection<String>,
        failureCount: Int,
        stage: String = ReconciliationCompletionPolicy.STAGE_RECONCILIATION,
    ): ReconciliationIncompleteException {
        val masked = AppLogFormatting.maskId(rawSmsIds.firstOrNull { it.isNotBlank() } ?: "none")
        appLogService.error(
            AppLogCategories.REVIEW,
            "Derived $stage incomplete failures=$failureCount affected=${rawSmsIds.size} " +
                "id=$masked retry_state=historical_batch",
        )
        processingRecovery.retryLater(rawSmsIds)
        return ReconciliationIncompleteException(failureCount, masked, stage)
    }

    private fun logReviewAction(action: String, reviewId: String) {
        appLogService.info(
            AppLogCategories.REVIEW,
            "$action for review ${AppLogFormatting.maskId(reviewId)}",
        )
    }

    private fun mapPersistResult(result: ManualReviewResolutionResult): ReviewWorkflowResult =
        when (result) {
            is ManualReviewResolutionResult.Success ->
                ReviewWorkflowResult.Success(
                    review = result.reviews.first(),
                    transaction = result.transaction,
                    pairedReview = result.reviews.getOrNull(1),
                )

            is ManualReviewResolutionResult.Conflict ->
                ReviewWorkflowResult.Rejected(
                    when {
                        result.existingTransactionId != null -> "raw_sms_already_finalized"
                        else -> result.reason
                    },
                )

            is ManualReviewResolutionResult.Failed ->
                ReviewWorkflowResult.Rejected(result.reason)
        }

    sealed interface OwnershipChange {
        data class Account(val account: AccountReference) : OwnershipChange
        data class Card(val card: CardReference) : OwnershipChange
        data class Loan(val loan: LoanReference) : OwnershipChange
    }

    companion object {
        val ALLOWED_MANUAL_SINGLE_TYPES: Set<FinancialTransactionType> = setOf(
    FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
    FinancialTransactionType.EXTERNAL_TRANSFER_IN,
    FinancialTransactionType.SELF_TRANSFER,
            FinancialTransactionType.EXPENSE,
            FinancialTransactionType.INCOME,
            FinancialTransactionType.CREDIT_CARD_PAYMENT,
            FinancialTransactionType.REFUND,
            FinancialTransactionType.CASH_WITHDRAWAL,
            FinancialTransactionType.BILL_PAYMENT,
            FinancialTransactionType.FEE,
            FinancialTransactionType.LOAN_REPAYMENT,
            FinancialTransactionType.ADJUSTMENT,
        )
    }
}
