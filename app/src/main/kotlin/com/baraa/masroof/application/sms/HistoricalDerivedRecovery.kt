package com.baraa.masroof.application.sms

import com.baraa.masroof.application.logging.AppLogCategories
import com.baraa.masroof.application.logging.AppLogFormatting
import com.baraa.masroof.application.logging.AppLog
import com.baraa.masroof.application.review.ReviewQueueUpdater
import com.baraa.masroof.application.transaction.ReconciliationCompletionPolicy
import com.baraa.masroof.application.transaction.ReconciliationIncompleteException
import com.baraa.masroof.application.transaction.TransactionReconciliationService
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ProcessingRetryMode
import com.baraa.masroof.domain.ownership.OwnershipDiscoveryService
import com.baraa.masroof.domain.repository.ProcessingRetryRepository
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import java.time.Instant

/**
 * One derived pass over the historical retry set.
 *
 * Loads the retry set's ParsedEvents, then runs ownership discovery, scoped
 * reconciliation, and review refresh once. It does not reparse SMS text and does
 * not scan unrelated history. The set is cleared only after the report's failed
 * count is zero and the required review update has finished; a row marked again meanwhile stays. A nonzero failed
 * count leaves the set in place and fails the attempt. A thrown failure does too.
 */
class HistoricalDerivedRecovery(
    private val parsedEventRepository: ParsedEventRepository,
    private val processingRetryRepository: ProcessingRetryRepository,
    private val ownershipDiscovery: OwnershipDiscoveryService,
    private val reconciliation: TransactionReconciliationService,
    private val reviewQueueUpdater: ReviewQueueUpdater,
    private val rawSmsRepository: RawSmsRepository,
    private val appLogService: AppLog,
) {
    suspend fun recoverPending() {
        val ids = processingRetryRepository.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH)
        if (ids.isEmpty()) return
        val marks = processingRetryRepository.marks(ids)
        for (record in parsedEventRepository.listByRawSmsIds(ids)) {
            if (record.event.parseStatus == ParseStatus.NON_FINANCIAL) continue
            ownershipDiscovery.observe(record.event, record.details.loanType)
        }
        val report = reconciliation.reconcileAffectedRawSmsIds(idsInArrivalOrder(ids))
        reviewQueueUpdater.applyReport(report)
        if (!ReconciliationCompletionPolicy.isComplete(report)) {
            val masked = AppLogFormatting.maskId(report.failedRawSmsIds.firstOrNull() ?: ids.first())
            appLogService.error(
                AppLogCategories.INGEST,
                "Derived reconciliation incomplete failures=${report.summary.failed} id=$masked " +
                    "retry_state=retained (ReconciliationIncompleteException)",
            )
            throw ReconciliationIncompleteException(
                failureCount = report.summary.failed,
                maskedRawSmsId = masked,
            )
        }
        processingRetryRepository.clear(marks)
        if (processingRetryRepository.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH).isNotEmpty()) {
            throw IllegalStateException("historical recovery still has retry rows")
        }
    }

    private suspend fun idsInArrivalOrder(ids: List<String>): List<String> {
        val receivedAt = rawSmsRepository.getByIds(ids).associate { it.id to it.receivedAt }
        return ids.sortedWith(compareBy({ receivedAt[it] ?: Instant.MAX }, { it }))
    }
}
