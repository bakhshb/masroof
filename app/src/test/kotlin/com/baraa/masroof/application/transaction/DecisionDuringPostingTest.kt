package com.baraa.masroof.application.transaction

import androidx.room.withTransaction
import com.baraa.masroof.application.ingestion.ProcessingRecovery
import com.baraa.masroof.application.interpretation.AutomaticInterpretationWriteGuard
import com.baraa.masroof.application.review.IngestionReviewService
import com.baraa.masroof.application.review.ReviewWorkflowResult
import com.baraa.masroof.application.sms.HistoricalDerivedRecovery
import com.baraa.masroof.data.repository.RoomProcessingRetryRepository
import com.baraa.masroof.data.repository.RoomReviewRepository
import com.baraa.masroof.domain.ids.ReviewIdFactory
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ProcessingRetryMode
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.sms.time.InstantClock
import com.baraa.masroof.testsupport.NoOpAppLog
import com.baraa.masroof.testsupport.NoOpHistoricalBatchRecoveryScheduler
import com.baraa.masroof.testsupport.RoomReviewWiring
import com.baraa.masroof.testsupport.noOpOwnershipConfirmation
import com.baraa.masroof.testsupport.noOpOwnershipDiscovery
import com.baraa.masroof.testsupport.noOpReclassificationRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** The user answers "not financial" while a pass is posting the same message: his answer wins. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DecisionDuringPostingTest : ReconciliationTestFixture() {
    private val clock = InstantClock { Instant.parse("2026-08-05T10:00:00Z") }
    private val reviews by lazy { RoomReviewRepository(db.reviewItemDao()) }
    private val retries by lazy { RoomProcessingRetryRepository(db.processingRetryDao()) }
    private val wiring by lazy { RoomReviewWiring(db, clock, processingRecovery = processingRecovery()) }

    /** Runs once, after a pass projected its rows and before its write transaction starts. */
    private var betweenProjectionAndWrite: (suspend () -> Unit)? = null
    private val guarded by lazy {
        val guard = AutomaticInterpretationWriteGuard(wiring.effective, reviews, wiring.decisions, ftRepo,
            inferenceCurrent = { true }, inTransaction = { work -> db.withTransaction { work() } })
        TransactionReconciliationService(rawRepo, ftRepo, wiring.resolver, confirmation, wiring.effective, reviews, wiring.decisions,
            automaticWrite = guard::write,
            inTransaction = { work ->
                betweenProjectionAndWrite?.also { betweenProjectionAndWrite = null }?.invoke()
                db.withTransaction { work() }
            })
    }

    @Test
    fun aDismissalThatArrivesDuringThePass_postsNothing_settlesOnTheRerun_andCanBeRestored() = runBlocking {
        persistEvent(SMS, event("pe-1", SMS, MessageFamily.PURCHASE, money("50.00"), merchant = "SHOP"))
        reviews.upsertRequired(SMS, ReviewKind.NEEDS_REVIEW, listOf("needs_review"), clock.now())
        retries.markRequired(listOf(SMS), clock.now(), ProcessingRetryMode.HISTORICAL_BATCH)
        betweenProjectionAndWrite = {
            val dismissed = wiring.workflow.resolveAsNonFinancial(ReviewIdFactory.fromRawSmsId(SMS))
            assertTrue(dismissed.toString(), dismissed is ReviewWorkflowResult.Success)
        }

        val interrupted = runCatching { recovery().recoverPending() }.exceptionOrNull()

        assertTrue(ftRepo.listAll().isEmpty())
        assertTrue("$interrupted", interrupted is ReconciliationIncompleteException)
        recovery().recoverPending()
        assertEquals(0, guarded.reconcileAffectedRawSmsIds(listOf(SMS)).summary.failed)
        assertTrue(ftRepo.listAll().isEmpty())
        assertEquals(listOf(SMS), reviews.listIgnored().map { it.rawSmsId })
        // The whole table: the repository hides the rows of a dismissed message.
        assertEquals(0, db.query("SELECT rawSmsId FROM processing_retry", null).use { it.count })

        assertTrue(restore().restore(SMS) is RestoreResult.Success)
        assertEquals(FinancialTransactionType.EXPENSE, ftRepo.listAll().single().type)
        val closed = reviews.findByRawSmsId(SMS)
        assertEquals(ReviewResolutionKind.USER_FINANCIAL_TYPE to null, closed?.resolutionKind to closed?.resolvedTransactionId)
    }

    @Test
    fun aDismissalThatFindsTheMessagePostedMeanwhile_isRefused() = runBlocking {
        persistEvent(SMS, event("pe-1", SMS, MessageFamily.PURCHASE, money("50.00"), merchant = "SHOP"))
        reviews.upsertRequired(SMS, ReviewKind.NEEDS_REVIEW, listOf("needs_review"), clock.now())
        var posting: (suspend () -> Unit)? = { guarded.reconcileAffectedRawSmsIds(listOf(SMS)) }
        // The pass commits right after the dismissal read that nothing is posted.
        val racing = RoomReviewWiring(db, clock, ledger = object : FinancialTransactionRepository by ftRepo {
            override suspend fun isRawSmsLinked(rawSmsId: String): Boolean =
                ftRepo.isRawSmsLinked(rawSmsId).also { posting?.also { posting = null }?.invoke() }
        })

        val dismissed = racing.workflow.resolveAsNonFinancial(ReviewIdFactory.fromRawSmsId(SMS))

        assertTrue(dismissed.toString(), dismissed is ReviewWorkflowResult.Rejected)
        assertEquals(1, ftRepo.listAll().size)
        assertTrue(reviews.listIgnored().isEmpty())
        assertEquals(null, wiring.decisions.effectiveFor(SMS).outcome)
    }

    private fun processingRecovery() = ProcessingRecovery(retries, reviews,
        com.baraa.masroof.data.repository.RoomUserDecisionRepository(db), IngestionReviewService(reviews, clock), clock,
        NoOpHistoricalBatchRecoveryScheduler)

    private fun recovery() = HistoricalDerivedRecovery(parsedRepo, retries, noOpOwnershipDiscovery(), guarded, wiring.updater, rawRepo, NoOpAppLog)

    private fun restore() = TransactionRestoreService(
        reviewRepository = reviews,
        userDecisionRepository = wiring.decisions,
        financialTransactionRepository = ftRepo,
        reconciliation = guarded,
        reclassification = TransactionReclassificationService(ftRepo, wiring.effective, wiring.resolver, noOpOwnershipConfirmation(),
            appLogService = NoOpAppLog, persistence = noOpReclassificationRepository(ftRepo)),
        clock = clock,
        appLogService = NoOpAppLog,
        reviewQueueUpdater = wiring.updater,
        processingRecovery = processingRecovery(),
        chooseReviewType = wiring.workflow::resolveAsFinancialType,
    )

    private companion object {
        const val SMS = "sms-1"
    }
}
