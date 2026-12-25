package com.baraa.masroof.application.dashboard

import com.baraa.masroof.application.locale.AppLocale
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.CardRegistryEntry
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.period.CreditCardStatementPolicy
import com.baraa.masroof.domain.period.FinancialPeriod
import com.baraa.masroof.domain.period.FinancialPeriodPolicy
import com.baraa.masroof.parsing.model.ParsedEventDetails
import com.baraa.masroof.parsing.model.isCreditCardSms
import com.baraa.masroof.parsing.model.isStatementSms
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Builds all credit-card rows with statement-cycle and salary-period spending per card.
 */
object CreditCardOverviewBuilder {
    private fun dayMonthFormatter(locale: Locale): DateTimeFormatter =
        DateTimeFormatter.ofPattern("d MMMM", locale)

    fun resolveStatementSpendingStart(
        parsedRecords: List<ParsedEventRecord>,
        rawSmsById: Map<String, RawSms>,
        zoneId: ZoneId,
        periodEndExclusive: Instant,
    ): Instant = statementWindows(parsedRecords, rawSmsById, zoneId, periodEndExclusive).earliestStart

    fun build(
        salaryPeriod: FinancialPeriod,
        cardTransactions: List<FinancialTransaction>,
        parsedRecords: List<ParsedEventRecord>,
        rawSmsById: Map<String, RawSms>,
        zoneId: ZoneId,
        primaryCurrency: Currency = Currency.SAR,
        sarEquivalents: Map<String, Money> = emptyMap(),
        displayLocale: Locale = Locale.forLanguageTag(AppLocale.TAG_AR),
        registryCards: List<CardRegistryEntry> = emptyList(),
    ): CreditCardsOverview {
        val dayMonth = dayMonthFormatter(displayLocale)
        // A card the user registered as credit spends even when no message names its type.
        val creditCardMeta = registryCards
            .filter { it.ownership == OwnershipStatus.OWNED && CardRegistryDebitClassifier.isCreditRegistryEntry(it, parsedRecords) }
            .associateTo(mutableMapOf()) { FinancialContainerIdFactory.cardId(it.bank, it.last4) to CardReference(it.bank, it.last4) }
        val snapshotCandidates = mutableListOf<SnapshotCandidate>()

        for (record in parsedRecords) {
            val event = record.event
            val cardRef = event.cardRef ?: continue
            val cardId = FinancialContainerIdFactory.cardId(cardRef) ?: continue
            val raw = rawSmsById[event.rawSmsId] ?: continue
            val details = record.details
            if (!details.isCreditCardSms()) continue

            creditCardMeta[cardId] = cardRef
            val at = event.occurredAt ?: raw.receivedAt
            val isStatement = details.isStatementSms()
            if (
                isStatement ||
                details.availableBalance != null ||
                details.outstandingBalance != null
            ) {
                snapshotCandidates += SnapshotCandidate(
                    cardId = cardId,
                    updatedAt = at,
                    details = details,
                    isStatement = isStatement,
                    dueDate = details.paymentDueDate,
                )
            }
        }

        val periodEndExclusive = FinancialPeriodPolicy.toExclusiveEndInstant(
            salaryPeriod.endDateExclusive,
            zoneId,
        )
        val windows = statementWindows(parsedRecords, rawSmsById, zoneId, periodEndExclusive)
        val salaryPeriodStart = FinancialPeriodPolicy.toInclusiveStartInstant(salaryPeriod.startDate, zoneId)
        val salaryPeriodLabel = dayMonth.format(salaryPeriod.startDate)

        val latestStatementByCard = snapshotCandidates
            .filter { it.isStatement && it.updatedAt.isBefore(periodEndExclusive) }
            .groupBy { it.cardId }
            .mapValues { (_, candidates) -> candidates.maxBy { it.updatedAt } }

        val latestAvailableByCard = snapshotCandidates
            .filter {
                !it.isStatement &&
                    it.details.availableBalance != null &&
                    it.updatedAt.isBefore(periodEndExclusive)
            }
            .groupBy { it.cardId }
            .mapValues { (_, candidates) -> candidates.maxBy { it.updatedAt } }

        val involvement = CardTransactionInvolvementResolver.buildIndex(cardTransactions, parsedRecords)
        val parsedById = parsedRecords.associateBy { it.event.id }
        val rows = creditCardMeta.map { (cardId, ref) ->
            val cardKey = CardTransactionInvolvementResolver.cardKey(ref.bank.id, ref.last4.orEmpty())
            // The card chart's own rule: every charge or refund that involves the card, however the row is stored.
            fun netSpending(startInclusive: Instant) = SignedMoneyAmount(
                cardTransactions.filter {
                    cardKey in involvement.getValue(it.id) &&
                        !it.occurredAt.isBefore(startInclusive) && it.occurredAt.isBefore(periodEndExclusive)
                }.mapNotNull {
                    DailySpendingTrendBuilder.signedSpendingAmount(it, primaryCurrency, sarEquivalents, parsedById,
                        includeFinancialOutflows = false)
                }.fold(BigDecimal.ZERO.setScale(Money.SCALE), BigDecimal::add),
                primaryCurrency,
            )
            val cardStatementStart = windows.start(ref.bank, latestStatementByCard[cardId]?.updatedAt)
            val statementLabel = dayMonth.format(cardStatementStart.atZone(zoneId).toLocalDate())

            CreditCardDashboardRow(
                bank = ref.bank,
                last4 = ref.last4.orEmpty(),
                statementSpendingNet = netSpending(cardStatementStart),
                salaryPeriodSpendingNet = netSpending(salaryPeriodStart),
                statementPeriodLabel = statementLabel,
                snapshot = buildCardSnapshot(
                    latestAvailable = latestAvailableByCard[cardId],
                    latestStatement = latestStatementByCard[cardId],
                ),
            )
        }.sortedBy { it.last4 }

        val latestStatement = snapshotCandidates
            .filter { it.isStatement && it.updatedAt.isBefore(periodEndExclusive) }
            .maxByOrNull { it.updatedAt }

        val aggregateStatementLabel = latestStatement?.updatedAt?.let {
            dayMonth.format(it.atZone(zoneId).toLocalDate())
        } ?: dayMonth.format((windows.byBank.values.maxOrNull() ?: windows.cycleStart).atZone(zoneId).toLocalDate())

        return CreditCardsOverview(
            cards = rows,
            aggregateStatementPeriodLabel = aggregateStatementLabel,
            salaryPeriodLabel = salaryPeriodLabel,
            currency = primaryCurrency,
        )
    }

    /**
     * Statement window starts. A card uses its own latest statement, else its bank's latest statement
     * (a statement may name no card), else the policy cycle; never another bank's. Statements older than
     * [STALE_STATEMENT_CYCLES] cycles before the current one are stale (a closed or replaced card) and are ignored,
     * which also bounds the dashboard's card-window read.
     */
    private class StatementWindows(val cycleStart: Instant, val floor: Instant, val byBank: Map<Bank, Instant>,
        val byCard: Collection<Instant>) {
        fun start(bank: Bank, ownStatement: Instant?): Instant =
            ownStatement?.takeIf { !it.isBefore(floor) } ?: byBank[bank] ?: cycleStart
        val earliestStart: Instant get() = (byBank.values + byCard + cycleStart).min()
    }

    private const val STALE_STATEMENT_CYCLES = 3L

    private fun statementWindows(
        parsedRecords: List<ParsedEventRecord>,
        rawSmsById: Map<String, RawSms>,
        zoneId: ZoneId,
        periodEndExclusive: Instant,
    ): StatementWindows {
        val cycle = CreditCardStatementPolicy.statementCycleStartOnOrBefore(
            periodEndExclusive.atZone(zoneId).toLocalDate().minusDays(1))
        val floor = cycle.minusMonths(STALE_STATEMENT_CYCLES).atStartOfDay(zoneId).toInstant()
        val statements = parsedRecords.mapNotNull { record ->
            if (!record.details.isStatementSms()) return@mapNotNull null
            val raw = rawSmsById[record.event.rawSmsId] ?: return@mapNotNull null
            val at = record.event.occurredAt ?: raw.receivedAt
            if (!at.isBefore(periodEndExclusive) || at.isBefore(floor)) return@mapNotNull null
            record.event to at
        }
        return StatementWindows(cycle.atStartOfDay(zoneId).toInstant(), floor,
            statements.groupBy({ it.first.bank }, { it.second }).mapValues { it.value.max() },
            statements.filter { it.first.cardRef != null }.groupBy({ it.first.cardRef }, { it.second }).values.map { it.max() })
    }

    private fun buildCardSnapshot(
        latestAvailable: SnapshotCandidate?,
        latestStatement: SnapshotCandidate?,
    ): CreditCardBalanceSnapshot? {
        if (latestAvailable == null && latestStatement == null) return null

        val updatedAt = listOfNotNull(
            latestAvailable?.updatedAt,
            latestStatement?.updatedAt,
        ).maxOrNull() ?: return null

        return CreditCardBalanceSnapshot(
            availableBalance = latestAvailable?.details?.availableBalance,
            // Statement SMS only — purchase/refund "إجمالي المبلغ المستحق" is account-level
            // and repeats across linked cards on the same credit facility.
            dueAmount = latestStatement?.details?.outstandingBalance,
            dueDate = latestStatement?.dueDate,
            statementIssuedAt = latestStatement?.updatedAt,
            updatedAt = updatedAt,
            availableBalanceAt = latestAvailable?.updatedAt,
        )
    }

    private data class SnapshotCandidate(
        val cardId: String,
        val updatedAt: Instant,
        val details: ParsedEventDetails,
        val isStatement: Boolean,
        val dueDate: LocalDate?,
    )
}
