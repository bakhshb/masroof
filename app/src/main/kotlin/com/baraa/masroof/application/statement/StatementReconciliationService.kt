package com.baraa.masroof.application.statement

import com.baraa.masroof.application.dashboard.AccountFlowClassifier
import com.baraa.masroof.application.dashboard.CurrentAccountTransactionScope
import com.baraa.masroof.application.dashboard.DebitCardScopeFactory
import com.baraa.masroof.application.dashboard.accountBehindMovement
import com.baraa.masroof.application.dashboard.partyName
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.assembly.BankTransactionTimePolicy
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.ids.FinancialContainerIdParser
import com.baraa.masroof.domain.model.AccountRegistryEntry
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardRegistryEntry
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.rules.FinancialImpactCalculator
import com.baraa.masroof.domain.statement.BankStatementEntry
import com.baraa.masroof.domain.statement.ParsedBankStatement
import com.baraa.masroof.domain.statement.StatementComparisonStatus
import com.baraa.masroof.domain.statement.StatementDirection
import com.baraa.masroof.domain.statement.StatementMatchPolicy
import com.baraa.masroof.parsing.model.isDebitCardSms
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Read-only comparison of one parsed statement to posted [FinancialTransaction] rows.
 *
 * Calls [FinancialTransactionRepository.listOccurredBetween] only. It does not
 * post, hide, or alter transactions, SMS, parsed events, corrections, or reviews.
 */
class StatementReconciliationService(
    private val financialTransactionRepository: FinancialTransactionRepository,
    private val evidenceFor: suspend (List<FinancialTransaction>) -> Map<String, LedgerEvidence> = { emptyMap() },
) {
    suspend fun compare(statement: ParsedBankStatement): StatementReconciliationReport {
        val coverage = statement.coverage
        val period = coverage.periodStart to coverage.periodEnd
        val accounts = comparisonAccounts(statement)
        val accountKeys = accounts.mapTo(mutableSetOf()) { accountKey(it.bank, it.accountMasked) }
        val padding = StatementMatchPolicy.BOOKING_WINDOW_DAYS + StatementMatchPolicy.QUERY_SUPERSET_PADDING_DAYS
        val start = coverage.periodStart
            .minusDays(padding)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
        val end = coverage.periodEnd
            .plusDays(padding + 1)
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
        val posted = financialTransactionRepository.listOccurredBetween(start, end)
        val evidenceByTransaction = evidenceFor(posted)
        val ledgerSides = projectLedger(posted, accountKeys, period, evidenceByTransaction)
        val paired = pair(statement.entries, ledgerSides)
        return buildReport(statement, paired, period)
    }

    private fun comparisonAccounts(
        statement: ParsedBankStatement,
    ): List<StatementMatchPolicy.QualifiedAccount> {
        if (statement.accounts.isNotEmpty()) return statement.accounts
        return statement.entries
            .map { StatementMatchPolicy.QualifiedAccount(it.bank, it.accountMasked.trim()) }
            .distinct()
    }

    private fun projectLedger(
        posted: List<FinancialTransaction>,
        accountKeys: Set<String>,
        period: Pair<LocalDate, LocalDate>,
        evidenceByTransaction: Map<String, LedgerEvidence>,
    ): List<LedgerSide> {
        val sides = mutableListOf<LedgerSide>()
        posted.forEach { transaction ->
            val evidence = evidenceByTransaction[transaction.id] ?: LedgerEvidence()
            sides += side(
                transaction = transaction,
                containerId = transaction.sourceContainerId,
                endpoint = StatementMatchPolicy.AccountEndpoint.SOURCE,
                accountKeys = accountKeys,
                period = period,
                evidence = evidence,
            )
            sides += side(
                transaction = transaction,
                containerId = transaction.destinationContainerId,
                endpoint = StatementMatchPolicy.AccountEndpoint.DESTINATION,
                accountKeys = accountKeys,
                period = period,
                evidence = evidence,
            )
        }
        return sides
    }

    private fun side(
        transaction: FinancialTransaction,
        containerId: String?,
        endpoint: StatementMatchPolicy.AccountEndpoint,
        accountKeys: Set<String>,
        period: Pair<LocalDate, LocalDate>,
        evidence: LedgerEvidence,
    ): List<LedgerSide> {
        if (evidence.creditCardCharge) return emptyList()
        val account = StatementMatchPolicy.qualifiedAccount(
            if (FinancialContainerIdParser.isCardContainer(containerId)) evidence.madaAccountId else containerId,
        ) ?: return emptyList()
        if (accountKey(account.bank, account.accountMasked) !in accountKeys) return emptyList()
        val direction = StatementMatchPolicy.cashDirection(transaction.type, endpoint)
        val localDateTime = transaction.occurredAt.atZone(BankTransactionTimePolicy.RIYADH).toLocalDateTime()
        val civilDate = localDateTime.toLocalDate()
        if (!inPeriod(civilDate, period)) return emptyList()
        return listOf(
            LedgerSide(
                transaction = transaction,
                bank = account.bank,
                accountMasked = account.accountMasked,
                direction = direction ?: StatementDirection.DEBIT,
                civilDate = civilDate,
                localDateTime = localDateTime,
                references = evidence.references,
                comparable = direction != null,
            ),
        )
    }

    /**
     * A line and a ledger side match when each is the other's only candidate; any other candidate leaves both
     * unsettled. Counts and the last candidate are enough: thousands of equal rows would make millions of pairs.
     */
    private fun pair(statementEntries: List<BankStatementEntry>, ledgerSides: List<LedgerSide>): Paired {
        val statementCounts = IntArray(statementEntries.size)
        val statementCandidate = IntArray(statementEntries.size)
        val ledgerCounts = IntArray(ledgerSides.size)
        val ledgerCandidate = IntArray(ledgerSides.size)
        statementEntries.forEachIndexed { statementIndex, entry ->
            ledgerSides.forEachIndexed { ledgerIndex, ledgerSide ->
                if (ledgerSide.comparable && compatible(entry, ledgerSide)) {
                    statementCounts[statementIndex]++
                    statementCandidate[statementIndex] = ledgerIndex
                    ledgerCounts[ledgerIndex]++
                    ledgerCandidate[ledgerIndex] = statementIndex
                }
            }
        }
        val (matched, ambiguousStatements) = statementEntries.indices.filter { statementCounts[it] > 0 }
            .partition { statementCounts[it] == 1 && ledgerCounts[statementCandidate[it]] == 1 }
        val ambiguousLedgers = ledgerSides.indices.filter {
            ledgerCounts[it] > 1 || (ledgerCounts[it] == 1 && statementCounts[ledgerCandidate[it]] > 1)
        }
        return Paired(
            statementEntries = statementEntries,
            ledgerSides = ledgerSides,
            matched = matched.associateWith { statementCandidate[it] },
            ambiguousStatements = ambiguousStatements.toSet(),
            ambiguousLedgers = ambiguousLedgers.toSet(),
        )
    }

    private fun compatible(entry: BankStatementEntry, side: LedgerSide): Boolean {
        return entry.bank == side.bank &&
            entry.accountMasked == side.accountMasked &&
            entry.direction == side.direction &&
            entry.amount.currency == side.transaction.amount.currency &&
            entry.amount == side.transaction.amount &&
            StatementMatchPolicy.datesMatch(entry.bookedDate, side.civilDate) &&
            StatementMatchPolicy.bookingTimesCompatible(entry.bookedAtTime, side.localDateTime) &&
            StatementMatchPolicy.referenceSupported(entry.reference, side.references)
    }

    private fun buildReport(
        statement: ParsedBankStatement,
        paired: Paired,
        period: Pair<LocalDate, LocalDate>,
    ): StatementReconciliationReport {
        val statementLines = paired.statementEntries.mapIndexed { index, entry ->
            val ledgerIndex = paired.matched[index]
            val status = when {
                index in paired.ambiguousStatements -> StatementComparisonStatus.AMBIGUOUS
                ledgerIndex != null -> StatementComparisonStatus.MATCHED
                else -> StatementComparisonStatus.STATEMENT_ONLY
            }
            val ledger = ledgerIndex?.let { paired.ledgerSides[it] }
            StatementLineComparison(
                entry = entry,
                status = status,
                ledgerTransactionId = ledger?.transaction?.id,
                ledgerType = ledger?.transaction?.type,
            )
        }
        val matchedLedgerIndexes = paired.matched.values.toSet()
        val ledgerLines = paired.ledgerSides.mapIndexed { index, side ->
            val status = when {
                !side.comparable -> StatementComparisonStatus.UNSUPPORTED
                index in paired.ambiguousLedgers -> StatementComparisonStatus.AMBIGUOUS
                index in matchedLedgerIndexes -> StatementComparisonStatus.MATCHED
                else -> StatementComparisonStatus.LEDGER_ONLY
            }
            LedgerLineComparison(
                transactionId = side.transaction.id,
                name = side.transaction.partyName(),
                type = side.transaction.type,
                bank = side.bank,
                accountMasked = side.accountMasked,
                direction = side.direction,
                amount = side.transaction.amount.amount,
                currency = side.transaction.amount.currency,
                civilDate = side.civilDate,
                status = status,
            )
        }
        val matchedTransactions = statementLines.mapNotNull { line ->
            if (line.status != StatementComparisonStatus.MATCHED) return@mapNotNull null
            val id = line.ledgerTransactionId ?: return@mapNotNull null
            id to line.ledgerType
        }.distinctBy { it.first }
        val fleet = matchedTransactions.count { (_, type) ->
            type != null && FinancialImpactCalculator.countsAsExpense(type)
        }
        val selfTransfers = matchedTransactions.count { it.second == FinancialTransactionType.SELF_TRANSFER }
        val counts = StatementReconciliationCounts(
            matched = statementLines.count { it.status == StatementComparisonStatus.MATCHED },
            statementOnly = statementLines.count { it.status == StatementComparisonStatus.STATEMENT_ONLY },
            ledgerOnly = ledgerLines.count { it.status == StatementComparisonStatus.LEDGER_ONLY },
            ambiguous = statementLines.count { it.status == StatementComparisonStatus.AMBIGUOUS } +
                ledgerLines.count { it.status == StatementComparisonStatus.AMBIGUOUS },
            unsupported = ledgerLines.count { it.status == StatementComparisonStatus.UNSUPPORTED },
        )
        return StatementReconciliationReport(
            coverage = statement.coverage,
            counts = counts,
            statementLines = statementLines,
            ledgerLines = ledgerLines,
            totals = totals(statementLines, ledgerLines, period),
            balances = statement.balances,
            balanceCheck = balanceCheck(statement),
            matchedFleetPaymentCount = fleet,
            matchedSelfTransferCount = selfTransfers,
        )
    }

    private fun totals(
        statementLines: List<StatementLineComparison>,
        ledgerLines: List<LedgerLineComparison>,
        period: Pair<LocalDate, LocalDate>,
    ): List<StatementCurrencyTotal> {
        val keys = linkedSetOf<TotalKey>()
        statementLines.forEach { keys += TotalKey(it.entry.bank.id, it.entry.accountMasked, it.entry.amount.currency) }
        ledgerLines.forEach { keys += TotalKey(it.bank.id, it.accountMasked, it.currency) }
        return keys.map { key ->
            val statementForKey = statementLines.filter {
                it.entry.bank.id == key.bankId &&
                    it.entry.accountMasked == key.accountMasked &&
                    it.entry.amount.currency == key.currency
            }
            val ledgerForKey = ledgerLines.filter {
                it.bank.id == key.bankId && it.accountMasked == key.accountMasked && it.currency == key.currency
            }
            StatementCurrencyTotal(
                bankId = key.bankId,
                accountMasked = key.accountMasked,
                periodStart = period.first,
                periodEnd = period.second,
                currency = key.currency,
                matchedCount = statementForKey.count { it.status == StatementComparisonStatus.MATCHED },
                matchedDebit = sum(statementForKey, StatementComparisonStatus.MATCHED, StatementDirection.DEBIT),
                matchedCredit = sum(statementForKey, StatementComparisonStatus.MATCHED, StatementDirection.CREDIT),
                statementOnlyCount = statementForKey.count { it.status == StatementComparisonStatus.STATEMENT_ONLY },
                statementOnlyDebit = sum(statementForKey, StatementComparisonStatus.STATEMENT_ONLY, StatementDirection.DEBIT),
                statementOnlyCredit = sum(statementForKey, StatementComparisonStatus.STATEMENT_ONLY, StatementDirection.CREDIT),
                ledgerOnlyCount = ledgerForKey.count { it.status == StatementComparisonStatus.LEDGER_ONLY },
                ledgerOnlyDebit = sumLedger(ledgerForKey, StatementComparisonStatus.LEDGER_ONLY, StatementDirection.DEBIT),
                ledgerOnlyCredit = sumLedger(ledgerForKey, StatementComparisonStatus.LEDGER_ONLY, StatementDirection.CREDIT),
                unsupportedCount = ledgerForKey.count { it.status == StatementComparisonStatus.UNSUPPORTED },
            )
        }.sortedWith(compareBy({ it.bankId }, { it.accountMasked }, { it.currency.name }))
    }

    private fun sum(
        lines: List<StatementLineComparison>,
        status: StatementComparisonStatus,
        direction: StatementDirection,
    ): BigDecimal {
        val selected = lines.filter { it.status == status && it.entry.direction == direction }
        if (selected.isEmpty()) return scaledZero()
        return selected.fold(Money.zero(selected.first().entry.amount.currency)) { acc, line ->
            acc + line.entry.amount
        }.amount
    }

    private fun sumLedger(
        lines: List<LedgerLineComparison>,
        status: StatementComparisonStatus,
        direction: StatementDirection,
    ): BigDecimal {
        val selected = lines.filter { it.status == status && it.direction == direction }
        if (selected.isEmpty()) return scaledZero()
        return selected.fold(Money.zero(selected.first().currency)) { acc, line ->
            acc + Money.of(line.amount, line.currency)
        }.amount
    }

    private fun scaledZero(): BigDecimal = BigDecimal.ZERO.setScale(Money.SCALE)

    private fun balanceCheck(statement: ParsedBankStatement): StatementComparisonStatus? =
        if (statement.balances.any { it.opening != null || it.closing != null }) {
            StatementComparisonStatus.UNSUPPORTED
        } else {
            null
        }

    private fun inPeriod(date: LocalDate, period: Pair<LocalDate, LocalDate>): Boolean =
        !date.isBefore(period.first) && !date.isAfter(period.second)

    private fun accountKey(bank: Bank, accountMasked: String): String =
        StatementMatchPolicy.accountKey(bank, accountMasked)

    private data class LedgerSide(
        val transaction: FinancialTransaction,
        val bank: Bank,
        val accountMasked: String,
        val direction: StatementDirection,
        val civilDate: LocalDate,
        val localDateTime: LocalDateTime,
        val references: Set<String>,
        val comparable: Boolean,
    )

    private data class Paired(
        val statementEntries: List<BankStatementEntry>,
        val ledgerSides: List<LedgerSide>,
        val matched: Map<Int, Int>,
        val ambiguousStatements: Set<Int>,
        val ambiguousLedgers: Set<Int>,
    )

    private data class TotalKey(
        val bankId: String,
        val accountMasked: String,
        val currency: Currency,
    )
}

/**
 * What the messages linked to one posted row say about it. No [references]
 * cannot support a statement line that supplies one. [madaAccountId] is the
 * account behind a mada card, so a row stored on the card is compared on its
 * account. A credit card's message never gives one, and a [creditCardCharge]
 * is on no account's statement even when the row is stored on the account.
 */
data class LedgerEvidence(
    val references: Set<String> = emptySet(),
    val madaAccountId: String? = null,
    val creditCardCharge: Boolean = false,
)

suspend fun statementLedgerEvidence(
    parsedEventRepository: ParsedEventRepository,
    transactions: List<FinancialTransaction>,
    registryCards: List<CardRegistryEntry>,
    ownedAccounts: List<AccountRegistryEntry>,
): Map<String, LedgerEvidence> {
    val ids = transactions.flatMap { it.linkedParsedEventIds }.distinct()
    val byEvent = if (ids.isEmpty()) emptyMap() else parsedEventRepository.listByIds(ids).associateBy { it.event.id }
    val scope = CurrentAccountTransactionScope(
        ownedContainerIds = ownedAccounts.mapNotNullTo(mutableSetOf()) { FinancialContainerIdFactory.accountId(it.bank, it.maskedNumber) },
        cards = DebitCardScopeFactory.fromRegistry(registryCards,
            byEvent.values + parsedEventRepository.listLatestCreditCardRowFacts(), ownedAccounts),
    )
    val flowContext = AccountFlowClassifier.buildContext(byEvent.values.toList(), Currency.SAR, emptyMap())
    return transactions.associate { transaction ->
        val records = transaction.linkedParsedEventIds.mapNotNull(byEvent::get)
        transaction.id to LedgerEvidence(
            references = records
                .map { StatementMatchPolicy.normalizeReference(it.details.transactionReference) }
                .filter { it.isNotEmpty() }
                .toSet(),
            madaAccountId = records.filter { it.details.isDebitCardSms() }
                .firstNotNullOfOrNull { it.accountBehindMovement() },
            creditCardCharge = AccountFlowClassifier.isCreditCardCharge(transaction, scope, flowContext),
        )
    }
}
