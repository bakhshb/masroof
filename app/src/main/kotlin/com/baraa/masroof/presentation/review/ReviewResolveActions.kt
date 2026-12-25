package com.baraa.masroof.presentation.review

import com.baraa.masroof.application.logging.AppLogCategories
import com.baraa.masroof.application.review.ExternalTransferDirection
import com.baraa.masroof.application.review.ReviewDetailLoader
import com.baraa.masroof.application.review.ReviewOwnershipWorkflow
import com.baraa.masroof.application.review.ReviewWorkflowResult
import com.baraa.masroof.application.review.ReviewWorkflowService
import com.baraa.masroof.application.transaction.RestoreResult
import com.baraa.masroof.application.transaction.TransactionRestoreService
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.ExplicitBankSelection
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ReviewStatus
import com.baraa.masroof.presentation.common.launchLogged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** The decisions the user takes on a review, for [ReviewViewModel]. It shares the review state, so screens keep one state object. */
internal class ReviewResolveActions(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ReviewUiState>,
    private val loads: ReviewLoads,
    private val mapper: ReviewPresentationMapper,
    private val reviewWorkflowService: ReviewWorkflowService,
    private val detailLoader: ReviewDetailLoader,
    private val reviewOwnershipWorkflow: ReviewOwnershipWorkflow,
    private val transactionRestoreService: TransactionRestoreService,
    private val selectBankAndReparse: suspend (rawSmsId: String, bankId: String) -> Unit,
    private val appLogService: com.baraa.masroof.application.logging.AppLogService?,
) {
    fun dismissAllInformational() {
        launchAction("dismissAllInformational") {
            val summaries = detailLoader.loadSummaries()
            val dismissible = summaries.filter { summary ->
                shouldOfferNonFinancialDismiss(
                    messageFamily = summary.messageFamily,
                    reasons = summary.review.reasons,
                )
            }
            var dismissed = 0
            for (summary in dismissible) {
                when (reviewWorkflowService.resolveAsNonFinancial(summary.review.id)) {
                    is ReviewWorkflowResult.Success -> dismissed++
                    is ReviewWorkflowResult.Rejected -> Unit
                }
            }
            loads.applyCurrentSummaries()
            state.update {
                it.copy(
                    resolving = false,
                    message = if (dismissed > 0) ReviewMessage.RESOLVED else it.message,
                    error = if (dismissed == 0 && dismissible.isNotEmpty()) ReviewError.ACTION_FAILED else null,
                )
            }
        }
    }

    fun resolveAsFinancialType(type: FinancialTransactionType) {
        val reviewId = state.value.selectedDetail?.id ?: return
        runAction {
            reviewWorkflowService.resolveAsFinancialType(reviewId, type)
        }
    }

    /**
     * Sends the values [draft] really changes. The ledger rules decide whether the message posts or keeps waiting
     * with its corrected values, and the notice says which.
     */
    fun correct(draft: ReviewCorrectionDraft) {
        val shown = state.value.selectedDetail?.takeUnless { state.value.resolving } ?: return
        val correction = ReviewCorrection(shown, draft).takeIf { it.canSave } ?: return
        launchAction("correct") {
            val result = reviewWorkflowService.applyCorrection(
                reviewId = shown.id,
                correctedAmount = correction.amount,
                correctedMerchant = correction.merchant,
            )
            val message = when {
                result is ReviewWorkflowResult.Success && result.transaction != null -> {
                    loads.refreshAfterAction(ReviewMessage.CORRECTED, closeDetail = true)
                    return@launchAction
                }
                result is ReviewWorkflowResult.Success && result.review.status != ReviewStatus.RESOLVED -> ReviewMessage.CORRECTION_PENDING
                result is ReviewWorkflowResult.Rejected && result.reason in CORRECTION_REFUSALS -> {
                    showRejection(result.reason)
                    return@launchAction
                }
                result is ReviewWorkflowResult.Rejected -> ReviewMessage.CORRECTION_INCOMPLETE
                else -> ReviewMessage.RESOLVED
            }
            showAgain(detailLoader.loadDetail(shown.id), message)
        }
    }

    fun resolveAsExternalTransfer(reviewId: String, direction: ExternalTransferDirection) {
        if (state.value.selectedDetail?.id != reviewId) return
        runAction {
            reviewWorkflowService.resolveTransferAsExternal(reviewId, direction)
        }
    }

    fun resolveAsIgnored() {
        resolveAsNonFinancial()
    }

    fun selectBank(bankId: String) {
        val reviewId = state.value.selectedDetail?.id ?: return
        val rawSmsId = state.value.selectedDetail?.rawSmsId ?: return
        launchAction("selectBank") {
            selectBankAndReparse(rawSmsId, bankId)
            val detail = detailLoader.loadDetail(reviewId)
            showAgain(detail, message = when {
                detail == null || detail.review.status == ReviewStatus.RESOLVED -> ReviewMessage.RESOLVED
                ExplicitBankSelection.offersBankChoice(detail.review.reasons) -> ReviewMessage.STILL_NEEDS_REVIEW
                else -> null
            })
        }
    }

    /** Shows [detail] as it reads now while it still waits, else closes it, with the list read again either way. */
    private suspend fun showAgain(detail: ReviewDetailLoader.ReviewDetail?, message: ReviewMessage?) {
        val updated = detail?.takeIf { it.review.status != ReviewStatus.RESOLVED }
            ?.let { mapper.toDetailUi(it, loads.pairCandidatesFor(it)) }
        if (updated != null) state.update { it.copy(selectedDetail = updated) }
        loads.refreshAfterAction(message, closeDetail = updated == null)
    }

    private fun showRejection(reason: String) {
        state.update { it.copy(resolving = false, error = ReviewError.ACTION_FAILED, actionErrorDetail = reason) }
    }

    fun resolveAsNonFinancial() {
        val reviewId = state.value.selectedDetail?.id ?: return
        runAction {
            reviewWorkflowService.resolveAsNonFinancial(reviewId)
        }
    }

    fun restoreIgnoredMessage(newType: FinancialTransactionType? = null) {
        val rawSmsId = state.value.selectedDetail?.rawSmsId ?: return
        launchAction("restoreIgnoredMessage") {
            // A failed type change still restored the message; the transaction shows the type it kept.
            val message = when (val result = transactionRestoreService.restore(rawSmsId, newType)) {
                is RestoreResult.Rejected -> {
                    showRejection(result.reason)
                    return@launchAction
                }
                is RestoreResult.Success -> ReviewMessage.RESTORED
                RestoreResult.AwaitingReview -> ReviewMessage.RESTORED_PENDING
                is RestoreResult.TypeNotChanged -> ReviewMessage.RESTORED_TYPE_KEPT
            }
            loads.applyCurrentSummaries()
            state.update {
                it.copy(
                    loading = false,
                    resolving = false,
                    selectedDetail = null,
                    message = message,
                    error = null,
                )
            }
        }
    }

    fun confirmOwnershipCardOwned() {
        val cardRef = currentOwnershipCardRef() ?: return
        runOwnershipAction(owned = true, cardRef = cardRef)
    }

    fun markOwnershipCardExternal() {
        val cardRef = currentOwnershipCardRef() ?: return
        runOwnershipAction(owned = false, cardRef = cardRef)
    }

    private fun currentOwnershipCardRef(): CardReference? =
        state.value.selectedDetail?.ownershipCard

    private fun runOwnershipAction(owned: Boolean, cardRef: CardReference) {
        launchAction("runOwnershipAction") {
            if (owned) {
                reviewOwnershipWorkflow.confirmCardOwned(cardRef)
            } else {
                reviewOwnershipWorkflow.markCardExternal(cardRef)
            }
            reviewWorkflowService.reconcileOwnershipChange(
                ReviewWorkflowService.OwnershipChange.Card(cardRef),
            )
            val reviewId = state.value.selectedDetail?.id
            if (reviewId != null) {
                val detail = detailLoader.loadDetail(reviewId)
                if (detail == null) {
                    loads.refreshAfterAction(
                        message = ReviewMessage.RESOLVED,
                        closeDetail = true,
                    )
                    return@launchAction
                }
                val pairCandidates = loads.pairCandidatesFor(detail)
                state.update {
                    it.copy(
                        loading = false,
                        resolving = false,
                        selectedDetail = mapper.toDetailUi(detail, pairCandidates),
                        message = ReviewMessage.RESOLVED,
                        error = null,
                    )
                }
                loads.applyCurrentSummaries()
            } else {
                loads.applyCurrentSummaries()
                state.update { it.copy(resolving = false, message = ReviewMessage.RESOLVED) }
            }
        }
    }

    fun resolveSelfTransferPair(partnerReviewId: String) {
        // Use the shown detail so the action locks the buttons at once; the service re-checks both families.
        val detail = state.value.selectedDetail ?: return
        val (outgoingId, incomingId) = when (detail.messageFamily) {
            MessageFamily.TRANSFER_OUT -> detail.id to partnerReviewId
            MessageFamily.TRANSFER_IN -> partnerReviewId to detail.id
            else -> return
        }
        runAction {
            reviewWorkflowService.resolveSelfTransferPair(outgoingId, incomingId)
        }
    }

    /** Locks the buttons and clears the last notice while [block] runs; a failure unlocks them and says so. */
    private fun launchAction(name: String, block: suspend CoroutineScope.() -> Unit) {
        scope.launchLogged(appLogService, AppLogCategories.REVIEW, "Review $name", onError = {
            state.update { it.copy(resolving = false, error = ReviewError.ACTION_FAILED, actionErrorDetail = null) }
        }) {
            state.update { it.copy(resolving = true, error = null, message = null, actionErrorDetail = null) }
            block()
        }
    }

    private fun runAction(action: suspend () -> ReviewWorkflowResult) {
        launchAction("runAction") {
            when (val result = action()) {
                is ReviewWorkflowResult.Success -> {
                    val resolved = result.review.status == ReviewStatus.RESOLVED
                    loads.refreshAfterAction(
                        message = if (resolved) ReviewMessage.RESOLVED else ReviewMessage.STILL_NEEDS_REVIEW,
                        closeDetail = resolved,
                    )
                }
                is ReviewWorkflowResult.Rejected -> {
                    if (result.reason == "transfer_evidence_changed") {
                        val detail = state.value.selectedDetail?.let { detailLoader.loadDetail(it.id) }
                        val candidates = detail?.let { loads.pairCandidatesFor(it) }.orEmpty()
                        val updated = detail?.let { mapper.toDetailUi(it, candidates) }
                        state.update { it.copy(selectedDetail = updated) }
                    }
                    showRejection(result.reason)
                }
            }
        }
    }

    private companion object {
        /** The refusals before the correction is written; after any other one it is kept, only its pass did not finish. */
        val CORRECTION_REFUSALS = setOf("review_not_found", "review_not_required", "raw_sms_already_finalized")
    }
}
