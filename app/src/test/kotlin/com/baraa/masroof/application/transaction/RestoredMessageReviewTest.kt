package com.baraa.masroof.application.transaction

import com.baraa.masroof.application.ingestion.ProcessingRecovery
import com.baraa.masroof.application.review.IngestionReviewService
import com.baraa.masroof.application.review.ReviewWorkflowResult
import com.baraa.masroof.application.sms.HistoricalDerivedRecovery
import com.baraa.masroof.data.repository.RoomProcessingRetryRepository
import com.baraa.masroof.data.repository.RoomReviewRepository
import com.baraa.masroof.domain.ids.ReviewIdFactory
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ProcessingRetryMode
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.parsing.model.ParsedEventDetails
import com.baraa.masroof.sms.time.InstantClock
import com.baraa.masroof.testsupport.NoOpAppLog
import com.baraa.masroof.testsupport.NoOpHistoricalBatchRecoveryScheduler
import com.baraa.masroof.testsupport.RoomReviewWiring
import com.baraa.masroof.testsupport.noOpOwnershipConfirmation
import com.baraa.masroof.testsupport.noOpOwnershipDiscovery
import com.baraa.masroof.testsupport.noOpReclassificationRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant

/** A message restored from the ignored list is in the ledger or in the review list, never in neither. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestoredMessageReviewTest : ReconciliationTestFixture() {
    private val clock = InstantClock { Instant.parse("2026-08-05T10:00:00Z") }
    private val mine = AccountReference(Bank.BANK_ALJAZIRA, "3001")
    private val reviews by lazy { RoomReviewRepository(db.reviewItemDao()) }
    private val retries by lazy { RoomProcessingRetryRepository(db.processingRetryDao()) }

    /** While true, a pass cannot read its messages and throws. */
    private var passFails = false
    private val wiring by lazy {
        RoomReviewWiring(db, clock, raw = object : RawSmsRepository by rawRepo {
            override suspend fun receivedAtByIds(ids: Collection<String>) =
                if (passFails) throw IOException("storage unavailable") else rawRepo.receivedAtByIds(ids)
        })
    }
    private val reviewId = ReviewIdFactory.fromRawSmsId(SMS)

    @Test
    fun aRestoredUnreadMessage_staysInReviewUntilHeIgnoresItAgain() = runBlocking {
        ignoreUnreadMessage()

        assertEquals(RestoreResult.AwaitingReview, restore().restore(SMS))
        assertWaitsAsUnread()
        assertEquals(UserDecisionKind.RESTORE, wiring.decisions.effectiveFor(SMS).outcome?.kind)
        wiring.workflow.refreshReviewQueue()
        assertWaitsAsUnread()

        assertTrue(wiring.workflow.resolveAsNonFinancial(reviewId) is ReviewWorkflowResult.Success)
        wiring.workflow.refreshReviewQueue()
        assertEquals(listOf(SMS), reviews.listIgnored().map { it.rawSmsId })
        assertTrue(reviews.listRequired().isEmpty())
        assertTrue(ftRepo.listAll().isEmpty())
    }

    @Test
    fun aRestoredMessage_closesWithTheTypeHePicksInReview() = runBlocking {
        ignoreUnreadMessage()
        restore().restore(SMS)

        val picked = wiring.workflow.resolveAsFinancialType(reviewId, FinancialTransactionType.EXPENSE)

        assertTrue(picked.toString(), picked is ReviewWorkflowResult.Success)
        assertClosedByItsTransaction(FinancialTransactionType.EXPENSE)
    }

    @Test
    fun aRestoredMessage_closesWhenALaterPassPostsIt() = runBlocking {
        ignoreUnreadMessage()
        restore().restore(SMS)
        // A new pattern reads the same message.
        parsedRepo.save(event("pe-1", SMS, MessageFamily.PURCHASE, money("250.00"), source = mine, merchant = "SHOP"), ParsedEventDetails())

        wiring.workflow.refreshReviewQueue()

        assertClosedByItsTransaction(FinancialTransactionType.EXPENSE)
    }

    @Test
    fun theTypeChosenOnRestore_postsTheMessage_orLeavesItInReviewWhenItCannot() = runBlocking {
        ignoreUnreadMessage()
        val result = restore().restore(SMS, FinancialTransactionType.EXPENSE)
        assertEquals(RestoreResult.Success(ftRepo.listAll().single()), result)
        assertClosedByItsTransaction(FinancialTransactionType.EXPENSE)

        db.clearAllTables()
        ignoreUnreadMessage(amount = null)
        assertEquals(RestoreResult.AwaitingReview, restore().restore(SMS, FinancialTransactionType.EXPENSE))
        assertWaitsAsUnread()
        assertTrue(ftRepo.listAll().isEmpty())
    }

    @Test
    fun aRestoreWhosePassFailed_waitsInReview_andTheRecoveryPassKeepsItThere() = runBlocking {
        ignoreUnreadMessage()
        passFails = true
        assertEquals(RestoreResult.AwaitingReview, restore().restore(SMS))
        assertEquals(listOf(SMS), reviews.listRequired().map { it.rawSmsId })
        assertEquals(listOf(SMS), retries.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH))

        passFails = false
        recovery().recoverPending()

        assertWaitsAsUnread()
        assertTrue(retries.listRetryableRawSmsIds().isEmpty())
    }

    @Test
    fun aMessageStrandedByAnOlderVersion_returnsToReviewOnTheNextPassThatNamesIt() = runBlocking {
        ignoreUnreadMessage()
        // What restore() used to leave behind: a resolved review, no transaction and no list showing it.
        wiring.decisions.recordWith(UserDecision(SMS, UserDecisionKind.RESTORE, clock.now()), { null }) {
            reviews.markResolved(reviewId, ReviewResolutionKind.USER_FINANCIAL_TYPE, clock.now(), null)
        }
        assertTrue(reviews.listRequired().isEmpty())

        wiring.workflow.refreshReviewQueue()

        assertWaitsAsUnread()
    }

    /** A bank message whose text no pattern reads, marked not financial by mistake. */
    private suspend fun ignoreUnreadMessage(amount: String? = "250.00") {
        confirmation.confirmAccountOwned(mine)
        persistEvent(SMS, event("pe-1", SMS, MessageFamily.UNKNOWN, amount?.let(::money), source = mine, status = ParseStatus.UNSUPPORTED))
        wiring.workflow.refreshReviewQueue()
        assertTrue(wiring.workflow.resolveAsNonFinancial(reviewId) is ReviewWorkflowResult.Success)
    }

    private suspend fun assertWaitsAsUnread() {
        val review = reviews.listRequired().single()
        assertEquals(SMS, review.rawSmsId)
        assertEquals(ReviewKind.NEEDS_REVIEW, review.kind)
        assertEquals(listOf("unknown_message_family"), review.reasons)
        assertNull(review.resolutionKind)
        assertNull(review.resolvedAt)
    }

    private suspend fun assertClosedByItsTransaction(type: FinancialTransactionType) {
        val posted = ftRepo.listAll().single()
        assertEquals(type, posted.type)
        assertEquals(money("250.00"), posted.amount)
        assertTrue(reviews.listRequired().isEmpty())
        assertEquals(posted.id, reviews.findByRawSmsId(SMS)?.resolvedTransactionId)
    }

    private fun restore() = TransactionRestoreService(
        reviewRepository = reviews,
        userDecisionRepository = wiring.decisions,
        financialTransactionRepository = ftRepo,
        reconciliation = wiring.reconciliation,
        reclassification = TransactionReclassificationService(ftRepo, wiring.effective, wiring.resolver, noOpOwnershipConfirmation(),
            appLogService = NoOpAppLog, persistence = noOpReclassificationRepository(ftRepo)),
        clock = clock,
        appLogService = NoOpAppLog,
        reviewQueueUpdater = wiring.updater,
        processingRecovery = ProcessingRecovery(retries, reviews, wiring.decisions, IngestionReviewService(reviews, clock), clock,
            NoOpHistoricalBatchRecoveryScheduler),
        chooseReviewType = wiring.workflow::resolveAsFinancialType,
    )

    private fun recovery() = HistoricalDerivedRecovery(
        parsedEventRepository = parsedRepo,
        processingRetryRepository = retries,
        ownershipDiscovery = noOpOwnershipDiscovery(),
        reconciliation = wiring.reconciliation,
        reviewQueueUpdater = wiring.updater,
        rawSmsRepository = rawRepo,
        appLogService = NoOpAppLog,
    )

    private companion object {
        const val SMS = "sms-1"
    }
}
