package com.baraa.masroof.application.transaction

import com.baraa.masroof.testsupport.saveCorrection
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.review.EffectiveParsedEventProvider
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.data.repository.RoomAccountRegistryRepository
import com.baraa.masroof.data.repository.RoomCardRegistryRepository
import com.baraa.masroof.data.repository.RoomFinancialTransactionRepository
import com.baraa.masroof.data.repository.RoomLoanRegistryRepository
import com.baraa.masroof.data.repository.RoomParsedEventRepository
import com.baraa.masroof.data.repository.RoomRawSmsRepository
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.ids.TransactionIdFactory
import com.baraa.masroof.domain.matching.TransactionMatcher
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.LoanReference
import com.baraa.masroof.domain.model.LoanType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.testsupport.correction
import com.baraa.masroof.domain.ownership.OwnershipConfirmationService
import com.baraa.masroof.domain.ownership.OwnershipResolver
import com.baraa.masroof.parsing.model.ParsedEventDetails
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.testsupport.CountingFinancialTransactionRepository
import com.baraa.masroof.testsupport.CountingParsedEventRepository
import com.baraa.masroof.testsupport.event
import com.baraa.masroof.testsupport.tx
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs
import com.baraa.masroof.testsupport.noOpEffectiveParsedEventProvider
import com.baraa.masroof.testsupport.EmptyReviewRepository

/**
 * Scoped reconciliation must match full reconciliation on the affected evidence
 * and must not scan every parsed event or every unlinked transfer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ScopedReconciliationTest {
    private val zoneId = ZoneId.of("Asia/Riyadh")
    private lateinit var db: MasroofDatabase
    private lateinit var rawRepo: RoomRawSmsRepository
    private lateinit var parsedDelegate: RoomParsedEventRepository
    private lateinit var ftDelegate: RoomFinancialTransactionRepository
    private lateinit var parsed: CountingParsedEventRepository
    private lateinit var transactions: CountingFinancialTransactionRepository
    private lateinit var confirmation: OwnershipConfirmationService
    private lateinit var loans: RoomLoanRegistryRepository
    private lateinit var reconciliation: TransactionReconciliationService

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rawRepo = RoomRawSmsRepository(db.rawSmsDao())
        parsedDelegate = RoomParsedEventRepository(db.parsedEventDao())
        ftDelegate = RoomFinancialTransactionRepository(db.financialTransactionDao(), db.parsedEventDao())
        parsed = CountingParsedEventRepository(parsedDelegate)
        transactions = CountingFinancialTransactionRepository(ftDelegate)
        val accounts = RoomAccountRegistryRepository.from(db)
        val cards = RoomCardRegistryRepository.from(db)
        loans = RoomLoanRegistryRepository.from(db)
        confirmation = OwnershipConfirmationService(accounts, cards, loans)
        reconciliation = TransactionReconciliationService(
            rawSmsRepository = rawRepo,
            financialTransactionRepository = transactions,
            ownershipResolver = OwnershipResolver(accounts, cards, loans),
            ownershipConfirmationService = confirmation,
            effectiveParsedEventProvider = noOpEffectiveParsedEventProvider(parsed),
            reviewRepository = EmptyReviewRepository(),
            userDecisionRepository = com.baraa.masroof.testsupport.NoOpUserDecisionRepository,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun oneSmsNonTransfer_doesNotLoadAllParsedEvents() = runBlocking {
        persistPurchase("sms-purchase", "pe-purchase", Instant.parse("2026-08-04T09:00:00Z"))
        persistTransfer(
            smsId = "sms-old-transfer",
            eventId = "pe-old-transfer",
            at = Instant.parse("2020-01-01T00:00:00Z"),
            family = MessageFamily.TRANSFER_OUT,
        )
        parsed.reset()
        transactions.reset()

        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-purchase"))

        assertEquals(FinancialTransactionType.EXPENSE, ftDelegate.findByRawSmsId("sms-purchase")?.type)
        assertEquals(null, ftDelegate.findByRawSmsId("sms-old-transfer"))
        assertNoGlobalScan()
        assertEquals(0, parsed.transferCandidateCalls)
        assertTrue(parsed.listByRawSmsIdsCalls > 0)
    }

    @Test
    fun unrelatedTransferHistory_doesNotWidenCandidateQueries() = runBlocking {
        val anchor = Instant.parse("2026-08-04T09:00:00Z")
        persistTransfer("sms-live", "pe-live", anchor, MessageFamily.TRANSFER_OUT)
        repeat(40) { index ->
            persistTransfer(
                smsId = "sms-old-$index",
                eventId = "pe-old-$index",
                at = Instant.parse("2020-01-01T00:00:00Z").plusSeconds(index.toLong()),
                family = MessageFamily.TRANSFER_OUT,
            )
        }
        parsed.reset()
        transactions.reset()

        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-live"))

        assertNoGlobalScan()
        assertTrue(parsed.transferCandidateCalls in 1..4)
    }

    @Test
    fun correctedNonTransfer_loadsEffectiveRowsById() = runBlocking {
        persistPurchase(
            smsId = "sms-corrected",
            eventId = "pe-corrected",
            at = Instant.parse("2026-08-08T09:00:00Z"),
            amount = null,
            status = ParseStatus.REVIEW_REQUIRED,
        )
        db.saveCorrection(
            correction(rawSmsId = "sms-corrected",
                family = null,
                amount = Money.of("42.00", Currency.SAR),
                merchant = null,
                counterparty = null,
                at = Instant.parse("2026-08-08T12:00:00Z"),
            ),
        )
        val scoped = TransactionReconciliationService(
            rawSmsRepository = rawRepo,
            financialTransactionRepository = transactions,
            ownershipResolver = reconciliationOwnership(),
            ownershipConfirmationService = confirmation,
            effectiveParsedEventProvider = EffectiveParsedEventProvider(parsed, com.baraa.masroof.data.repository.RoomUserDecisionRepository(db)),
            reviewRepository = EmptyReviewRepository(),
            userDecisionRepository = com.baraa.masroof.testsupport.NoOpUserDecisionRepository,
        )
        parsed.reset()
        transactions.reset()

        scoped.reconcileAffectedRawSmsIds(listOf("sms-corrected"))

        val posted = ftDelegate.findByRawSmsId("sms-corrected")
        assertEquals(FinancialTransactionType.EXPENSE, posted?.type)
        assertEquals(Money.of("42.00", Currency.SAR), posted?.amount)
        assertNoGlobalScan()
        assertEquals(0, parsed.transferCandidateCalls)
    }

    @Test
    fun transfer_examinesTheBoundedWindowAndLinkedStaleEvidence() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3001"))
        val occurredAt = LocalDateTime.parse("2026-08-07T12:00:00")
        val outAt = Instant.parse("2026-08-07T09:00:00Z")
        persistTransfer(
            smsId = "sms-stale-out",
            eventId = "pe-stale-out",
            at = outAt,
            family = MessageFamily.TRANSFER_OUT,
            source = "3001",
            destination = "3003",
            amount = "4445.67",
            details = ParsedEventDetails(occurredAtLocal = occurredAt),
        )
        reconciliation.reconcileStoredEventsDetailed()
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, ftDelegate.listAll().single().type)

        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3003"))
        val inAt = outAt.plus(TransactionMatcher.TRANSFER_MATCH_WINDOW.multipliedBy(3))
        persistTransfer(
            smsId = "sms-stale-in",
            eventId = "pe-stale-in",
            at = inAt,
            family = MessageFamily.TRANSFER_IN,
            source = "3001",
            destination = "3003",
            amount = "4445.67",
            details = ParsedEventDetails(occurredAtLocal = occurredAt.plusMinutes(2)),
        )
        persistTransfer(
            smsId = "sms-ancient",
            eventId = "pe-ancient",
            at = Instant.parse("2019-01-01T00:00:00Z"),
            family = MessageFamily.TRANSFER_OUT,
            amount = "10.00",
        )
        ftDelegate.save(
            tx(
                id = "tx-ancient",
                type = FinancialTransactionType.EXTERNAL_TRANSFER_OUT,
                occurredAt = Instant.parse("2019-01-01T00:00:00Z"),
                linked = listOf("pe-ancient"),
                occurredAtZone = zoneId.id,
            ),
            listOf("sms-ancient"),
        )
        parsed.reset()
        transactions.reset()

        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-stale-in"))

        val healed = ftDelegate.listAll().single { it.id != "tx-ancient" }
        assertEquals(FinancialTransactionType.SELF_TRANSFER, healed.type)
        assertEquals(setOf("sms-stale-in", "sms-stale-out"), ftDelegate.listRawSmsIds(healed.id).toSet())
        assertEquals("tx-ancient", ftDelegate.findByRawSmsId("sms-ancient")?.id)
        assertNoGlobalScan()
        assertTrue(parsed.transferCandidateCalls > 0)
        assertTrue(parsed.boundedWindows.all { (start, _) -> start.isAfter(Instant.parse("2026-08-01T00:00:00Z")) })
        assertTrue(
            parsed.boundedWindows.all { (start, end) ->
                start.isAfter(Instant.parse("2026-08-01T00:00:00Z")) && end.isAfter(start)
            },
        )
    }

    /** The first message posted alone; the second bank's message 14 minutes later makes both one own transfer. */
    @Test
    fun lateSecondMessageOfAnOwnTransfer_healsThePostedOutsideTransfer() = runBlocking {
        val wallet = AccountReference(Bank("BANK_STC"), "5555")
        val source = AccountReference(Bank.BANK_ALJAZIRA, "3001")
        confirmation.confirmAccountOwned(source)
        confirmation.confirmAccountOwned(wallet)
        val at = Instant.parse("2026-08-06T04:36:00Z")
        val amount = Money.of("80.00", Currency.SAR)
        persist("sms-out", event("pe-out", "sms-out", MessageFamily.TRANSFER_OUT, amount, source = source,
            destination = AccountReference(Bank.UNKNOWN, "9999"), network = BankNetworkType.INTER_BANK, counterparty = "FIRST PERS**"), at)
        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-out"))
        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, ftDelegate.findByRawSmsId("sms-out")?.type)

        persist("sms-in", event("pe-in", "sms-in", MessageFamily.TRANSFER_IN, amount, bank = wallet.bank,
            destination = wallet, counterparty = "FIRST PERSON"), at.plus(Duration.ofMinutes(14)))
        parsed.reset()
        transactions.reset()
        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-in"))

        val row = ftDelegate.listAll().single()
        assertEquals(FinancialTransactionType.SELF_TRANSFER, row.type)
        assertEquals(setOf("sms-in", "sms-out"), ftDelegate.listRawSmsIds(row.id).toSet())
        assertNoGlobalScan()
    }

    /** The dollar message posted a refund alone; the riyal one received hours later makes both the one refund in riyals. */
    @Test
    fun secondMessageOfOneRefund_replacesTheForeignRefund() = runBlocking {
        val card = CardReference(Bank.BANK_ALJAZIRA, "4821")
        RoomCardRegistryRepository.from(db).setOwnership(card, com.baraa.masroof.domain.model.OwnershipStatus.OWNED)
        val at = Instant.parse("2026-08-06T04:36:00Z")
        val details = ParsedEventDetails(availableBalance = Money.of("5000", Currency.SAR), occurredAtLocal = LocalDateTime.parse("2026-08-06T07:36:00"))
        suspend fun refund(id: String, amount: Money, receivedAt: Instant) {
            persist("sms-$id", event("pe-$id", "sms-$id", MessageFamily.REFUND, amount, card = card, merchant = "SAMPLE SHOP",
                direction = com.baraa.masroof.domain.model.MoneyDirection.INCOMING), receivedAt, details)
            parsed.reset()
            transactions.reset()
            reconciliation.reconcileAffectedRawSmsIds(listOf("sms-$id"))
            assertNoGlobalScan()
        }
        refund("usd", Money.of("25", Currency.USD), at)
        assertEquals(Currency.USD, ftDelegate.listAll().single().amount.currency)
        refund("sar", Money.of("96.10", Currency.SAR), at.plus(Duration.ofHours(5)))

        val row = ftDelegate.listAll().single()
        assertEquals(FinancialTransactionType.REFUND, row.type)
        assertEquals(Money.of("96.10", Currency.SAR), row.amount)
        assertEquals(setOf("sms-usd", "sms-sar"), ftDelegate.listRawSmsIds(row.id).toSet())
    }

    @Test
    fun competingLegInsideTwoMatcherWindows_staysUnpaired() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3001"))
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3003"))
        val start = Instant.parse("2026-08-06T04:36:00Z")
        persistTransfer(
            smsId = "sms-a",
            eventId = "pe-a",
            at = start,
            family = MessageFamily.TRANSFER_OUT,
            source = "3001",
            destination = "3003",
        )
        persistTransfer(
            smsId = "sms-b",
            eventId = "pe-b",
            at = start.plus(TransactionMatcher.TRANSFER_MATCH_WINDOW).minus(Duration.ofMinutes(1)),
            family = MessageFamily.TRANSFER_IN,
            source = "3001",
            destination = "3003",
        )
        persistTransfer(
            smsId = "sms-d",
            eventId = "pe-d",
            at = start.plus(TransactionMatcher.TRANSFER_MATCH_WINDOW.multipliedBy(2)).minus(Duration.ofMinutes(2)),
            family = MessageFamily.TRANSFER_OUT,
            source = "3001",
            destination = "3003",
        )

        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-a"))

        assertTrue(
            "Competing intra-bank counterparts must stay unmatched instead of posting one invented self-transfer",
            ftDelegate.listAll().isEmpty(),
        )
        assertEquals(null, ftDelegate.findByRawSmsId("sms-a"))
        assertEquals(null, ftDelegate.findByRawSmsId("sms-b"))
        assertEquals(null, ftDelegate.findByRawSmsId("sms-d"))
        assertNoGlobalScan()
    }

    @Test
    fun localCompetitorOutsideReceiptWindow_matchesFullAndRefusesUniquePair() = runBlocking {
        val aReceived = Instant.parse("2026-08-06T04:36:00Z")
        val bReceived = aReceived.plus(Duration.ofMinutes(4))
        val cReceived = aReceived.plus(Duration.ofDays(2))
        val aLocal = LocalDateTime.parse("2026-08-06T07:36:00")
        val bLocal = aLocal.plusMinutes(2)
        val cLocal = aLocal.plusMinutes(8)
        val receiptSpan = TransactionMatcher.TRANSFER_MATCH_WINDOW.multipliedBy(2)
        assertTrue(Duration.between(aReceived, cReceived).abs() > receiptSpan)
        assertTrue(Duration.between(bReceived, cReceived).abs() > receiptSpan)
        assertTrue(abs(Duration.between(aLocal, cLocal).seconds) <= TransactionMatcher.TRANSFER_MATCH_WINDOW.seconds)
        assertTrue(abs(Duration.between(bLocal, cLocal).seconds) <= TransactionMatcher.TRANSFER_MATCH_WINDOW.seconds)

        val full = ambiguousLocalOutcome(
            scoped = false,
            aReceived = aReceived,
            bReceived = bReceived,
            cReceived = cReceived,
            aLocal = aLocal,
            bLocal = bLocal,
            cLocal = cLocal,
        )
        val scoped = ambiguousLocalOutcome(
            scoped = true,
            aReceived = aReceived,
            bReceived = bReceived,
            cReceived = cReceived,
            aLocal = aLocal,
            bLocal = bLocal,
            cLocal = cLocal,
        )

        assertEquals(full.affected, scoped.affected)
        assertEquals(null, full.affected)
        assertEquals(0, full.multiEvidenceTransfers)
        assertEquals(0, scoped.multiEvidenceTransfers)
        assertEquals(0, scoped.listAllCalls)
        assertEquals(0, scoped.listByTypesCalls)
        assertTrue(scoped.transferCandidateCalls > 0)
    }

    @Test
    fun inWindowNeighbourTransfer_getsWhatAFullPassGivesIt() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "4101"))
        val at = Instant.parse("2026-08-05T09:00:00Z")
        persistTransfer(
            smsId = "sms-affected",
            eventId = "pe-affected",
            at = at,
            family = MessageFamily.TRANSFER_OUT,
            source = "4101",
            destination = "4102",
            amount = "80.00",
            network = BankNetworkType.INTER_BANK,
        )
        persistTransfer(
            smsId = "sms-neighbor",
            eventId = "pe-neighbor",
            at = at.plus(Duration.ofMinutes(5)),
            family = MessageFamily.TRANSFER_OUT,
            source = "4101",
            destination = "9999",
            amount = "11.00",
            network = BankNetworkType.INTER_BANK,
        )

        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-affected"))

        assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, ftDelegate.findByRawSmsId("sms-affected")?.type)
        val scoped = ftDelegate.findByRawSmsId("sms-neighbor")
        db.openHelper.writableDatabase.execSQL("DELETE FROM financial_transaction_raw_sms_link")
        db.openHelper.writableDatabase.execSQL("DELETE FROM financial_transaction")
        reconciliation.reconcileStoredEventsDetailed()
        // The neighbour is in the affected leg's scope, so the scoped pass gives it what a full pass gives it.
        assertEquals(ftDelegate.findByRawSmsId("sms-neighbor"), scoped)
    }

    @Test
    fun scopedReconcile_onAnUnrelatedMessageNearInTime_releasesDoublePostedSelfTransfers() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3001"))
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3003"))
        val at = Instant.parse("2026-09-02T07:00:00Z")
        val legacySms = listOf("sms-leg-out-a", "sms-leg-out-b", "sms-leg-in-a", "sms-leg-in-b")
        val families = listOf(
            MessageFamily.TRANSFER_OUT,
            MessageFamily.TRANSFER_OUT,
            MessageFamily.TRANSFER_IN,
            MessageFamily.TRANSFER_IN,
        )
        legacySms.forEachIndexed { index, smsId ->
            persistTransfer(
                smsId = smsId,
                eventId = "pe-$smsId",
                at = at.plusSeconds(index.toLong()),
                family = families[index],
                source = "3001",
                destination = "3003",
                amount = "2000.00",
            )
            ftDelegate.save(
                tx(
                    id = "tx-$smsId",
                    type = FinancialTransactionType.SELF_TRANSFER,
                    occurredAt = at.plusSeconds(index.toLong()),
                    linked = listOf("pe-$smsId"),
                    source = FinancialContainerIdFactory.accountId(Bank.BANK_ALJAZIRA, "3001"),
                    occurredAtZone = zoneId.id,
                ).copy(
                    amount = Money.of("2000.00", Currency.SAR),
                    destinationContainerId = FinancialContainerIdFactory.accountId(Bank.BANK_ALJAZIRA, "3003"),
                ),
                listOf(smsId),
            )
        }
        persistTransfer(
            smsId = "sms-new-unrelated",
            eventId = "pe-new-unrelated",
            at = at,
            family = MessageFamily.TRANSFER_OUT,
            source = "3001",
            destination = "9999",
            amount = "11.00",
            network = BankNetworkType.INTER_BANK,
        )
        parsed.reset()
        transactions.reset()

        val report = reconciliation.reconcileAffectedRawSmsIds(listOf("sms-new-unrelated"))

        // The new message shares only the time (other amount, account and network), but the scope is time-based: it
        // reaches the double-posted legs, so the scoped pass releases them as a full pass would.
        assertEquals(0, parsed.listAllCalls)
        assertEquals(0, report.summary.failed)
        assertTrue(legacySms.all { ftDelegate.findByRawSmsId(it) == null })
        assertTrue(legacySms.all { it in report.reviewCandidates.map { candidate -> candidate.rawSmsId } })
        assertEquals(5, parsedDelegate.listAll().size)
        assertTrue(legacySms.all { rawRepo.getById(it) != null })
    }

    @Test
    fun fullReconcile_remainsAvailableForMaintenance() = runBlocking {
        persistPurchase("sms-purchase", "pe-purchase", Instant.parse("2026-08-04T09:00:00Z"))
        parsed.reset()
        transactions.reset()

        reconciliation.reconcileStoredEventsDetailed()

        assertTrue(parsed.listAllCalls > 0)
        assertEquals(FinancialTransactionType.EXPENSE, ftDelegate.findByRawSmsId("sms-purchase")?.type)
    }

    @Test
    fun staleFee_upgradesWithoutListingEveryTransaction() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3001"))
        loans.observe(LoanReference(Bank.BANK_ALJAZIRA, LoanType.PERSONAL), "sms-loan")
        persistPurchase("sms-other", "pe-other", Instant.parse("2024-01-01T00:00:00Z"))
        reconciliation.reconcileStoredEventsDetailed()
        persistTransfer(
            smsId = "sms-loan",
            eventId = "evt-loan",
            at = Instant.parse("2026-08-27T01:10:00Z"),
            family = MessageFamily.FINANCING_INSTALLMENT,
            source = "3001",
            amount = "3036.11",
            details = ParsedEventDetails(loanType = LoanType.PERSONAL),
            counterparty = "تمويل شخصي",
        )
        ftDelegate.save(
            tx(
                id = TransactionIdFactory.fromRawSmsIds(listOf("sms-loan")),
                type = FinancialTransactionType.FEE,
                amount = "3036.11",
                occurredAt = Instant.parse("2026-08-27T01:10:00Z"),
                linked = listOf("evt-loan"),
                source = FinancialContainerIdFactory.accountId(Bank.BANK_ALJAZIRA, "3001"),
                counterparty = "تمويل شخصي",
                occurredAtZone = zoneId.id,
            ),
            listOf("sms-loan"),
        )
        parsed.reset()
        transactions.reset()

        reconciliation.reconcileAffectedRawSmsIds(listOf("sms-loan"))

        assertEquals(FinancialTransactionType.LOAN_REPAYMENT, ftDelegate.findByRawSmsId("sms-loan")?.type)
        assertNoGlobalScan()
        assertEquals(FinancialTransactionType.EXPENSE, ftDelegate.findByRawSmsId("sms-other")?.type)
    }

    private suspend fun ambiguousLocalOutcome(
        scoped: Boolean,
        aReceived: Instant,
        bReceived: Instant,
        cReceived: Instant,
        aLocal: LocalDateTime,
        bLocal: LocalDateTime,
        cLocal: LocalDateTime,
    ): AmbiguousLocalOutcome {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val raw = RoomRawSmsRepository(database.rawSmsDao())
            val parsedEvents = RoomParsedEventRepository(database.parsedEventDao())
            val financial = RoomFinancialTransactionRepository(
                database.financialTransactionDao(),
                database.parsedEventDao(),
            )
            val countedParsed = CountingParsedEventRepository(parsedEvents)
            val countedFinancial = CountingFinancialTransactionRepository(financial)
            val accounts = RoomAccountRegistryRepository.from(database)
            val cards = RoomCardRegistryRepository.from(database)
            val loanRegistry = RoomLoanRegistryRepository.from(database)
            val ownership = OwnershipConfirmationService(accounts, cards, loanRegistry)
            ownership.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3001"))
            ownership.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3003"))
            val service = TransactionReconciliationService(
                rawSmsRepository = raw,
                financialTransactionRepository = countedFinancial,
                ownershipResolver = OwnershipResolver(accounts, cards, loanRegistry),
                ownershipConfirmationService = ownership,
                effectiveParsedEventProvider = noOpEffectiveParsedEventProvider(countedParsed),
                reviewRepository = EmptyReviewRepository(),
                userDecisionRepository = com.baraa.masroof.testsupport.NoOpUserDecisionRepository,
            )
            persistTransfer(
                smsId = "sms-local-a",
                eventId = "pe-local-a",
                at = aReceived,
                family = MessageFamily.TRANSFER_OUT,
                source = "3001",
                destination = "3003",
                details = ParsedEventDetails(occurredAtLocal = aLocal),
                raw = raw,
                parsedEvents = parsedEvents,
            )
            persistTransfer(
                smsId = "sms-local-b",
                eventId = "pe-local-b",
                at = bReceived,
                family = MessageFamily.TRANSFER_IN,
                source = "3001",
                destination = "3003",
                details = ParsedEventDetails(occurredAtLocal = bLocal),
                raw = raw,
                parsedEvents = parsedEvents,
            )
            persistTransfer(
                smsId = "sms-local-c",
                eventId = "pe-local-c",
                at = cReceived,
                family = MessageFamily.TRANSFER_OUT,
                source = "3001",
                destination = "3003",
                details = ParsedEventDetails(occurredAtLocal = cLocal),
                raw = raw,
                parsedEvents = parsedEvents,
            )
            countedParsed.reset()
            countedFinancial.reset()
            if (scoped) {
                service.reconcileAffectedRawSmsIds(listOf("sms-local-a"))
            } else {
                service.reconcileStoredEventsDetailed()
            }
            val affected = financial.findByRawSmsId("sms-local-a")
            val multiEvidence = financial.listAll().count { financial.listRawSmsIds(it.id).size > 1 }
            return AmbiguousLocalOutcome(
                affected = affected?.let { posted ->
                    AffectedPosting(
                        type = posted.type,
                        amount = posted.amount,
                        rawSmsIds = financial.listRawSmsIds(posted.id).toSet(),
                        linkedParsedEventIds = posted.linkedParsedEventIds,
                    )
                },
                multiEvidenceTransfers = multiEvidence,
                listAllCalls = countedParsed.listAllCalls,
                listByTypesCalls = countedFinancial.listByTypesCalls,
                transferCandidateCalls = countedParsed.transferCandidateCalls,
            )
        } finally {
            database.close()
        }
    }

    private fun assertNoGlobalScan() {
        assertEquals(0, parsed.listAllCalls)
        assertEquals(0, transactions.listAllCalls)
        assertEquals(0, transactions.listByTypesCalls)
    }

    private fun reconciliationOwnership(): OwnershipResolver {
        val accounts = RoomAccountRegistryRepository.from(db)
        val cards = RoomCardRegistryRepository.from(db)
        return OwnershipResolver(accounts, cards, loans)
    }

    private suspend fun persistPurchase(
        smsId: String,
        eventId: String,
        at: Instant,
        amount: String? = "51.99",
        status: ParseStatus = ParseStatus.SUCCESS,
    ) {
        persist(
            smsId = smsId,
            at = at,
            event = event(
                id = eventId,
                rawSmsId = smsId,
                family = MessageFamily.PURCHASE,
                amount = amount?.let { Money.of(it, Currency.SAR) },
                status = status,
                merchant = "Keeta",
            ),
        )
    }

    private suspend fun persistTransfer(
        smsId: String,
        eventId: String,
        at: Instant,
        family: MessageFamily,
        source: String? = "3001",
        destination: String? = "3003",
        amount: String = "80.00",
        network: BankNetworkType = BankNetworkType.INTRA_BANK,
        details: ParsedEventDetails = ParsedEventDetails(),
        counterparty: String? = null,
        raw: RoomRawSmsRepository = rawRepo,
        parsedEvents: RoomParsedEventRepository = parsedDelegate,
    ) {
        persist(
            smsId = smsId,
            at = at,
            details = details,
            raw = raw,
            parsedEvents = parsedEvents,
            event = event(
                id = eventId,
                rawSmsId = smsId,
                family = family,
                amount = Money.of(amount, Currency.SAR),
                source = source?.let { AccountReference(Bank.BANK_ALJAZIRA, it) },
                destination = destination?.let { AccountReference(Bank.BANK_ALJAZIRA, it) },
                network = network,
                counterparty = counterparty,
            ),
        )
    }

    private suspend fun persist(
        smsId: String,
        event: ParsedEvent,
        at: Instant,
        details: ParsedEventDetails = ParsedEventDetails(),
        raw: RoomRawSmsRepository = rawRepo,
        parsedEvents: RoomParsedEventRepository = parsedDelegate,
    ) {
        val body = "body-$smsId"
        raw.insertIfAbsent(
            RawSms(
                id = smsId,
                sender = "AlJazira",
                body = body,
                receivedAt = at,
                deviceMessageId = smsId,
                bodyHash = SmsBodyHasher.sha256Hex(body),
            ),
        )
        parsedEvents.save(event, details)
    }

    private data class AffectedPosting(
        val type: FinancialTransactionType,
        val amount: Money,
        val rawSmsIds: Set<String>,
        val linkedParsedEventIds: List<String>,
    )

    private data class AmbiguousLocalOutcome(
        val affected: AffectedPosting?,
        val multiEvidenceTransfers: Int,
        val listAllCalls: Int,
        val listByTypesCalls: Int,
        val transferCandidateCalls: Int,
    )
}
