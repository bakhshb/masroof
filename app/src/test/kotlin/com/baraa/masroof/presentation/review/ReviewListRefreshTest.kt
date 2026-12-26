package com.baraa.masroof.presentation.review

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.review.ReviewDetailLoader
import com.baraa.masroof.application.review.ReviewOwnershipWorkflow
import com.baraa.masroof.application.review.ReviewWorkflowService
import com.baraa.masroof.application.transaction.TransactionReclassificationService
import com.baraa.masroof.application.transaction.TransactionRestoreService
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.data.repository.RoomCardRegistryRepository
import com.baraa.masroof.data.repository.RoomFinancialTransactionRepository
import com.baraa.masroof.data.repository.RoomParsedEventRepository
import com.baraa.masroof.data.repository.RoomRawSmsRepository
import com.baraa.masroof.data.repository.RoomReviewRepository
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.MoneyDirection
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.FinancialTransactionSaveResult
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.sms.time.InstantClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.Executor
import com.baraa.masroof.testsupport.NoOpAppLog
import com.baraa.masroof.testsupport.noOpOwnershipConfirmation
import com.baraa.masroof.testsupport.noOpProcessingRecovery
import com.baraa.masroof.testsupport.noOpReclassificationRepository

/**
 * Opening the review list and reloading it after a resolved action reads the queue.
 * Those paths do not run [ReviewWorkflowService.refreshReviewQueue].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReviewListRefreshTest {
    private val dispatcher = StandardTestDispatcher()
    private val clock = InstantClock { Instant.parse("2026-08-11T12:00:00Z") }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun refresh_readsTheQueueAndLeavesOlderHistoryUnposted() = runTest {
        World().use { world ->
            world.confirmCardOwned("7384")
            world.persistPurchase(smsId = "sms-old", eventId = "pe-old", amount = "19.00", last4 = "7384")
            world.requireReview("sms-review", "needs a person")
            world.parsed.reset()

            world.viewModel.refresh()
            advanceUntilIdle()

            assertEquals(listOf("sms-review"), world.viewModel.uiState.value.items.map { it.id.substringAfter("review:") })
            assertNull(world.viewModel.uiState.value.error)
            assertEquals(0, world.parsed.listAllCalls)
            assertNull(world.transactions.findByRawSmsId("sms-old"))
        }
    }

    @Test
    fun resolvedActionReload_doesNotRunFullReconciliation() = runTest {
        World().use { world ->
            world.confirmCardOwned("7384")
            world.persistPurchase(smsId = "sms-old", eventId = "pe-old", amount = "19.00", last4 = "7384")
            val reviewId = world.requireReview("sms-review", "needs a person")
            world.parsed.reset()
            val viewModel = world.viewModel

            viewModel.openDetail(reviewId)
            advanceUntilIdle()
            viewModel.resolveAsIgnored()
            advanceUntilIdle()

            assertTrue(viewModel.uiState.value.items.isEmpty())
            assertEquals(ReviewMessage.RESOLVED, viewModel.uiState.value.message)
            assertNull(viewModel.uiState.value.error)
            assertEquals(0, world.parsed.listAllCalls)
            assertNull(world.transactions.findByRawSmsId("sms-old"))
        }
    }

    @Test
    fun dismissAllInformational_reloadsWithoutFullReconciliation() = runTest {
        World().use { world ->
            world.persistPurchase(
                smsId = "sms-notice",
                eventId = "pe-notice",
                amount = null,
                last4 = null,
                family = MessageFamily.NON_FINANCIAL,
            )
            world.requireReview("sms-notice", "non_financial_or_informational_message")
            world.persistPurchase(smsId = "sms-old", eventId = "pe-old", amount = "8.00", last4 = "7384")
            world.parsed.reset()

            world.viewModel.dismissAllInformational()
            advanceUntilIdle()

            assertTrue(world.viewModel.uiState.value.items.isEmpty())
            assertEquals(ReviewMessage.RESOLVED, world.viewModel.uiState.value.message)
            assertEquals(0, world.parsed.listAllCalls)
            assertNull(world.transactions.findByRawSmsId("sms-old"))
        }
    }

    @Test
    fun dismissAllInformational_showsTheListOfTheTabHeMovedTo() = runTest {
        World().use { world ->
            world.persistPurchase("sms-notice", "pe-notice", amount = null, last4 = null, family = MessageFamily.NON_FINANCIAL)
            world.requireReview("sms-notice", "non_financial_or_informational_message")
            world.requireReview("sms-waiting", "needs a person")

            // He changes the tab while the action reads its last list, and the new tab's own read ends first.
            val lastRead = world.parsed.holdListRead(after = 1)
            world.viewModel.dismissAllInformational()
            advanceUntilIdle()
            world.viewModel.setListMode(ReviewListMode.IGNORED)
            advanceUntilIdle()
            lastRead.complete(Unit)
            advanceUntilIdle()

            assertEquals(listOf("sms-notice"), world.viewModel.uiState.value.items.map { it.id.substringAfter("review:") })
            assertEquals(false, world.viewModel.uiState.value.resolving)
        }
    }

    @Test
    fun aMessageSettledByOpeningItClosesInsteadOfOfferingChoices() = runTest {
        World().use { world ->
            val id = world.requireReview("sms-read-again", "missing_amount")
            world.reparse = { world.reviewRepo.markResolved(id, ReviewResolutionKind.AUTO_NO_LONGER_REQUIRED, clock.now(), null) }

            world.viewModel.openDetail(id)
            advanceUntilIdle()

            assertNull(world.viewModel.uiState.value.selectedDetail)
            assertEquals(ReviewMessage.RESOLVED, world.viewModel.uiState.value.message)

            // A message he ignored is resolved before it is opened: its detail still opens, so he can restore it.
            world.reparse = {}
            world.viewModel.openDetail(id)
            advanceUntilIdle()
            assertEquals(id, world.viewModel.uiState.value.selectedDetail?.id)
        }
    }

    @Test
    fun aMessageSettledByOpeningItDoesNotCloseTheOneOpenedAfterIt() = runTest {
        World().use { world ->
            val settled = world.requireReview("sms-read-again", "missing_amount")
            val next = world.requireReview("sms-next", "needs a person")
            world.reparse = { world.reviewRepo.markResolved(settled, ReviewResolutionKind.AUTO_NO_LONGER_REQUIRED, clock.now(), null) }
            val listRead = world.parsed.holdListRead(after = 0)

            world.viewModel.openDetail(settled)
            advanceUntilIdle()
            world.viewModel.openDetail(next)
            advanceUntilIdle()
            listRead.complete(Unit)
            advanceUntilIdle()

            assertEquals(next, world.viewModel.uiState.value.selectedDetail?.id)
        }
    }

    @Test
    fun ownershipFollowUp_reconcilesTheCardWithoutFullHistory() = runTest {
        World().use { world ->
            world.persistPurchase(smsId = "sms-owned", eventId = "pe-owned", amount = "12.00", last4 = "7384")
            world.persistPurchase(smsId = "sms-other", eventId = "pe-other", amount = "9.00", last4 = "1111")
            val reviewId = world.requireReview("sms-owned", "purchase_instrument_ownership_unknown")
            world.parsed.reset()
            val viewModel = world.viewModel

            viewModel.openDetail(reviewId)
            advanceUntilIdle()
            assertEquals("7384", viewModel.uiState.value.selectedDetail?.ownershipCard?.last4)
            viewModel.confirmOwnershipCardOwned()
            advanceUntilIdle()

            assertNull(viewModel.uiState.value.error)
            assertEquals(0, world.parsed.listAllCalls)
            assertEquals(com.baraa.masroof.domain.model.FinancialTransactionType.EXPENSE, world.transactions.findByRawSmsId("sms-owned")!!.type)
            assertNull(world.transactions.findByRawSmsId("sms-other"))
        }
    }

    @Test
    fun ignoredRow_showsSenderReasonAndHidesCodeDigits() = runTest {
        World().use { world ->
            val body = "رمز التحقق 4821 لا تشاركه"
            world.rawRepo.insertIfAbsent(RawSms("sms-otp", "AlJazira", body, Instant.parse("2026-08-10T09:30:00Z"), "sms-otp", SmsBodyHasher.sha256Hex(body)))
            world.persistPurchase(smsId = "sms-otp", eventId = "pe-otp", amount = null, last4 = null, family = MessageFamily.OTP)
            val reviewId = world.requireReview("sms-otp", "user_ignored_transaction")
            world.reviewRepo.markResolved(id = reviewId, resolutionKind = ReviewResolutionKind.USER_NON_FINANCIAL,
                resolvedAt = clock.now(), resolvedTransactionId = null)

            world.viewModel.setListMode(ReviewListMode.IGNORED)
            advanceUntilIdle()

            val row = world.viewModel.uiState.value.items.single()
            assertEquals("AlJazira", row.sender)
            assertEquals("رمز التحقق •••• لا تشاركه", row.smsBody)
            assertEquals(com.baraa.masroof.R.string.review_ignored_reason_otp, row.ignoredReasonRes)
        }
    }

    @Test
    fun restoreFollowUp_doesNotRunFullReconciliation() = runTest {
        World().use { world ->
            world.confirmCardOwned("7384")
            world.persistPurchase(smsId = "sms-buy", eventId = "pe-buy", amount = "40.00", last4 = "7384")
            world.persistPurchase(smsId = "sms-old", eventId = "pe-old", amount = "9.00", last4 = "1111")
            val reviewId = world.requireReview("sms-buy", "user_ignored_transaction")
            world.reviewRepo.markResolved(
                id = reviewId,
                resolutionKind = ReviewResolutionKind.USER_NON_FINANCIAL,
                resolvedAt = clock.now(),
                resolvedTransactionId = null,
            )
            world.parsed.reset()
            val viewModel = world.viewModel

            viewModel.openDetail(reviewId)
            advanceUntilIdle()
            viewModel.restoreIgnoredMessage()
            advanceUntilIdle()

            assertEquals(ReviewMessage.RESTORED, viewModel.uiState.value.message)
            assertNull(viewModel.uiState.value.error)
            assertEquals(0, world.parsed.listAllCalls)
            assertEquals(com.baraa.masroof.domain.model.FinancialTransactionType.EXPENSE, world.transactions.findByRawSmsId("sms-buy")!!.type)
            assertNull(world.transactions.findByRawSmsId("sms-old"))
        }
    }

    @Test
    fun restoreWithARejectedType_keepsTheRowAndSaysTheTypeWasKept() = runTest {
        World().use { world ->
            world.confirmCardOwned("7384")
            world.persistPurchase(smsId = "sms-buy", eventId = "pe-buy", amount = "40.00", last4 = "7384")
            val reviewId = world.requireReview("sms-buy", "user_ignored_transaction")
            world.reviewRepo.markResolved(reviewId, ReviewResolutionKind.USER_NON_FINANCIAL, clock.now(), null)
            val viewModel = world.viewModel

            viewModel.openDetail(reviewId)
            advanceUntilIdle()
            viewModel.restoreIgnoredMessage(com.baraa.masroof.domain.model.FinancialTransactionType.LOAN_REPAYMENT)
            advanceUntilIdle()

            assertEquals(ReviewMessage.RESTORED_TYPE_KEPT, viewModel.uiState.value.message)
            assertNull(viewModel.uiState.value.error)
            assertEquals(com.baraa.masroof.domain.model.FinancialTransactionType.EXPENSE, world.transactions.findByRawSmsId("sms-buy")!!.type)
        }
    }

    @Test
    fun correctionFollowUp_readsTheQueueWithoutFullReconciliation() = runTest {
        World().use { world ->
            world.confirmCardOwned("7384")
            world.persistPurchase(smsId = "sms-buy", eventId = "pe-buy", amount = null, last4 = "7384")
            world.persistPurchase(smsId = "sms-old", eventId = "pe-old", amount = "9.00", last4 = "1111")
            val reviewId = world.requireReview("sms-buy", "missing_amount")
            world.parsed.reset()

            val corrected = world.workflow.applyCorrection(
                reviewId = reviewId,
                correctedAmount = Money.of("46.85", Currency.SAR),
            )
            val summaries = world.loader.loadSummaries()

            assertTrue(corrected is com.baraa.masroof.application.review.ReviewWorkflowResult.Success)
            assertTrue(summaries.none { it.review.rawSmsId == "sms-buy" && it.review.status.name == "REQUIRED" })
            assertEquals(0, world.parsed.listAllCalls)
            assertNull(world.transactions.findByRawSmsId("sms-old"))
        }
    }

    @Test
    fun aCorrectedAmount_postsAndTheNoticeSaysSo() = runTest {
        World().use { world ->
            val id = world.openWaitingPurchase("wrong-amount")
            val read = world.parsed.findByRawSmsId("wrong-amount")
            val message = world.rawRepo.getById("wrong-amount")

            world.viewModel.correct(ReviewCorrectionDraft(amountText = "٤٦٫٨٥"))
            advanceUntilIdle()

            assertEquals(Money.of("46.85", Currency.SAR), world.transactions.findByRawSmsId("wrong-amount")?.amount)
            assertEquals(ReviewMessage.CORRECTED, world.viewModel.uiState.value.message)
            assertNull(world.viewModel.uiState.value.selectedDetail)
            assertEquals(ReviewResolutionKind.USER_CORRECTION, world.reviewRepo.getById(id)!!.resolutionKind)
            assertNull("only the changed value is sent", world.decisions.effectiveFor("wrong-amount").corrections.single().merchant)
            assertEquals(read, world.parsed.findByRawSmsId("wrong-amount"))
            assertEquals(message, world.rawRepo.getById("wrong-amount"))
        }
    }

    @Test
    fun aCorrectedMerchantAlone_staysInReviewWithItsNewName_andALaterAmountPostsBoth() = runTest {
        World().use { world ->
            val id = world.openWaitingPurchase("wrong-merchant")

            world.viewModel.correct(ReviewCorrectionDraft(merchantText = "Bakery"))
            advanceUntilIdle()

            assertEquals(ReviewMessage.CORRECTION_PENDING, world.viewModel.uiState.value.message)
            assertEquals(id, world.viewModel.uiState.value.selectedDetail?.id)
            assertEquals("Bakery", world.viewModel.uiState.value.selectedDetail?.merchant)
            assertNull(world.transactions.findByRawSmsId("wrong-merchant"))

            world.viewModel.correct(ReviewCorrectionDraft(amountText = "30"))
            advanceUntilIdle()

            val posted = world.transactions.findByRawSmsId("wrong-merchant")
            assertEquals(Money.of("30", Currency.SAR) to "Bakery", posted?.amount to posted?.merchant)
        }
    }

    @Test
    fun aMessageSettledMeanwhile_refusesTheCorrectionAndKeepsTheDetail() = runTest {
        World().use { world ->
            val id = world.openWaitingPurchase("settled")
            world.reviewRepo.markResolved(id, ReviewResolutionKind.AUTO_NO_LONGER_REQUIRED, clock.now(), null)

            world.viewModel.correct(ReviewCorrectionDraft(amountText = "30"))
            advanceUntilIdle()

            val state = world.viewModel.uiState.value
            assertEquals("review_not_required", state.actionErrorDetail)
            assertEquals(ReviewError.ACTION_FAILED, state.error)
            assertEquals(id to false, state.selectedDetail?.id to state.resolving)
            assertTrue(world.decisions.effectiveFor("settled").corrections.isEmpty())
        }
    }

    @Test
    fun aSavedCorrectionWhosePostingFailed_isShownAsSavedAndNotAsRefused() = runTest {
        World().use { world ->
            world.openWaitingPurchase("conflict")
            world.failSaves = true

            world.viewModel.correct(ReviewCorrectionDraft(amountText = "30"))
            advanceUntilIdle()

            val state = world.viewModel.uiState.value
            assertEquals(ReviewMessage.CORRECTION_INCOMPLETE, state.message)
            assertNull(state.error)
            assertEquals(Money.of("30", Currency.SAR), state.selectedDetail?.amount)
        }
    }

    @Test
    fun aCorrectionThatPosted_isShownAsRecorded_evenWhenTheReviewListUpdateFailed() = runTest {
        World().use { world ->
            val id = world.openWaitingPurchase("posted")
            world.failQueueUpdate = true

            world.viewModel.correct(ReviewCorrectionDraft(amountText = "30"))
            advanceUntilIdle()

            assertEquals(Money.of("30", Currency.SAR), world.transactions.findByRawSmsId("posted")?.amount)
            assertEquals(ReviewMessage.CORRECTED, world.viewModel.uiState.value.message)
            assertNull(world.viewModel.uiState.value.selectedDetail)
            assertEquals("protected like any corrected row", ReviewResolutionKind.USER_CORRECTION, world.reviewRepo.getById(id)!!.resolutionKind)
        }
    }

    @Test
    fun correctionIsOfferedOnlyForAWaitingMessageThatWasRead() = runTest {
        World().use { world ->
            suspend fun offered(id: String): Boolean? {
                world.viewModel.openDetail(id)
                advanceUntilIdle()
                return world.viewModel.uiState.value.selectedDetail?.showCorrectionAction
            }
            val waiting = world.openWaitingPurchase("waiting")
            assertEquals(true, offered(waiting))
            assertEquals(false, offered(world.requireReview("never-read", "processing_error")))
            world.reviewRepo.markResolved(waiting, ReviewResolutionKind.USER_NON_FINANCIAL, clock.now(), null)
            assertEquals(false, offered(waiting))
        }
    }

    @Test
    fun choosingABank_keepsAMessageThatStillWaitsOpen_andClosesOneItSettled() = runTest {
        World().use { world ->
            val id = world.requireReview("which-bank", "ambiguous_bank_route")
            world.viewModel.openDetail(id)
            advanceUntilIdle()
            world.viewModel.selectBank("D360")
            advanceUntilIdle()
            world.viewModel.uiState.value.let {
                assertEquals(Triple(id, ReviewMessage.STILL_NEEDS_REVIEW, false), Triple(it.selectedDetail?.id, it.message, it.resolving))
            }

            world.reparse = { world.reviewRepo.markResolved(id, ReviewResolutionKind.AUTO_NO_LONGER_REQUIRED, clock.now(), null) }
            world.viewModel.selectBank("D360")
            advanceUntilIdle()
            world.viewModel.uiState.value.let {
                assertEquals(Triple(null, ReviewMessage.RESOLVED, false), Triple(it.selectedDetail, it.message, it.resolving))
                assertTrue(it.items.isEmpty())
            }
        }
    }

    @Test
    fun anExternalActionUsesTheDisplayedDirectionAndReloadsChangedEvidenceWithoutPosting() = runTest {
        World().use { world ->
            world.persistPurchase("changed", "changed-event", "20.00", null, family=MessageFamily.TRANSFER_IN)
            val id=world.requireReview("changed", "transfer_pending_match")
            world.viewModel.openDetail(id)
            advanceUntilIdle()
            assertEquals(MessageFamily.TRANSFER_IN,world.viewModel.uiState.value.selectedDetail!!.messageFamily)
            val stored=world.parsed.findByRawSmsId("changed")!!
            world.parsed.save(stored.event.copy(messageFamily=MessageFamily.TRANSFER_OUT),stored.details)
            world.viewModel.resolveAsExternalTransfer(id,com.baraa.masroof.application.review.ExternalTransferDirection.INCOMING)
            advanceUntilIdle()
            assertEquals("transfer_evidence_changed",world.viewModel.uiState.value.actionErrorDetail)
            assertEquals(MessageFamily.TRANSFER_OUT,world.viewModel.uiState.value.selectedDetail!!.messageFamily)
            assertNull(world.transactions.findByRawSmsId("changed"))
            assertEquals(com.baraa.masroof.domain.model.ReviewStatus.REQUIRED,world.reviewRepo.getById(id)!!.status)
        }
    }

    @Test
    fun selfTransferPair_locksActionsBeforeReadingTheDatabase() = runTest {
        World().use { world ->
            world.persistPurchase("pair-out", "pair-out-event", "20.00", null, family = MessageFamily.TRANSFER_OUT)
            world.persistPurchase("pair-in", "pair-in-event", "20.00", null, family = MessageFamily.TRANSFER_IN)
            val outId = world.requireReview("pair-out", "transfer_pending_match")
            val inId = world.requireReview("pair-in", "transfer_pending_match")
            world.viewModel.openDetail(outId)
            advanceUntilIdle()

            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            world.parsed.findGate = gate
            world.viewModel.resolveSelfTransferPair(inId)
            runCurrent()

            assertTrue(world.viewModel.uiState.value.resolving)
            gate.complete(Unit)
            advanceUntilIdle()
        }
    }

    @Test
    fun returnFromPatternApprovalKeepsPendingDetailUntilProcessingActuallyResolvesIt() = runTest {
        World().use { world ->
            val id = world.requireReview("approval-return", "unsupported_format")
            world.viewModel.openDetail(id)
            advanceUntilIdle()
            world.parsed.reset()
            world.viewModel.refreshAfterPatternApproval()
            advanceUntilIdle()
            assertEquals(id, world.viewModel.uiState.value.selectedDetail?.id)
            assertNull(world.viewModel.uiState.value.message)
            assertNull(world.transactions.findByRawSmsId("approval-return"))
            world.viewModel.refreshAfterPatternApproval()
            world.viewModel.closeDetail()
            advanceUntilIdle()
            assertNull(world.viewModel.uiState.value.selectedDetail)
            world.viewModel.openDetail(id)
            advanceUntilIdle()
            world.reviewRepo.markResolved(id, ReviewResolutionKind.USER_FINANCIAL_TYPE, clock.now(), null)
            world.viewModel.refreshAfterPatternApproval()
            advanceUntilIdle()
            assertNull(world.viewModel.uiState.value.selectedDetail)
            assertTrue(world.viewModel.uiState.value.items.isEmpty())
            assertEquals(ReviewMessage.RESOLVED, world.viewModel.uiState.value.message)
            assertEquals(0, world.parsed.listAllCalls)
        }
    }

    private inner class World : AutoCloseable {
        private val clock = InstantClock { Instant.parse("2026-08-11T12:00:00Z") }
        private val db: MasroofDatabase = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            MasroofDatabase::class.java,
        )
            .allowMainThreadQueries()
            .setQueryExecutor(Executor { it.run() })
            .setTransactionExecutor(Executor { it.run() })
            .build()
        val rawRepo = RoomRawSmsRepository(db.rawSmsDao())
        val parsed = CountingParsedEvents(RoomParsedEventRepository(db.parsedEventDao()))
        var failSaves = false
        var failQueueUpdate = false
        private val room = RoomFinancialTransactionRepository(db.financialTransactionDao(), db.parsedEventDao())
        private val financial = object : FinancialTransactionRepository by room {
            override suspend fun save(transaction: FinancialTransaction, rawSmsIds: Collection<String>) =
                if (failSaves) FinancialTransactionSaveResult.Conflict(rawSmsIds.first(), "existing") else room.save(transaction, rawSmsIds)
        }
        val transactions = financial
        val reviewRepo = RoomReviewRepository(db.reviewItemDao())
        private val wiring = com.baraa.masroof.testsupport.RoomReviewWiring(
            db = db,
            clock = clock,
            raw = rawRepo,
            parsed = parsed,
            ledger = financial,
            reviews = reviewRepo,
            reviewQueueReviews = object : ReviewRepository by reviewRepo {
                override suspend fun findByRawSmsId(rawSmsId: String): ReviewItem? {
                    check(!failQueueUpdate) { "synthetic" }
                    return reviewRepo.findByRawSmsId(rawSmsId)
                }
            },
            reconcileWithConfirmation = true,
            ioDispatcher = Dispatchers.Unconfined,
        )
        private val cards = RoomCardRegistryRepository.from(db)
        private val confirmation = wiring.confirmation
        private val resolver = wiring.resolver
        private val effective = wiring.effective
        private val reconciliation = wiring.reconciliation
        private val updater = wiring.updater
        val workflow = wiring.workflow
        val decisions = wiring.decisions
        val loader = ReviewDetailLoader(workflow, rawRepo, effective, wiring.decisions, provenance = { null })
        var reparse: suspend (String) -> Unit = {}
        val viewModel = ReviewViewModel(
            reviewWorkflowService = workflow,
            detailLoader = loader,
            reviewOwnershipWorkflow = ReviewOwnershipWorkflow(cards, confirmation),
            transactionRestoreService = TransactionRestoreService(
                reviewRepository = reviewRepo,
                userDecisionRepository = com.baraa.masroof.data.repository.RoomUserDecisionRepository(db),
                financialTransactionRepository = financial,
                reconciliation = reconciliation,
                reclassification = TransactionReclassificationService(
                    financialTransactionRepository = financial,
                    effectiveParsedEventProvider = effective,
                    ownershipResolver = resolver,
                    appLogService = NoOpAppLog,
                    ownershipConfirmationService = noOpOwnershipConfirmation(),
                    persistence = noOpReclassificationRepository(financial),
                ),
                clock = clock,
                reviewQueueUpdater = updater,
                appLogService = NoOpAppLog,
                processingRecovery = noOpProcessingRecovery(),
                chooseReviewType = workflow::resolveAsFinancialType,
            ),
            reparseStoredSms = { reparse(it) },
            selectBankAndReparse = { rawSmsId, _ -> reparse(rawSmsId) },
            appLocaleRepository = com.baraa.masroof.testsupport.FakeAppLocaleRepository("en"),
        )

        suspend fun confirmCardOwned(last4: String) {
            confirmation.confirmCardOwned(CardReference(Bank.BANK_ALJAZIRA, last4))
        }

        /** A purchase whose reading was not trusted, open on its detail. */
        suspend fun openWaitingPurchase(smsId: String): String {
            confirmCardOwned("7384")
            persistPurchase(smsId, "pe-$smsId", amount = "8340.50", last4 = "7384", status = ParseStatus.REVIEW_REQUIRED)
            return requireReview(smsId, "parse_review_required").also(viewModel::openDetail).also { dispatcher.scheduler.advanceUntilIdle() }
        }

        suspend fun requireReview(rawSmsId: String, reason: String): String {
            if (rawRepo.getById(rawSmsId) == null) {
                val body = "body-$rawSmsId"
                rawRepo.insertIfAbsent(
                    RawSms(
                        id = rawSmsId,
                        sender = "AlJazira",
                        body = body,
                        receivedAt = Instant.parse("2026-08-10T09:30:00Z"),
                        deviceMessageId = rawSmsId,
                        bodyHash = SmsBodyHasher.sha256Hex(body),
                    ),
                )
            }
            return reviewRepo.upsertRequired(
                rawSmsId = rawSmsId,
                kind = ReviewKind.NEEDS_REVIEW,
                reasons = listOf(reason),
                now = clock.now(),
            ).id
        }

        suspend fun persistPurchase(
            smsId: String,
            eventId: String,
            amount: String?,
            last4: String?,
            family: MessageFamily = MessageFamily.PURCHASE,
            status: ParseStatus = ParseStatus.SUCCESS,
        ) {
            val body = "body-$smsId"
            rawRepo.insertIfAbsent(
                RawSms(
                    id = smsId,
                    sender = "AlJazira",
                    body = body,
                    receivedAt = Instant.parse("2019-01-01T10:00:00Z"),
                    deviceMessageId = smsId,
                    bodyHash = SmsBodyHasher.sha256Hex(body),
                ),
            )
            parsed.save(
                ParsedEvent(
                    id = eventId,
                    rawSmsId = smsId,
                    bank = Bank.BANK_ALJAZIRA,
                    messageFamily = family,
                    direction = MoneyDirection.OUTGOING,
                    amount = amount?.let { Money.of(it, Currency.SAR) },
                    purchaseChannel = null,
                    sourceAccountRef = null,
                    destinationAccountRef = null,
                    cardRef = last4?.let { CardReference(Bank.BANK_ALJAZIRA, it) },
                    merchant = "Shop",
                    counterparty = null,
                    occurredAt = null,
                    bankNetworkType = null,
                    confidence = Confidence(1.0),
                    parseStatus = status,
                ),
            )
        }

        override fun close() {
            db.close()
        }
    }

    private class CountingParsedEvents(
        private val delegate: ParsedEventRepository,
    ) : ParsedEventRepository by delegate {
        var listAllCalls: Int = 0
        var findGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        private val listGates = ArrayDeque<kotlinx.coroutines.CompletableDeferred<Unit>?>()

        /** Holds one list read, the one after [after] more, until the returned gate completes. */
        fun holdListRead(after: Int) = kotlinx.coroutines.CompletableDeferred<Unit>().also { gate ->
            repeat(after) { listGates += null }
            listGates += gate
        }

        override suspend fun listByRawSmsIds(rawSmsIds: Collection<String>): List<ParsedEventRecord> {
            val rows = delegate.listByRawSmsIds(rawSmsIds)
            listGates.removeFirstOrNull()?.await()
            return rows
        }

        override suspend fun findByRawSmsId(rawSmsId: String): ParsedEventRecord? {
            findGate?.await()
            return delegate.findByRawSmsId(rawSmsId)
        }

        fun reset() {
            listAllCalls = 0
        }

        override suspend fun listAll(): List<ParsedEventRecord> {
            listAllCalls += 1
            return delegate.listAll()
        }
    }
}
