package com.baraa.masroof.presentation.review

import com.baraa.masroof.application.review.ReviewDetailLoader
import com.baraa.masroof.domain.model.ReviewKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** The list reads [ReviewViewModel] and its actions share, applied to the one review state. */
internal class ReviewLoads(
    private val state: MutableStateFlow<ReviewUiState>,
    private val detailLoader: ReviewDetailLoader,
    private val mapper: ReviewPresentationMapper,
) {
    suspend fun refreshAfterAction(
        message: ReviewMessage?,
        closeDetail: Boolean,
    ) {
        val items = loadCurrentItems()
        state.update {
            it.copy(
                loading = false,
                resolving = false,
                items = items,
                informationalDismissCount = items.count { item -> item.dismissibleAsNonFinancial },
                selectedDetail = if (closeDetail) null else it.selectedDetail,
                message = message,
                error = null,
            )
        }
    }

    /** Reads again when the user changed the tab meanwhile, so one tab's rows never show under the other's heading. */
    private suspend fun loadCurrentItems(): List<ReviewListItemUi> {
        while (true) {
            val mode = state.value.listMode
            val summaries = when (mode) {
                ReviewListMode.PENDING -> detailLoader.loadSummaries()
                ReviewListMode.IGNORED -> detailLoader.loadIgnoredSummaries()
            }
            if (state.value.listMode == mode) return summaries.map(mapper::toListItem)
        }
    }

    suspend fun pairCandidatesFor(detail: ReviewDetailLoader.ReviewDetail): List<ReviewListItemUi> =
        if (detail.review.kind == ReviewKind.PENDING_MATCH) {
            detailLoader.loadPairCandidates(detail.review.id).map(mapper::toListItem)
        } else {
            emptyList()
        }

    /** Shows the list of the tab the user is on now, which may not be the one an action started from. */
    suspend fun applyCurrentSummaries() {
        val items = loadCurrentItems()
        state.update {
            it.copy(
                loading = false,
                items = items,
                informationalDismissCount = items.count { item -> item.dismissibleAsNonFinancial },
                error = null,
            )
        }
    }
}
