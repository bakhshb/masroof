package com.baraa.masroof.application.dashboard

import com.baraa.masroof.testsupport.EmptyRawSmsRepository
import com.baraa.masroof.testsupport.EmptyParsedEventRepository
import com.baraa.masroof.testsupport.FakeAppLocaleRepository
import com.baraa.masroof.testsupport.FakeFinancialTransactionRepository
import com.baraa.masroof.testsupport.FakeReviewRepo
import com.baraa.masroof.testsupport.StubAccountRegistryRepository
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.period.FinancialPeriod
import com.baraa.masroof.domain.period.FinancialPeriodPolicy
import com.baraa.masroof.domain.repository.LoanRegistryRepository
import com.baraa.masroof.domain.repository.AccountRegistryRepository
import com.baraa.masroof.domain.repository.CardRegistryRepository
import com.baraa.masroof.testsupport.NoOpCardRegistryRepository
import com.baraa.masroof.testsupport.NoOpCommitmentRepository
import com.baraa.masroof.testsupport.WriteRejectingFinancialTransactionRepository
import com.baraa.masroof.domain.model.ExchangeRateSource
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.parsing.model.ParsedEventDetails
import com.baraa.masroof.testsupport.tx
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class DashboardServiceTest {
    private val zone = ZoneId.of("Asia/Riyadh")
    private val clock = Clock.fixed(Instant.parse("2026-08-11T08:00:00Z"), zone)
    private val account = "account:bank_aljazira:3001"
    private val otherAccount = "account:bank_aljazira:3002"

    @Test
    fun visaPurchaseAndCardPayment_regression() = runBlocking {
        val period = FinancialPeriodPolicy.periodContaining(LocalDate.parse("2026-08-11"))
        val start = FinancialPeriodPolicy.toInclusiveStartInstant(period.startDate, zone)
        val ftRepo = FakeFinancialTransactionRepository(
            listOf(
                tx("e1", FinancialTransactionType.EXPENSE, "100", occurredAt = start.plusSeconds(3600)),
                tx("p1", FinancialTransactionType.CREDIT_CARD_PAYMENT, "100", source = account, occurredAt = start.plusSeconds(7200)),
            ),
        )
        val service = dashboardService(ftRepo, FakeReviewRepo())
        val overview = service.loadOverview(period)
        assertEquals("100.00", overview.shownSpending())
        assertEquals(Money.of("100.00", Currency.SAR), overview.currentAccount.outflow.creditCardPayments)
        assertEquals(2, overview.summary.transactionCount)
    }

    @Test
    fun selfTransfer_regression() = runBlocking {
        val period = FinancialPeriodPolicy.periodContaining(LocalDate.parse("2026-08-11"))
        val start = FinancialPeriodPolicy.toInclusiveStartInstant(period.startDate, zone)
        val service = dashboardService(
            FakeFinancialTransactionRepository(
                listOf(tx("s1", FinancialTransactionType.SELF_TRANSFER, "500", source = account, dest = otherAccount, occurredAt = start.plusSeconds(10))),
            ),
            FakeReviewRepo(),
        )
        val overview = service.loadOverview(period)
        assertEquals(Money.of("500.00", Currency.SAR), overview.currentAccount.outflow.selfTransfersOut)
        assertEquals(Money.of("500.00", Currency.SAR), overview.currentAccount.inflow.selfTransfersIn)
        assertEquals("0.00", overview.shownSpending())
        assertEquals(Money.zero(Currency.SAR), overview.currentAccount.inflow.coreTotal)
    }

    @Test
    fun wifeExternalTransferIn_notIncome() = runBlocking {
        val period = FinancialPeriodPolicy.periodContaining(LocalDate.parse("2026-08-11"))
        val start = FinancialPeriodPolicy.toInclusiveStartInstant(period.startDate, zone)
        val service = dashboardService(
            FakeFinancialTransactionRepository(
                listOf(
                    tx(
                        id = "w1",
                        type = FinancialTransactionType.EXTERNAL_TRANSFER_IN,
                        amount = "250",
                        dest = account,
                        occurredAt = start.plusSeconds(10),
                        counterparty = "wife",
                    ),
                ),
            ),
            FakeReviewRepo(),
        )
        val overview = service.loadOverview(period)
        assertEquals(Money.of("250.00", Currency.SAR), overview.currentAccount.inflow.externalTransfersIn)
        assertEquals(Money.zero(Currency.SAR), overview.currentAccount.inflow.salary)
        assertEquals(Money.zero(Currency.SAR), overview.currentAccount.inflow.otherIncome)
    }

    @Test
    fun reviewRequiredCount_usesRequiredOnly() = runBlocking {
        val period = FinancialPeriod(
            startDate = LocalDate.parse("2026-07-27"),
            endDateExclusive = LocalDate.parse("2026-08-27"),
        )
        val service = dashboardService(
            FakeFinancialTransactionRepository(emptyList()),
            FakeReviewRepo(requiredCount = 3),
        )
        val overview = service.loadOverview(period)
        assertEquals(3, overview.summary.reviewRequiredCount)
    }

    @Test
    fun periodBoundaries_includeStartExcludeEnd() = runBlocking {
        val period = FinancialPeriod(
            startDate = LocalDate.parse("2026-07-27"),
            endDateExclusive = LocalDate.parse("2026-08-27"),
        )
        val start = FinancialPeriodPolicy.toInclusiveStartInstant(period.startDate, zone)
        val end = FinancialPeriodPolicy.toExclusiveEndInstant(period.endDateExclusive, zone)
        val service = dashboardService(
            FakeFinancialTransactionRepository(
                listOf(
                    tx("before", FinancialTransactionType.EXPENSE, "1", occurredAt = start.minusSeconds(1)),
                    tx("start", FinancialTransactionType.EXPENSE, "2", occurredAt = start),
                    tx("inside", FinancialTransactionType.EXPENSE, "3", occurredAt = start.plusSeconds(100)),
                    tx("end", FinancialTransactionType.EXPENSE, "4", occurredAt = end),
                    tx("after", FinancialTransactionType.EXPENSE, "5", occurredAt = end.plusSeconds(1)),
                ),
            ),
            FakeReviewRepo(),
        )
        val overview = service.loadOverview(period)
        assertEquals(2, overview.summary.transactionCount)
        assertEquals("5.00", overview.shownSpending())
        assertEquals(listOf("inside", "start"), overview.transactions.map { it.id })
    }

    @Test
    fun merchantSpending_usesOnlyTransactionsInsideActivePeriod() = runBlocking {
        val period = FinancialPeriod(
            startDate = LocalDate.parse("2026-07-27"),
            endDateExclusive = LocalDate.parse("2026-08-27"),
        )
        val start = FinancialPeriodPolicy.toInclusiveStartInstant(period.startDate, zone)
        val end = FinancialPeriodPolicy.toExclusiveEndInstant(period.endDateExclusive, zone)
        val purchases = (1..2).map { index ->
            tx(
                id = "inside-$index",
                type = FinancialTransactionType.EXPENSE,
                amount = "10",
                occurredAt = start.plusSeconds(index.toLong()),
                merchant = "Cafe",
            )
        }
        val overview = dashboardService(
            FakeFinancialTransactionRepository(
                purchases + listOf(
                    tx("before", FinancialTransactionType.EXPENSE, "99", occurredAt = start.minusSeconds(1), merchant = "Cafe"),
                    tx("end", FinancialTransactionType.EXPENSE, "99", occurredAt = end, merchant = "Cafe"),
                ),
            ),
            FakeReviewRepo(),
        ).loadOverview(period)

        val merchant = overview.merchantSpending.merchants.single()
        assertEquals(2, merchant.purchaseTransactionCount)
        assertEquals(Money.of("20.00", Currency.SAR).amount, merchant.totalSpent.amount)
        assertEquals(purchases.map { it.id }.toSet(), merchant.transactionIds)
    }

    @Test
    fun loadOverview_marksCurrentPeriod() = runBlocking {
        val service = dashboardService(FakeFinancialTransactionRepository(emptyList()), FakeReviewRepo())
        val overview = service.loadOverview(FinancialPeriodPolicy.periodContaining(LocalDate.now(clock)))
        assertTrue(overview.isCurrentPeriod)
        val previous = FinancialPeriodPolicy.previous(overview.period)
        val older = service.loadOverview(previous)
        assertFalse(older.isCurrentPeriod)
    }

    @Test
    fun loadOverview_usesBatchScopedEvidence_andIsReadOnly() = runBlocking {
        val period = FinancialPeriodPolicy.periodContaining(LocalDate.parse("2026-08-11"))
        val start = FinancialPeriodPolicy.toInclusiveStartInstant(period.startDate, zone)
        val foreign = tx("usd", FinancialTransactionType.EXPENSE, "10", occurredAt = start.plusSeconds(60)).copy(
            amount = Money.of("10.00", Currency.USD),
            linkedParsedEventIds = listOf("evt-usd"),
        )
        val record = ParsedEventRecord(
            event = parsedEvent("evt-usd", "sms-usd", merchant = "AMAZON", amount = foreign.amount),
            details = ParsedEventDetails(exchangeRate = java.math.BigDecimal("3.75")),
        )
        val ftRepo = WriteRejectingFinancialTransactionRepository(
            object : FinancialTransactionRepository by FakeFinancialTransactionRepository(listOf(foreign)) {
                override suspend fun listRawSmsIdsForTransactions(transactionIds: Collection<String>): Set<String> =
                    if ("usd" in transactionIds) setOf("sms-usd") else emptySet()
            },
        )
        val parsedRepo = object : ParsedEventRepository by FakeParsedRepo() {
            override suspend fun listAll(): List<ParsedEventRecord> = error("whole-history scan")
            override suspend fun listByRawSmsIds(rawSmsIds: Collection<String>) =
                listOf(record).filter { it.event.rawSmsId in rawSmsIds }
            override suspend fun listCardStatementFacts() = emptyList<ParsedEventRecord>()
            override suspend fun listLatestCreditCardRowFacts() = emptyList<ParsedEventRecord>()
            override suspend fun listLatestCreditCardAvailableBalanceFacts(beforeExclusive: Instant) =
                emptyList<ParsedEventRecord>()
            override suspend fun listFinancingInstallmentFacts() = emptyList<ParsedEventRecord>()
            override suspend fun listExchangeRateFacts() = emptyList<ParsedEventRecord>()
            override suspend fun listFirstDebitCardFacts(cardLast4s: Collection<String>) = emptyList<ParsedEventRecord>()
        }
        val raw = RawSms("sms-usd", "BankAlJazira", "body", start, null, "hash")
        val rawRepo = object : RawSmsRepository by FakeRawRepo(mapOf(raw.id to raw)) {
            override suspend fun getById(id: String): RawSms? = error("per-row RawSms lookup")
            override suspend fun getByIds(ids: Collection<String>): List<RawSms> = listOf(raw).filter { it.id in ids }
        }

        val projection = dashboardService(ftRepo, FakeReviewRepo(), parsedRepo = parsedRepo, rawRepo = rawRepo)
            .loadOverview(period)

        val shown = projection.transactions.single()
        assertEquals("AMAZON", shown.merchant)
        assertEquals(java.math.BigDecimal("3.75"), shown.appliedExchangeRate)
        assertEquals(ExchangeRateSource.SMS, shown.exchangeRateSource)
        assertEquals("37.50", projection.shownSpending())
        assertEquals(0, projection.summary.excludedOtherCurrencyCount)
    }

    @Test
    fun aPhoneInDubai_keepsThePeriodTheDayAndTheCommitmentDateOfRiyadh() = runBlocking {
        val phoneZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Dubai"))
        try {
            // 23:30 in Riyadh on the last day of the salary period, already the next day in Dubai.
            val lastDay = FinancialPeriodPolicy.periodContaining(LocalDate.parse("2026-08-11")).displayEndDateInclusive
            val at = lastDay.atTime(23, 30).atZone(zone).toInstant()
            val purchase = tx("late", FinancialTransactionType.EXPENSE, "100", source = account, occurredAt = at, merchant = "Shop")
            val ledger = FakeFinancialTransactionRepository(listOf(purchase))
            val period = DashboardPeriodWorkflow(clock = { at.plusSeconds(60) }).currentPeriod().toFinancialPeriod()
            assertEquals(lastDay, period.displayEndDateInclusive)

            val overview = dashboardService(ledger, FakeReviewRepo(), clock = Clock.fixed(at.plusSeconds(60), ZoneId.systemDefault()))
                .loadOverview(period)
            assertEquals(setOf("late"), overview.spendingTrends!!.overall.transactionIdsByDate[lastDay])

            val commitments = object : NoOpCommitmentRepository() {
                val created = mutableListOf<com.baraa.masroof.domain.model.Commitment>()
                override suspend fun create(commitment: com.baraa.masroof.domain.model.Commitment) { created += commitment }
            }
            com.baraa.masroof.application.commitment.CommitmentFromTransactionService(commitments, ledger).createFromTransaction("late")
            assertEquals(lastDay, commitments.created.single().transactionDate)
        } finally {
            java.util.TimeZone.setDefault(phoneZone)
        }
    }

    /** The total Home prints. */
    private fun DashboardOverview.shownSpending(): String =
        spendingTrends!!.overall.totalSpending.amount.toPlainString()

    private fun parsedEvent(
        id: String,
        rawSmsId: String,
        merchant: String?,
        amount: Money,
    ) = ParsedEvent(
        id = id,
        rawSmsId = rawSmsId,
        bank = Bank.BANK_ALJAZIRA,
        messageFamily = com.baraa.masroof.domain.model.MessageFamily.PURCHASE,
        direction = null,
        amount = amount,
        purchaseChannel = null,
        sourceAccountRef = null,
        destinationAccountRef = null,
        cardRef = null,
        merchant = merchant,
        counterparty = null,
        occurredAt = null,
        bankNetworkType = null,
        confidence = com.baraa.masroof.domain.model.Confidence(0.9),
        parseStatus = com.baraa.masroof.domain.model.ParseStatus.SUCCESS,
    )

    private fun dashboardService(
        ftRepo: FinancialTransactionRepository,
        reviewRepo: ReviewRepository,
        parsedRepo: ParsedEventRepository = FakeParsedRepo(),
        rawRepo: RawSmsRepository = FakeRawRepo(),
        accountRepo: AccountRegistryRepository = StubAccountRegistryRepository(),
        cardRepo: CardRegistryRepository = NoOpCardRegistryRepository(),
        loanRepo: LoanRegistryRepository = com.baraa.masroof.domain.repository.NoOpLoanRegistryRepository,
        commitmentRepo: com.baraa.masroof.domain.repository.CommitmentRepository = NoOpCommitmentRepository(),
        clock: Clock = this.clock,
    ): DashboardService =
        DashboardService(
            financialTransactionRepository = ftRepo,
            reviewRepository = reviewRepo,
            parsedEventRepository = parsedRepo,
            rawSmsRepository = rawRepo,
            appLocaleRepository = FakeAppLocaleRepository(),
            accountRegistryRepository = accountRepo,
            cardRegistryRepository = cardRepo,
            loanRegistryRepository = loanRepo,
            commitmentRepository = commitmentRepo,
            sarEquivalentResolver = TransactionSarEquivalentResolver(ForeignSarMarketRateProvider { _, _ -> null }),
            clock = clock,
        )

    private class FakeParsedRepo(
        private val records: List<ParsedEventRecord> = emptyList(),
    ) : EmptyParsedEventRepository() {
        override suspend fun listAll(): List<ParsedEventRecord> = records
    }

    private class FakeRawRepo(
        private val byId: Map<String, RawSms> = emptyMap(),
    ) : EmptyRawSmsRepository() {
        override suspend fun getById(id: String): RawSms? = byId[id]
        override suspend fun listIdsByReceivedAt(): List<String> = byId.keys.toList()
    }
}
