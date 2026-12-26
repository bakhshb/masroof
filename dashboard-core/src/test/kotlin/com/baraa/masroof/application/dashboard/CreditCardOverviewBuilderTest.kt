package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.MoneyDirection
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.period.FinancialPeriodPolicy
import com.baraa.masroof.parsing.model.CardSmsChannel
import com.baraa.masroof.parsing.model.ParsedEventDetails
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class CreditCardOverviewBuilderTest {
    private val zone = ZoneId.of("Asia/Riyadh")
    private val salaryPeriod = FinancialPeriodPolicy.periodContaining(LocalDate.parse("2026-08-11"))

    private val card7384 = CardReference(Bank.BANK_ALJAZIRA, "7384")
    private val card3592 = CardReference(Bank.BANK_ALJAZIRA, "3592")
    private val card8516 = CardReference(Bank.BANK_ALJAZIRA, "8516")
    private val cardId7384 = FinancialContainerIdFactory.cardId(card7384)!!
    private val cardId3592 = FinancialContainerIdFactory.cardId(card3592)!!
    private val cardId8516 = FinancialContainerIdFactory.cardId(card8516)!!

    @Test
    fun anotherBanksStatementNeitherStartsThisCardsPeriodNorHidesItsRows() {
        val purchaseAt = Instant.parse("2026-08-09T12:00:00Z")
        val purchase = rawSms("sms-7384", "Synthetic purchase", purchaseAt)
        val ownStatementAt = Instant.parse("2026-08-05T09:00:00Z")
        val ownStatement = rawSms("sms-3592-stmt", "Synthetic statement", ownStatementAt)
        val snbCard = CardReference(Bank("BANK_SNB"), "1111")
        val snbStatementAt = Instant.parse("2026-08-10T09:00:00Z")
        val snbStatement = rawSms("sms-snb-stmt", "Synthetic SNB statement", snbStatementAt)
        val base = listOf(
            ParsedEventRecord(parsedEvent("pe-7384", purchase, card7384, purchaseAt), creditPurchaseDetails()),
            ParsedEventRecord(parsedEvent("pe-3592-stmt", ownStatement, card3592, ownStatementAt, MessageFamily.NON_FINANCIAL),
                statementDetails(Money.of("10.00", Currency.SAR), LocalDate.parse("2026-09-01"))),
        )
        val other = ParsedEventRecord(parsedEvent("pe-snb-stmt", snbStatement, snbCard, snbStatementAt, MessageFamily.NON_FINANCIAL)
            .copy(bank = Bank("BANK_SNB")), statementDetails(Money.of("5.00", Currency.SAR), LocalDate.parse("2026-09-05")))
        val raws = listOf(purchase, ownStatement, snbStatement).associateBy { it.id }
        fun build(records: List<ParsedEventRecord>) = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = listOf(cardExpense("tx-7384", cardId7384, "20.00", purchaseAt)),
            parsedRecords = records,
            rawSmsById = raws,
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
        ).cards.single { it.last4 == "7384" }
        // 7384 has no statement of its own: it follows AlJazira's latest statement, not SNB's later one.
        val alone = build(base)
        val withSnb = build(base + other)
        assertEquals(alone.statementPeriodLabel, withSnb.statementPeriodLabel)
        assertEquals("20.00", withSnb.statementSpendingNet.amount.toPlainString())
        // The load window still reaches AlJazira's older statement.
        val loadStart = CreditCardOverviewBuilder.resolveStatementSpendingStart(base + other, raws, zone,
            Instant.parse("2026-08-12T00:00:00Z"))
        assertTrue(!loadStart.isAfter(ownStatementAt))
    }

    @Test
    fun statementWithoutACardStillStartsItsBanksWindow() {
        val statementAt = Instant.parse("2026-08-05T09:00:00Z")
        val statement = rawSms("sms-stmt", "Synthetic statement", statementAt)
        val purchaseAt = Instant.parse("2026-08-07T12:00:00Z")
        val purchase = rawSms("sms-7384", "Synthetic purchase", purchaseAt)
        val cardless = parsedEvent("pe-stmt", statement, card7384, statementAt, MessageFamily.NON_FINANCIAL).copy(cardRef = null)
        val records = listOf(
            ParsedEventRecord(cardless, statementDetails(Money.of("10.00", Currency.SAR), LocalDate.parse("2026-09-01"))),
            ParsedEventRecord(parsedEvent("pe-7384", purchase, card7384, purchaseAt), creditPurchaseDetails()),
        )
        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = listOf(cardExpense("tx-7384", cardId7384, "20.00", purchaseAt)),
            parsedRecords = records,
            rawSmsById = listOf(statement, purchase).associateBy { it.id },
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
        )
        val card = overview.cards.single()
        assertEquals("20.00", card.statementSpendingNet.amount.toPlainString())
        assertEquals(overview.aggregateStatementPeriodLabel, card.statementPeriodLabel)
        assertTrue(card.statementPeriodLabel!!.startsWith("5 "))
    }

    @Test
    fun staleStatementOfAReplacedCardDoesNotReachBackYears() {
        val end = Instant.parse("2026-08-12T00:00:00Z")
        val oldAt = Instant.parse("2025-03-05T09:00:00Z")
        val old = rawSms("sms-old", "Synthetic old statement", oldAt)
        val records = listOf(ParsedEventRecord(parsedEvent("pe-old", old, card8516, oldAt, MessageFamily.NON_FINANCIAL),
            statementDetails(Money.of("10.00", Currency.SAR), LocalDate.parse("2025-04-01"))))
        val start = CreditCardOverviewBuilder.resolveStatementSpendingStart(records, mapOf(old.id to old), zone, end)
        assertTrue(start.isAfter(Instant.parse("2026-05-01T00:00:00Z")))
    }

    @Test
    fun staleOwnStatementDoesNotWidenTheCardsStatementWindow() {
        val staleAt = Instant.parse("2026-03-05T09:00:00Z")
        val stale = rawSms("sms-stale", "Synthetic old statement", staleAt)
        val purchaseAt = Instant.parse("2026-08-20T12:00:00Z")
        val purchase = rawSms("sms-7384", "Synthetic purchase", purchaseAt)
        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = listOf(
                cardExpense("tx-april", cardId7384, "30.00", Instant.parse("2026-04-10T12:00:00Z")),
                cardExpense("tx-august", cardId7384, "20.00", purchaseAt),
            ),
            parsedRecords = listOf(
                ParsedEventRecord(parsedEvent("pe-stale", stale, card7384, staleAt, MessageFamily.NON_FINANCIAL),
                    statementDetails(Money.of("10.00", Currency.SAR), LocalDate.parse("2026-04-01"))),
                ParsedEventRecord(parsedEvent("pe-7384", purchase, card7384, purchaseAt), creditPurchaseDetails()),
            ),
            rawSmsById = listOf(stale, purchase).associateBy { it.id },
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
        )
        assertEquals("20.00", overview.cards.single().statementSpendingNet.amount.toPlainString())
    }

    @Test
    fun statementAfterThePeriodDoesNotNameTheAggregateStatementPeriod() {
        val inPeriodAt = Instant.parse("2026-08-03T09:00:00Z")
        val inPeriod = rawSms("sms-7384-stmt", "Synthetic statement", inPeriodAt)
        val laterAt = Instant.parse("2026-09-08T09:00:00Z")
        val later = rawSms("sms-3592-stmt", "Synthetic later statement", laterAt)
        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = emptyList(),
            parsedRecords = listOf(
                ParsedEventRecord(parsedEvent("pe-7384-stmt", inPeriod, card7384, inPeriodAt, MessageFamily.NON_FINANCIAL),
                    statementDetails(Money.of("10.00", Currency.SAR), LocalDate.parse("2026-09-01"))),
                ParsedEventRecord(parsedEvent("pe-3592-stmt", later, card3592, laterAt, MessageFamily.NON_FINANCIAL),
                    statementDetails(Money.of("5.00", Currency.SAR), LocalDate.parse("2026-10-01"))),
            ),
            rawSmsById = listOf(inPeriod, later).associateBy { it.id },
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
            displayLocale = Locale.ENGLISH,
        )
        assertEquals("3 August", overview.aggregateStatementPeriodLabel)
    }

    @Test
    fun cardDueFromStatementOnly_notPurchaseOutstanding() {
        val purchaseAt = Instant.parse("2026-08-11T17:20:00Z")
        val statementAt = Instant.parse("2026-08-10T09:00:00Z")
        val beforeStatementAt = Instant.parse("2026-08-09T12:00:00Z")
        val beforeSalaryAt = Instant.parse("2026-07-20T12:00:00Z")

        val purchase7384 = rawSms(
            id = "sms-7384",
            body = """
                شراء عبر الانترنت
                بطاقة ائتمانية: 7384
                بمبلغ: 75.00 SAR
                الرصيد المتاح: 13827.64 SAR
                إجمالي المبلغ المستحق:3648.29 SAR
            """.trimIndent(),
            at = purchaseAt,
        )
        val purchase3592 = rawSms(
            id = "sms-3592",
            body = """
                شراء عبر الانترنت
                بطاقة ائتمانية: 3592
                بمبلغ: 50.00 SAR
                الرصيد المتاح: 13902.64 SAR
                إجمالي المبلغ المستحق:500.00 SAR
            """.trimIndent(),
            at = Instant.parse("2026-08-11T16:55:00Z"),
        )
        val statement7384 = rawSms(
            id = "sms-stmt",
            body = """
                بطاقة إئتمانية: إصدار كشف حساب
                بطاقة: 7384 بطاقة إئتمانية
                إجمالي المبلغ المستحق: 0.00 SAR
                تاريخ الاستحقاق: 08/09/2026
            """.trimIndent(),
            at = statementAt,
        )

        val txs = listOf(
            cardExpense("tx-7384-after", cardId7384, "75.00", purchaseAt),
            cardExpense("tx-7384-before-stmt", cardId7384, "20.00", beforeStatementAt),
            cardExpense("tx-7384-before-salary", cardId7384, "10.00", beforeSalaryAt),
            cardExpense("tx-3592", cardId3592, "50.00", Instant.parse("2026-08-11T16:55:00Z")),
        )

        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = txs,
            parsedRecords = listOf(
                ParsedEventRecord(
                    parsedEvent("pe-7384", purchase7384, card7384, purchaseAt),
                    creditPurchaseDetails(
                        availableBalance = Money.of("13827.64", Currency.SAR),
                        outstandingBalance = Money.of("3648.29", Currency.SAR),
                    ),
                ),
                ParsedEventRecord(
                    parsedEvent("pe-3592", purchase3592, card3592, Instant.parse("2026-08-11T16:55:00Z")),
                    creditPurchaseDetails(
                        availableBalance = Money.of("13902.64", Currency.SAR),
                        outstandingBalance = Money.of("500.00", Currency.SAR),
                    ),
                ),
                ParsedEventRecord(
                    parsedEvent(
                        id = "pe-stmt",
                        raw = statement7384,
                        cardRef = card7384,
                        at = statementAt,
                        family = MessageFamily.NON_FINANCIAL,
                    ),
                    statementDetails(
                        outstandingBalance = Money.of("0.00", Currency.SAR),
                        paymentDueDate = LocalDate.parse("2026-09-08"),
                    ),
                ),
            ),
            rawSmsById = mapOf(
                purchase7384.id to purchase7384,
                purchase3592.id to purchase3592,
                statement7384.id to statement7384,
            ),
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
        )

        assertEquals(2, overview.cards.size)

        val row7384 = overview.cards.first { it.last4 == "7384" }
        assertEquals(SignedMoneyAmount.of(Money.of("75.00", Currency.SAR)), row7384.statementSpendingNet)
        assertEquals(SignedMoneyAmount.of(Money.of("95.00", Currency.SAR)), row7384.salaryPeriodSpendingNet)
        assertEquals(Money.of("0.00", Currency.SAR), row7384.snapshot?.dueAmount)

        val row3592 = overview.cards.first { it.last4 == "3592" }
        assertEquals(SignedMoneyAmount.of(Money.of("50.00", Currency.SAR)), row3592.statementSpendingNet)
        assertEquals(SignedMoneyAmount.of(Money.of("50.00", Currency.SAR)), row3592.salaryPeriodSpendingNet)
        assertNull(row3592.snapshot?.dueAmount)
        assertTrue(overview.hasContent)
    }

    @Test
    fun linkedCards_shareAccountOutstandingInPurchaseSms_butDueUsesStatementOnly() {
        val sharedAccountDue = Money.of("8418.25", Currency.SAR)
        val purchaseAt = Instant.parse("2026-08-20T19:25:00Z")

        fun purchaseSms(id: String, last4: String) = rawSms(
            id = id,
            body = """
                شراء عبر الانترنت
                بطاقة ائتمانية: $last4
                بمبلغ: 85.00 SAR
                الرصيد المتاح: 9968.31 SAR
                إجمالي المبلغ المستحق:${sharedAccountDue.amount} SAR
            """.trimIndent(),
            at = purchaseAt,
        )

        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = listOf(
                cardExpense("tx-3592", cardId3592, "85.00", purchaseAt),
                cardExpense("tx-7384", cardId7384, "85.00", purchaseAt),
                cardExpense("tx-8516", cardId8516, "85.00", purchaseAt),
            ),
            parsedRecords = listOf("3592", "7384", "8516").map { last4 ->
                val card = CardReference(Bank.BANK_ALJAZIRA, last4)
                val raw = purchaseSms("sms-$last4", last4)
                ParsedEventRecord(
                    parsedEvent("pe-$last4", raw, card, purchaseAt),
                    creditPurchaseDetails(
                        availableBalance = Money.of("9968.31", Currency.SAR),
                        outstandingBalance = sharedAccountDue,
                    ),
                )
            },
            rawSmsById = listOf("3592", "7384", "8516").associate { last4 ->
                val raw = purchaseSms("sms-$last4", last4)
                raw.id to raw
            },
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
        )

        overview.cards.forEach { row ->
            assertNull(
                row.snapshot?.dueAmount,
                "Purchase SMS outstanding is account-level and must not appear as per-card due for ${row.last4}",
            )
        }
    }

    @Test
    fun salaryPeriodSpending_respectsSelectedPeriodBounds() {
        val nextPeriod = FinancialPeriodPolicy.next(salaryPeriod)
        val purchaseAt = Instant.parse("2026-08-11T17:20:00Z")
        val purchaseSms = rawSms(
            id = "sms-7384",
            body = """
                شراء عبر الانترنت
                بطاقة ائتمانية: 7384
                بمبلغ: 75.00 SAR
                الرصيد المتاح: 13827.64 SAR
            """.trimIndent(),
            at = purchaseAt,
        )

        val txs = listOf(
            cardExpense("tx-before-period", cardId7384, "50.00", Instant.parse("2026-08-20T10:00:00Z")),
            cardExpense("tx-in-period", cardId7384, "100.00", Instant.parse("2026-08-28T10:00:00Z")),
            cardExpense("tx-after-period", cardId7384, "200.00", Instant.parse("2026-10-01T10:00:00Z")),
        )

        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = nextPeriod,
            cardTransactions = txs,
            parsedRecords = listOf(
                ParsedEventRecord(
                    parsedEvent("pe-7384", purchaseSms, card7384, purchaseAt),
                    creditPurchaseDetails(availableBalance = Money.of("13827.64", Currency.SAR)),
                ),
            ),
            rawSmsById = mapOf(purchaseSms.id to purchaseSms),
            zoneId = zone,
            today = nextPeriod.displayEndDateInclusive,
        )

        val row = overview.cards.single { it.last4 == "7384" }
        assertEquals(
            SignedMoneyAmount.of(Money.of("100.00", Currency.SAR)),
            row.salaryPeriodSpendingNet,
        )
        assertEquals("27 أغسطس", overview.salaryPeriodLabel)
    }

    @Test
    fun madaPurchase_doesNotFeedCreditCardOverview() {
        val at = Instant.parse("2026-08-01T11:05:00Z")
        val raw = rawSms(
            id = "sms-mada",
            body = """
                شراء من نقاط البيع
                بطاقة مدى: 2210
                بمبلغ: 120.00 SAR
                خصمت من حساب: 3401
            """.trimIndent(),
            at = at,
        )
        val card = CardReference(Bank.BANK_ALJAZIRA, "2210")
        val overview = CreditCardOverviewBuilder.build(
            salaryPeriod = salaryPeriod,
            cardTransactions = emptyList(),
            parsedRecords = listOf(
                ParsedEventRecord(
                    parsedEvent("pe-mada", raw, card, at),
                    ParsedEventDetails(cardSmsChannel = CardSmsChannel.DEBIT),
                ),
            ),
            rawSmsById = mapOf(raw.id to raw),
            zoneId = zone,
            today = salaryPeriod.displayEndDateInclusive,
        )
        assertEquals(0, overview.cards.size)
    }

    private fun rawSms(id: String, body: String, at: Instant) = RawSms(
        id = id,
        sender = "AlJazira",
        body = body,
        receivedAt = at,
        deviceMessageId = id,
        bodyHash = id,
    )

    private fun cardExpense(id: String, cardId: String, amount: String, at: Instant) = FinancialTransaction(
        id = id,
        type = FinancialTransactionType.EXPENSE,
        amount = Money.of(amount, Currency.SAR),
        occurredAt = at,
        sourceContainerId = cardId,
        destinationContainerId = null,
        merchant = "shop",
        counterparty = null,
        categoryId = null,
        linkedParsedEventIds = emptyList(),
    )

    private fun parsedEvent(
        id: String,
        raw: RawSms,
        cardRef: CardReference,
        at: Instant,
        family: MessageFamily = MessageFamily.PURCHASE,
    ) = ParsedEvent(
        id = id,
        rawSmsId = raw.id,
        bank = Bank.BANK_ALJAZIRA,
        messageFamily = family,
        direction = MoneyDirection.OUTGOING,
        amount = Money.of("1.00", Currency.SAR),
        purchaseChannel = null,
        sourceAccountRef = AccountReference(Bank.BANK_ALJAZIRA, "3401"),
        destinationAccountRef = null,
        cardRef = cardRef,
        merchant = "shop",
        counterparty = null,
        occurredAt = at,
        bankNetworkType = null,
        confidence = Confidence(1.0),
        parseStatus = if (family == MessageFamily.NON_FINANCIAL) {
            ParseStatus.NON_FINANCIAL
        } else {
            ParseStatus.SUCCESS
        },
    )

    private fun creditPurchaseDetails(
        availableBalance: Money? = null,
        outstandingBalance: Money? = null,
    ): ParsedEventDetails =
        ParsedEventDetails(
            cardSmsChannel = CardSmsChannel.CREDIT,
            availableBalance = availableBalance,
            outstandingBalance = outstandingBalance,
        )

    private fun statementDetails(
        outstandingBalance: Money?,
        paymentDueDate: LocalDate,
    ): ParsedEventDetails =
        ParsedEventDetails(
            cardSmsChannel = CardSmsChannel.STATEMENT,
            outstandingBalance = outstandingBalance,
            paymentDueDate = paymentDueDate,
        )
}
