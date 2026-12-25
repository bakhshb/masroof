package com.baraa.masroof.application.maintenance

import com.baraa.masroof.domain.assembly.TransactionAssembler
import com.baraa.masroof.testsupport.saveCorrection
import com.baraa.masroof.testsupport.latestCorrectionFor
import com.baraa.masroof.testsupport.TestSmsBodies.PURCHASE_BODY
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.ingestion.ProcessingRecovery
import com.baraa.masroof.application.sms.HistoricalDerivedRecovery
import com.baraa.masroof.application.review.EffectiveParsedEventProvider
import com.baraa.masroof.application.review.IngestionReviewService
import com.baraa.masroof.application.review.ReviewQueueUpdater
import com.baraa.masroof.application.transaction.TransactionReconciliationService
import com.baraa.masroof.bank.BankSmsRegistry
import com.baraa.masroof.testsupport.EngineFixtureParser
import com.baraa.masroof.testsupport.engineFixtureAdapter
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.data.repository.RoomAccountRegistryRepository
import com.baraa.masroof.data.repository.RoomCardRegistryRepository
import com.baraa.masroof.data.repository.RoomFinancialTransactionRepository
import com.baraa.masroof.data.repository.RoomParsedEventRepository
import com.baraa.masroof.data.repository.RoomProcessingRetryRepository
import com.baraa.masroof.data.repository.RoomRawSmsRepository
import com.baraa.masroof.data.repository.RoomReviewRepository
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ProcessingRetryMode
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.model.ReviewStatus
import com.baraa.masroof.testsupport.correction
import com.baraa.masroof.domain.ownership.OwnershipResolver
import com.baraa.masroof.domain.repository.NoOpLoanRegistryRepository
import com.baraa.masroof.testsupport.SmsParseGateway
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.sms.time.InstantClock
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.processRawSmsUseCaseOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import com.baraa.masroof.testsupport.NoOpAppLog
import com.baraa.masroof.testsupport.noOpOwnershipConfirmation
import com.baraa.masroof.testsupport.noOpOwnershipDiscovery

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StoredSmsReprocessorTest {

    private lateinit var db: MasroofDatabase
    private lateinit var rawRepo: RoomRawSmsRepository
    private lateinit var parsedRepo: RoomParsedEventRepository
    private lateinit var ftRepo: RoomFinancialTransactionRepository
    private lateinit var reviewRepo: RoomReviewRepository
    private lateinit var correctionRepo: com.baraa.masroof.data.repository.RoomUserDecisionRepository
    private lateinit var cards: RoomCardRegistryRepository
    private lateinit var reconciliation: TransactionReconciliationService
    private lateinit var reviewQueueUpdater: ReviewQueueUpdater
    private lateinit var ingestionReviews: IngestionReviewService
    private lateinit var retries: RoomProcessingRetryRepository
    private val clock = InstantClock { Instant.parse("2026-08-11T12:00:00Z") }
    private var scheduledRecoveries = 0
    private val recoveryScheduling by lazy {
        ProcessingRecovery(retries, reviewRepo, correctionRepo, ingestionReviews, clock, { scheduledRecoveries++ })
    }

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rawRepo = RoomRawSmsRepository(db.rawSmsDao())
        parsedRepo = RoomParsedEventRepository(db.parsedEventDao())
        ftRepo = RoomFinancialTransactionRepository(db.financialTransactionDao(), db.parsedEventDao())
        reviewRepo = RoomReviewRepository(db.reviewItemDao())
        correctionRepo = com.baraa.masroof.data.repository.RoomUserDecisionRepository(db)
        cards = RoomCardRegistryRepository.from(db)
        cards.setOwnership(CardReference(Bank.BANK_ALJAZIRA, "7271"), OwnershipStatus.OWNED)
        reconciliation = TransactionReconciliationService(
            rawSmsRepository = rawRepo,
            financialTransactionRepository = ftRepo,
            ownershipResolver = OwnershipResolver(
                RoomAccountRegistryRepository.from(db),
                cards,
                NoOpLoanRegistryRepository,
            ),
            effectiveParsedEventProvider = EffectiveParsedEventProvider(parsedRepo, com.baraa.masroof.data.repository.RoomUserDecisionRepository(db)),
            reviewRepository = reviewRepo,
            userDecisionRepository = com.baraa.masroof.data.repository.RoomUserDecisionRepository(db),
            ownershipConfirmationService = noOpOwnershipConfirmation(),
        )
        reviewQueueUpdater = ReviewQueueUpdater(reviewRepo, ftRepo, clock)
        ingestionReviews = IngestionReviewService(reviewRepo, clock)
        retries = RoomProcessingRetryRepository(db.processingRetryDao())
        Unit
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun storedRawSmsWithoutParsedEvent_isRetried() = runBlocking {
        val raw = purchase("android-sms:orphan")
        rawRepo.insertIfAbsent(raw)
        assertNull(parsedRepo.findByRawSmsId(raw.id))

        val result = reprocessor(EngineFixtureParser()).reprocessAll()

        assertEquals(ReparseAllStoredEventsResult(refreshedCount = 1, failedCount = 0), result)
        val record = parsedRepo.findByRawSmsId(raw.id)!!
        assertEquals(ParseStatus.SUCCESS, record.event.parseStatus)
        assertEquals(Money.of("51.99", Currency.SAR), record.event.amount)
        assertEquals(1, db.rawSmsDao().listIdsByReceivedAt().size)
        assertEquals(FinancialTransactionType.EXPENSE, ftRepo.findByRawSmsId(raw.id)!!.type)
    }

    @Test
    fun previouslyUnsupported_recoversAndAutoResolvesIngestionReview() = runBlocking {
        // As an older version stored it: the evidence and a direct review, no parsed event.
        val raw = purchase("android-sms:was-unsupported")
        rawRepo.insertIfAbsent(raw)
        ingestionReviews.requireReview(raw.id, TransactionAssembler.REASON_UNSUPPORTED_FORMAT)
        assertEquals(ReviewStatus.REQUIRED, reviewRepo.findByRawSmsId(raw.id)!!.status)

        reprocessor(EngineFixtureParser()).reprocessAll()

        assertNotNull(parsedRepo.findByRawSmsId(raw.id))
        assertEquals(1, db.rawSmsDao().listIdsByReceivedAt().size)
        val review = reviewRepo.findByRawSmsId(raw.id)!!
        assertEquals(ReviewStatus.RESOLVED, review.status)
        assertEquals(ReviewResolutionKind.AUTO_NO_LONGER_REQUIRED, review.resolutionKind)
        assertNotNull(ftRepo.findByRawSmsId(raw.id))
    }

    @Test
    fun reprocessing_isIdempotent() = runBlocking {
        rawRepo.insertIfAbsent(purchase("android-sms:a"))
        rawRepo.insertIfAbsent(purchase("android-sms:b", at = Instant.parse("2026-08-04T10:00:00Z")))
        val reprocessor = reprocessor(EngineFixtureParser())

        val first = reprocessor.reprocessAll()
        val transactionsAfterFirst = ftRepo.listAll().sortedBy { it.id }
        val second = reprocessor.reprocessAll()

        assertEquals(first, second)
        assertEquals(2, db.rawSmsDao().listIdsByReceivedAt().size)
        assertEquals(2, db.parsedEventDao().listAll().size)
        assertEquals(transactionsAfterFirst, ftRepo.listAll().sortedBy { it.id })
    }

    @Test
    fun bulkReprocessing_defersDerivedProcessingUntilSingleRefresh() = runBlocking {
        rawRepo.insertIfAbsent(purchase("android-sms:batch-a"))
        rawRepo.insertIfAbsent(
            purchase("android-sms:batch-b", at = Instant.parse("2026-08-04T10:00:00Z")),
        )
        var refreshCalls = 0
        val processor = StoredSmsReprocessor(
            rawSmsRepository = rawRepo,
            processRawSms = useCase(EngineFixtureParser()),
            refreshDerivedState = {
                refreshCalls++
                // Parsing the backlog must not reconcile each row on the way through.
                assertTrue(ftRepo.listAll().isEmpty())
                reviewQueueUpdater.applyReport(reconciliation.reconcileStoredEventsDetailed())
            },
            processingRetryRepository = retries,
            processingRecovery = recoveryScheduling,
            appLogService = NoOpAppLog,
        )

        val result = processor.reprocessAll()

        assertEquals(ReparseAllStoredEventsResult(refreshedCount = 2, failedCount = 0), result)
        assertEquals(1, refreshCalls)
        assertEquals(2, ftRepo.listAll().size)
    }

    @Test
    fun reprocessing_preservesCorrectionsAndTransactionLinks() = runBlocking {
        val raw = purchase("android-sms:linked")
        useCase(EngineFixtureParser()).ingest(raw)
        val linked = ftRepo.findByRawSmsId(raw.id)!!
        db.saveCorrection(
            correction(rawSmsId = raw.id,
                family = null,
                amount = null,
                merchant = "Keeta Corrected",
                counterparty = null,
                at = clock.now(),
            ),
        )

        reprocessor(EngineFixtureParser()).reprocessAll()

        val after = ftRepo.findByRawSmsId(raw.id)!!
        assertEquals(linked.id, after.id)
        assertEquals(linked.type, after.type)
        assertEquals(1, ftRepo.listAll().size)
        assertNotNull(correctionRepo.latestCorrectionFor(raw.id))
        assertEquals(
            "Keeta Corrected",
            EffectiveParsedEventProvider(parsedRepo, com.baraa.masroof.data.repository.RoomUserDecisionRepository(db)).findEffectiveByRawSmsId(raw.id)!!.event.merchant,
        )
    }

    @Test
    fun interruptedDerivedPass_keepsHistoricalMarkers_andSuccessClearsThem() = runBlocking {
        rawRepo.insertIfAbsent(purchase("android-sms:m-a"))
        rawRepo.insertIfAbsent(purchase("android-sms:m-b", at = Instant.parse("2026-08-04T10:00:00Z")))

        val interrupted = runCatching {
            reprocessor(EngineFixtureParser()) { throw CancellationException("stopped") }.reprocessAll()
        }

        assertTrue(interrupted.exceptionOrNull() is CancellationException)
        assertEquals(
            setOf("android-sms:m-a", "android-sms:m-b"),
            retries.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH).toSet(),
        )
        assertEquals(1, scheduledRecoveries)

        reprocessor(EngineFixtureParser()).reprocessAll()

        assertEquals("a finished run needs no recovery", 1, scheduledRecoveries)
        assertTrue(retries.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH).isEmpty())
        assertEquals(2, ftRepo.listAll().size)
    }

    @Test
    fun closingTheScreenAfterTwoRows_schedulesTheRecoveryThatPostsBoth() = runBlocking {
        for (day in 3..5) rawRepo.insertIfAbsent(purchase("android-sms:cut-$day", at = Instant.parse("2026-08-0${day}T10:00:00Z")))
        var parsed = 0
        lateinit var run: Job
        val parser = SmsParseGateway { input ->
            if (++parsed == 3) run.cancel()
            EngineFixtureParser().parse(input)
        }
        run = launch(Dispatchers.IO, CoroutineStart.LAZY) { reprocessor(parser).reprocessAll() }

        run.join()

        assertTrue(run.isCancelled)
        assertEquals(2, db.parsedEventDao().listAll().size)
        assertTrue(ftRepo.listAll().isEmpty())
        assertEquals(1, scheduledRecoveries)
        HistoricalDerivedRecovery(parsedRepo, retries, noOpOwnershipDiscovery(), reconciliation, reviewQueueUpdater, rawRepo, NoOpAppLog)
            .recoverPending()
        assertEquals(2, ftRepo.listAll().size)
    }

    @Test
    fun failedReparse_keepsItsHistoricalMarker() = runBlocking {
        rawRepo.insertIfAbsent(purchase("android-sms:keep"))
        runCatching { reprocessor(EngineFixtureParser()) { throw CancellationException("stopped") }.reprocessAll() }
        assertEquals(
            setOf("android-sms:keep"),
            retries.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH).toSet(),
        )

        val result = reprocessor(SmsParseGateway { throw IllegalStateException("boom") }).reprocessAll()

        assertEquals(1, result.failedCount)
        assertEquals(
            setOf("android-sms:keep"),
            retries.listRetryableRawSmsIds(ProcessingRetryMode.HISTORICAL_BATCH).toSet(),
        )
    }

    @Test
    fun parserFailure_countsAsFailed_andKeepsEvidence() = runBlocking {
        val raw = purchase("android-sms:still-broken")
        rawRepo.insertIfAbsent(raw)
        val result = reprocessor(SmsParseGateway { throw IllegalStateException("boom") }).reprocessAll()
        assertEquals(ReparseAllStoredEventsResult(refreshedCount = 0, failedCount = 1), result)
        assertEquals(raw, rawRepo.getById(raw.id))
        assertEquals(listOf("processing_error"), reviewRepo.findByRawSmsId(raw.id)!!.reasons)
    }

    private fun useCase(pipeline: SmsParseGateway) = processRawSmsUseCaseOf(
        rawSmsRepository = rawRepo,
        parsedEventRepository = parsedRepo,
        bankSmsRegistry = BankSmsRegistry(listOf(engineFixtureAdapter(pipeline = pipeline))),
        reconciliation = reconciliation,
        reviewQueueUpdater = reviewQueueUpdater,
        ingestionReviewService = ingestionReviews,
    )

    private fun reprocessor(
        pipeline: SmsParseGateway,
        refreshDerivedState: suspend () -> Unit = {
            reviewQueueUpdater.applyReport(reconciliation.reconcileStoredEventsDetailed())
        },
    ) = StoredSmsReprocessor(
        rawSmsRepository = rawRepo,
        processRawSms = useCase(pipeline),
        refreshDerivedState = refreshDerivedState,
        processingRetryRepository = retries,
        processingRecovery = recoveryScheduling,
        appLogService = NoOpAppLog,
    )

    private fun purchase(id: String, at: Instant = Instant.parse("2026-08-03T14:32:00Z")): RawSms {
        val body = PURCHASE_BODY
        return RawSms(
            id = id,
            sender = "AlJazira",
            body = body,
            receivedAt = at,
            deviceMessageId = id.substringAfter(':'),
            bodyHash = SmsBodyHasher.sha256Hex(body),
        )
    }
}
