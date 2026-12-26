package com.baraa.masroof.ledger

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.assembly.TransactionAssembler
import com.baraa.masroof.domain.assembly.TransactionTiming
import com.baraa.masroof.domain.matching.TransactionMatcher
import com.baraa.masroof.domain.matching.TransferMatchCandidate
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.EffectiveUserDecisions
import com.baraa.masroof.domain.model.ExchangeRateSource
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.LoanReference
import com.baraa.masroof.domain.model.LoanType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Random corpora dense in competing transfers, decisions and shared loans. Each seed is a reproducible case. */
class LedgerProjectorPropertyTest {
    private class Corpus(
        val events: List<LedgerEvidence>,
        val decisions: Map<String, EffectiveUserDecisions>,
        val registry: OwnershipFacts,
        val stored: StoredFacts,
    ) {
        fun project(
            events: List<LedgerEvidence> = this.events,
            decisions: Map<String, EffectiveUserDecisions> = this.decisions,
            stored: StoredFacts = this.stored,
        ) = LedgerProjector.project(events, decisions, registry, stored)
    }

    private val seeds = 0 until 2000

    private val storedTypes = listOf(
        FinancialTransactionType.EXPENSE, FinancialTransactionType.SELF_TRANSFER, FinancialTransactionType.FEE,
        FinancialTransactionType.EXTERNAL_TRANSFER_OUT, FinancialTransactionType.EXTERNAL_TRANSFER_IN, FinancialTransactionType.REFUND,
    )

    /** One refund told by a riyal and a foreign message ([com.baraa.masroof.domain.matching.RefundPairMatcher]). */
    private fun LedgerRow.isRefundPair() = rawSmsIds.size == 2 && transaction.type == FinancialTransactionType.REFUND &&
        transaction.amount.currency == Currency.SAR

    /** Two legs whose own times are further apart than the short window: only an own transfer's late message pairs so. */
    private fun LedgerRow.isLatePair(corpus: Corpus): Boolean {
        val legs = corpus.events.filter { it.event.rawSmsId in rawSmsIds && it.event.messageFamily.isTransfer() }
        val times = legs.map { it.occurredAtLocal }
        return rawSmsIds.size == 2 && legs.size == 2 && null !in times &&
            java.time.Duration.between(times[0], times[1]).abs() > TransactionMatcher.TRANSFER_MATCH_WINDOW
    }

    @Test
    fun theProjectionIsDeterministicAndIgnoresInputOrder() {
        var rows = 0
        var topUps = 0
        var refunds = 0
        var late = 0
        for (seed in seeds) {
            val corpus = corpus(Random(seed))
            val expected = corpus.project()
            rows += expected.rows.size
            topUps += expected.rows.count { it.isCardTopUp(corpus) }
            val derived = expected.rows - corpus.stored.rows.toSet()
            refunds += derived.count { it.isRefundPair() }
            late += derived.count { it.isLatePair(corpus) }
            assertEquals(expected, corpus.project(), "seed $seed")
            assertEquals(expected, corpus.project(corpus.events.shuffled(Random(seed + 1))), "seed $seed")
            assertEquals(expected, corpus.project(decisions = corpus.decisions.entries.shuffled(Random(seed)).associate { it.toPair() }), "seed $seed")
            val shuffledStored = corpus.stored.copy(rows = corpus.stored.rows.shuffled(Random(seed)).map { it.copy(rawSmsIds = it.rawSmsIds.reversed()) })
            assertEquals(expected, corpus.project(stored = shuffledStored), "seed $seed")
        }
        assertTrue(rows > seeds.count(), "corpora must post rows")
        assertTrue(topUps > 30, "corpora must pair card top-ups: $topUps")
        assertTrue(refunds > 30, "corpora must pair refunds told twice: $refunds")
        assertTrue(late > 5, "corpora must pair late own transfers: $late")
    }

    @Test
    fun projectingTheScopeOfAnAffectedSubsetEqualsTheFullProjectionForThatSubset() {
        var narrower = 0
        for (seed in seeds) {
            val random = Random(seed)
            val corpus = corpus(random)
            val full = corpus.project()
            val affected = corpus.events.shuffled(random).take(random.nextInt(1, 4)).map { it.event.rawSmsId }.toSet()
            val scope = LedgerProjector.scope(affected, corpus.events, corpus.decisions, corpus.stored)
            if (scope.size < corpus.events.size) narrower++
            val scoped = corpus.project(
                events = corpus.events.filter { it.event.rawSmsId in scope },
                decisions = corpus.decisions.filterKeys { it in scope },
            )
            assertEquals(full.restrictedTo(affected, corpus.events), scoped.restrictedTo(affected, corpus.events), "seed $seed")
            // The ledger writer writes the whole scope, so every raw SMS in it must project as in the full pass.
            assertEquals(full.restrictedTo(scope, corpus.events), scoped.restrictedTo(scope, corpus.events), "seed $seed")
        }
        assertTrue(narrower > seeds.count() / 2, "most scopes must leave evidence out")
    }

    /**
     * The keep invariant: every stored row is in the projection verbatim, or replaced by (a) one derived row on its
     * raw SMS set with the same type and amount (FEE→LOAN_REPAYMENT allowed), (b) a self-transfer pair joining a stored
     * external or single-leg self-transfer leg, or one refund joining the stored refund of each of its two messages, (c) dropped as a lone, unprotected informational row, or (d) released
     * as a double-posted single-leg self-transfer ([doublePosted], an independent reading of the rule): replaced by a
     * self-transfer pair containing it, or by a lone row of its own leg, or by no row and a PENDING_MATCH candidate, or
     * (e) released because the transfer's other account was marked since ([changedCounterparty]): replaced by such a pair,
     * by a lone row of its own leg with the type its accounts give it, or kept verbatim while neither can be posted.
     * A protected row is always verbatim.
     */
    @Test
    fun everyStoredRowIsKeptVerbatimOrReplacedByAnAllowedRule() {
        var replaced = 0
        var doubles = 0
        var remarked = 0
        var waiting = 0
        for (seed in seeds) {
            val corpus = corpus(Random(seed))
            val result = corpus.project()
            val events = corpus.events.associateBy { it.event.rawSmsId }
            val doublePosted = doublePosted(corpus)
            val changedCounterparty = changedCounterparty(corpus)
            for (row in corpus.stored.rows) {
                if (row.rawSmsIds.singleOrNull() in doublePosted) {
                    val id = row.rawSmsIds.single()
                    val over = result.rows.filter { id in it.rawSmsIds }
                    val pending = result.reviewCandidates.any { it.rawSmsId == id && it.kind == ReviewKind.PENDING_MATCH }
                    val replacement = over.singleOrNull()
                    val pairOrOwn = replacement != null && replacement != row && (replacement.rawSmsIds == listOf(id) ||
                        replacement.rawSmsIds.size == 2 && replacement.transaction.type == FinancialTransactionType.SELF_TRANSFER)
                    assertTrue(pairOrOwn || over.isEmpty() && pending, "seed $seed: double-posted $row became $over")
                    doubles++
                    continue
                }
                changedCounterparty[row.rawSmsIds.singleOrNull()]?.let { type ->
                    val id = row.rawSmsIds.single()
                    val over = result.rows.filter { id in it.rawSmsIds }
                    val pending = result.reviewCandidates.any { it.rawSmsId == id && it.kind == ReviewKind.PENDING_MATCH }
                    val alone = over.singleOrNull()?.let { it.rawSmsIds == listOf(id) && it.transaction.type == type } == true
                    val pair = over.singleOrNull()?.let { it.rawSmsIds.size == 2 && it.transaction.type == FinancialTransactionType.SELF_TRANSFER } == true
                    assertTrue(alone || pair || row in over && !pending, "seed $seed: re-marked $row became $over")
                    val again = corpus.project(stored = corpus.stored.copy(rows = result.rows))
                    assertEquals(over, again.rows.filter { id in it.rawSmsIds }, "seed $seed: a second pass changed re-marked $row")
                    if (row in over) waiting++ else remarked++
                    continue
                }
                if (row in result.rows) continue
                val sameId = result.rows.singleOrNull { it.transaction.id == row.transaction.id }
                if (row.rawSmsIds.isEmpty()) {
                    // A link-less row stays byte for byte unless a derived row took its id.
                    assertTrue(sameId != null && sameId.rawSmsIds.isNotEmpty(), "seed $seed: link-less $row changed")
                    continue
                }
                if (row.rawSmsIds.size > 2) {
                    // Rule (iv): only stale legs leave a self-transfer; the rest stays as the stored row.
                    val rest = sameId?.rawSmsIds.orEmpty()
                    assertTrue(row.transaction.type == FinancialTransactionType.SELF_TRANSFER && row.rawSmsIds.containsAll(rest) &&
                        (sameId == null || sameId.transaction.type == row.transaction.type && sameId.transaction.amount == row.transaction.amount),
                        "seed $seed: $row became $sameId")
                    replaced++
                    continue
                }
                val protected = row.rawSmsIds.any { corpus.decisions[it]?.outcome != null || it in corpus.stored.correctionClosedRawSmsIds }
                assertTrue(!protected, "seed $seed: protected $row changed")
                val over = result.rows.filter { derived -> derived.rawSmsIds.any { it in row.rawSmsIds } }
                val single = row.rawSmsIds.singleOrNull()
                val informational = single != null && over.isEmpty() &&
                    events[single]?.event?.let(com.baraa.masroof.domain.rules.InformationalMessagePolicy::shouldAutoIgnore) == true
                val derived = over.singleOrNull()
                val sameSet = derived != null && derived.rawSmsIds == row.rawSmsIds && derived.transaction.amount == row.transaction.amount &&
                    (derived.transaction.type == row.transaction.type ||
                        row.transaction.type == FinancialTransactionType.FEE && derived.transaction.type == FinancialTransactionType.LOAN_REPAYMENT)
                // (d) a card top-up also joins the stored expense of its purchase.
                val cardTopUp = derived != null && derived.isCardTopUp(corpus) &&
                    row.transaction.type == FinancialTransactionType.EXPENSE
                val joinable = row.transaction.type in setOf(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, FinancialTransactionType.EXTERNAL_TRANSFER_IN) ||
                    row.isSingleLegSelf() || cardTopUp
                val joined = single != null && joinable && derived != null && derived.transaction.type == FinancialTransactionType.SELF_TRANSFER &&
                    derived.rawSmsIds.size == 2 && single in derived.rawSmsIds ||
                    single != null && derived != null && derived.isRefundPair() && row.transaction.type == FinancialTransactionType.REFUND
                assertTrue(informational || sameSet || joined, "seed $seed: $row replaced by $over")
                replaced++
            }
        }
        assertTrue(replaced > 100, "corpora must replace some stored rows: $replaced")
        assertTrue(doubles > 10, "corpora must release double-posted legs: $doubles")
        assertTrue(remarked > 10, "corpora must release legs whose other account was marked: $remarked")
        assertTrue(waiting > 0, "corpora must keep a re-marked row without a replacement: $waiting")
    }

    @Test
    fun everyTransferTheScopeReachesLiesInsideThePairingWindow() {
        var reached = 0
        for (seed in seeds) {
            val transfers = corpus(Random(seed)).events.filter {
                it.event.messageFamily == MessageFamily.TRANSFER_IN || it.event.messageFamily == MessageFamily.TRANSFER_OUT
            }
            for (a in transfers) for (b in transfers) {
                if (a === b || b.event.rawSmsId !in LedgerProjector.scope(listOf(a.event.rawSmsId), listOf(a, b), emptyMap())) continue
                reached++
                val window = LedgerProjector.pairingWindow(a)
                val inside = b.receivedAt in window.receivedAt || b.event.occurredAt?.let { it in window.occurredAt } == true ||
                    b.occurredAtLocal?.let { it in window.occurredAtLocal } == true
                assertTrue(inside, "seed $seed")
            }
        }
        assertTrue(reached > seeds.count(), "corpora must hold reachable transfer legs")
    }

    private fun LedgerProjection.restrictedTo(ids: Set<String>, events: List<LedgerEvidence>): List<Any> {
        val loans = events.filter { it.event.rawSmsId in ids && it.loanType != null }
            .map { LoanReference(it.event.bank, it.loanType!!) }.toSet()
        return listOf(
            rows.filter { row -> row.rawSmsIds.any { it in ids } },
            reviewCandidates.filter { it.rawSmsId in ids },
            settledRawSmsIds.intersect(ids),
            retryRawSmsIds.intersect(ids),
            confirmedLoans.intersect(loans),
        )
    }

    private fun corpus(random: Random): Corpus {
        val accounts = listOf(account("1111"), account("2222"), account("3333"), account("4444", D360), account("55", D360))
        val cards = listOf(CardReference(AJ, "7384"), CardReference(D360, "8080"))
        val statuses = listOf(OwnershipStatus.OWNED, OwnershipStatus.OWNED, OwnershipStatus.OWNED, OwnershipStatus.EXTERNAL, OwnershipStatus.UNKNOWN)
        val registry = OwnershipFacts(
            accounts = accounts.filter { random.nextInt(8) > 0 }.associateWith { statuses.random(random) },
            cards = cards.associateWith { statuses.random(random) },
            loans = if (random.nextBoolean()) mapOf(LoanReference(AJ, LoanType.PERSONAL) to OwnershipStatus.OWNED) else emptyMap(),
        )
        val others = listOf(
            MessageFamily.PURCHASE, MessageFamily.FINANCING_INSTALLMENT, MessageFamily.OTP, MessageFamily.UNKNOWN,
        )
        val networks = listOf(BankNetworkType.INTRA_BANK, BankNetworkType.INTRA_BANK, BankNetworkType.INTER_BANK, null)
        // Each movement is one money move told by up to three SMS: pairs, lone legs and competing legs.
        // Movements sit in clusters a few days apart, so most scopes are narrower than the corpus.
        val events = (0 until random.nextInt(2, 9)).flatMap { _ ->
            val at = T0.plusSeconds(random.nextLong(4) * 86_400 + random.nextLong(0, 1_500))
            val source = accounts.random(random).takeIf { random.nextInt(8) > 0 }
            val destination = accounts.random(random).takeIf { random.nextInt(8) > 0 }
            val amount = listOf("100", "100", "250", "250", "250", "100", "100", null).random(random)
            val network = networks.random(random)
            val reference = listOf(null, "R1", "R2").random(random)
            val single = random.nextInt(3) == 0
            // A card purchase paying a top-up: the top-up names the card at an unknown bank (CardTopUpMatcher).
            val topUpCard = cards.random(random).takeIf { !single && random.nextInt(4) == 0 }
            // One refund told in dollars and in riyals, most of the time with the same stated balance.
            val refund = !single && topUpCard == null && random.nextInt(6) == 0
            val bank = if (random.nextInt(4) == 0) D360 else AJ
            (0 until listOf(1, 2, 2, 2, 3).random(random)).map { leg ->
                val family = when {
                    single -> others.random(random)
                    refund -> MessageFamily.REFUND
                    topUpCard != null -> listOf(MessageFamily.PURCHASE, MessageFamily.TRANSFER_IN).getOrElse(leg) {
                        listOf(MessageFamily.PURCHASE, MessageFamily.TRANSFER_IN).random(random)
                    }
                    leg < 2 && random.nextInt(4) > 0 -> listOf(MessageFamily.TRANSFER_OUT, MessageFamily.TRANSFER_IN)[leg]
                    else -> listOf(MessageFamily.TRANSFER_OUT, MessageFamily.TRANSFER_IN).random(random)
                }
                val legAt = at.plusSeconds(random.nextLong(-120, 120))
                LedgerEvidence(
                    event = event(
                        id = "",
                        family = family,
                        amount = if (random.nextInt(8) == 0) "250" else amount,
                        bank = if (random.nextInt(8) == 0) D360 else bank,
                        source = if (topUpCard != null && family == MessageFamily.TRANSFER_IN) {
                            AccountReference(Bank.UNKNOWN, topUpCard.last4)
                        } else {
                            source
                        },
                        destination = destination,
                        card = (topUpCard ?: cards.first().takeIf { refund } ?: cards.random(random))
                            .takeIf { family == MessageFamily.PURCHASE || refund },
                        merchant = bank.id.removePrefix("BANK_").takeIf { refund || topUpCard != null && random.nextInt(6) > 0 },
                        network = network.takeIf { random.nextInt(5) > 0 } ?: networks.random(random),
                        status = if (random.nextInt(6) == 0) ParseStatus.REVIEW_REQUIRED else ParseStatus.SUCCESS,
                        occurredAt = legAt.minusSeconds(random.nextLong(0, 120)).takeIf { random.nextInt(5) == 0 },
                    ).let { event ->
                        if (refund && leg == 0) event.copy(amount = Money.of("25", Currency.USD))
                        else event.copy(counterparty = "FIRST PERSON".takeIf { family.isTransfer() }) // One holder, so late legs may pair.
                    },
                    // Some SMS arrive hours late; their bank-stated time stays near the movement.
                    receivedAt = legAt.plusSeconds(if (random.nextInt(6) == 0) random.nextLong(3_600, 10_800) else 0),
                    transactionReference = reference.takeIf { random.nextInt(4) > 0 } ?: listOf(null, "R3").random(random),
                    occurredAtLocal = if (refund) LocalDateTime.ofInstant(at, ZoneOffset.ofHours(3))
                    else LocalDateTime.ofInstant(legAt, ZoneOffset.ofHours(3)).minusMinutes(random.nextLong(0, 3))
                        .takeIf { random.nextBoolean() },
                    loanType = LoanType.PERSONAL.takeIf { family == MessageFamily.FINANCING_INSTALLMENT && random.nextInt(4) > 0 },
                    automationConfirmed = random.nextInt(8) == 0,
                    availableBalance = sar(if (random.nextInt(6) == 0) "900" else "1000").takeIf { refund },
                )
            }
        }.shuffled(random).mapIndexed { index, evidence ->
            val id = "s%02d".format(index)
            evidence.copy(event = evidence.event.copy(id = "e-$id", rawSmsId = id))
        }
        val ids = events.map { it.event.rawSmsId }
        val stored = StoredFacts(storedRows(random, events, registry), ids.filter { random.nextInt(6) == 0 }.toSet())
        // A posting decision naming an SMS that a stored row of another decided SMS links (keep rule (i) wins).
        val conflict = stored.rows.firstOrNull { it.rawSmsIds.isNotEmpty() && random.nextBoolean() }?.rawSmsIds?.first()?.let { kept ->
            val other = ids.filter { it != kept }.randomOrNull(random) ?: return@let emptyList()
            listOf(
                UserDecision(
                    other, UserDecisionKind.SELF_TRANSFER_PAIR, T0, pairedRawSmsId = kept,
                    transactionType = FinancialTransactionType.SELF_TRANSFER, occurredAt = T0, occurredAtZone = "UTC",
                ),
                UserDecision(kept, UserDecisionKind.FINANCIAL_TYPE, T0),
            )
        }.orEmpty()
        return Corpus(events, fold(decisionRows(random, ids) + conflict), registry, stored)
    }

    /**
     * Stored rows link one, two or three raw SMS, never one SMS twice; some link raw SMS without evidence, a few link
     * none. A quarter of the corpora store a consistent earlier ledger instead: the projection with nothing stored;
     * an eighth store the old per-leg ledger: every transfer leg as its own single-leg self-transfer.
     */
    private fun storedRows(random: Random, events: List<LedgerEvidence>, registry: OwnershipFacts): List<LedgerRow> {
        when (random.nextInt(8)) {
            0, 1 -> return LedgerProjector.project(events, emptyMap(), registry, StoredFacts()).rows
            2 -> return events.filter { it.event.messageFamily.isTransfer() }
                .map { storedRow(it.event.rawSmsId, type = FinancialTransactionType.SELF_TRANSFER) }
        }
        val ids = events.map { it.event.rawSmsId }
        val storedIds = (ids.filter { random.nextInt(3) == 0 } + listOf("ghost1", "ghost2").filter { random.nextInt(3) == 0 }).shuffled(random)
        val sets = mutableListOf<List<String>>()
        var rest = storedIds
        while (rest.isNotEmpty()) {
            val size = listOf(1, 1, 1, 2, 2, 3).random(random).coerceAtMost(rest.size)
            sets += rest.take(size)
            rest = rest.drop(size)
        }
        fun row(vararg set: String) = storedRow(
            *set, zone = listOf("Asia/Dubai", "Asia/Riyadh", null).random(random), type = storedTypes.random(random),
            rate = BigDecimal("3.75").takeIf { random.nextBoolean() }, rateSource = ExchangeRateSource.SMS,
        )
        val linkless = (0 until random.nextInt(0, 3)).map { n ->
            row("none").let {
                LedgerRow(it.transaction.copy(id = "transaction:linkless-$n", linkedParsedEventIds = emptyList()), emptyList())
            }
        }
        return sets.map { row(*it.toTypedArray()) } + linkless
    }

    /**
     * The double-posted rule read from the inputs alone: unprotected stored single-leg self-transfers of one raw SMS,
     * not in a mutually unique pair among the eligible transfer legs, each with another such row as its pending
     * intra-bank counterpart.
     */
    private fun doublePosted(corpus: Corpus): Set<String> {
        val eligible = corpus.events.filter { record ->
            val decided = corpus.decisions[record.event.rawSmsId] ?: EffectiveUserDecisions.NONE
            (record.event.messageFamily == MessageFamily.TRANSFER_IN || record.event.messageFamily == MessageFamily.TRANSFER_OUT) &&
                !decided.isNonFinancial &&
                TransactionAssembler.isAutomationEligible(record.event, record.automationConfirmed || decided.confirmsFinancial)
        }.associate { record ->
            val event = record.event
            event.rawSmsId to TransferMatchCandidate(
                event, record.transactionReference, record.occurredAtLocal, record.receivedAt,
                corpus.registry.account(event.sourceAccountRef), corpus.registry.account(event.destinationAccountRef),
                TransactionTiming.effectiveOccurredAt(event, record.occurredAtLocal, record.receivedAt),
            )
        }
        val paired = TransactionMatcher.findMutuallyUniquePairs(eligible.values.toList())
            .flatMap { listOf(it.outgoing.event.rawSmsId, it.incoming.event.rawSmsId) }.toSet()
        val singles = corpus.stored.rows.filter { it.isSingleLegSelf() }.map { it.rawSmsIds.single() }.filter { id ->
            corpus.decisions[id]?.outcome == null && id !in corpus.stored.correctionClosedRawSmsIds && id in eligible && id !in paired
        }
        return singles.filterTo(mutableSetOf()) { id ->
            singles.any { other -> other != id && TransactionMatcher.hasPendingIntraBankCounterpart(eligible.getValue(id), listOf(eligible.getValue(other))) }
        }
    }

    /**
     * Rule (e) read from the inputs alone: each unprotected stored lone transfer whose own account is owned and whose
     * other account now contradicts the stored type, with the type a lone leg takes.
     */
    private fun changedCounterparty(corpus: Corpus): Map<String, FinancialTransactionType> = corpus.stored.rows.mapNotNull { row ->
        val id = row.rawSmsIds.singleOrNull() ?: return@mapNotNull null
        val record = corpus.events.firstOrNull { it.event.rawSmsId == id } ?: return@mapNotNull null
        val decided = corpus.decisions[id] ?: EffectiveUserDecisions.NONE
        if (decided.outcome != null || id in corpus.stored.correctionClosedRawSmsIds || record.event.amount != row.transaction.amount ||
            !TransactionAssembler.isAutomationEligible(record.event, record.automationConfirmed || decided.confirmsFinancial)) return@mapNotNull null
        val source = corpus.registry.account(record.event.sourceAccountRef)
        val destination = corpus.registry.account(record.event.destinationAccountRef)
        val (own, other, external) = when (record.event.messageFamily) {
            MessageFamily.TRANSFER_OUT -> Triple(source, destination, FinancialTransactionType.EXTERNAL_TRANSFER_OUT)
            MessageFamily.TRANSFER_IN -> Triple(destination, source, FinancialTransactionType.EXTERNAL_TRANSFER_IN)
            else -> return@mapNotNull null
        }
        val storedExternal = row.transaction.type in setOf(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, FinancialTransactionType.EXTERNAL_TRANSFER_IN)
        when {
            own != OwnershipStatus.OWNED -> null
            storedExternal && other == OwnershipStatus.OWNED -> id to FinancialTransactionType.SELF_TRANSFER
            row.isSingleLegSelf() && other == OwnershipStatus.EXTERNAL -> id to external
            else -> null
        }
    }.toMap()

    /** A purchase and the top-up it paid, posted as one self-transfer (from the card or the purchase's account). */
    private fun LedgerRow.isCardTopUp(corpus: Corpus) = transaction.type == FinancialTransactionType.SELF_TRANSFER &&
        corpus.events.any { it.event.rawSmsId in rawSmsIds && it.event.messageFamily == MessageFamily.PURCHASE }

    private fun LedgerRow.isSingleLegSelf() =
        rawSmsIds.size == 1 && transaction.type == FinancialTransactionType.SELF_TRANSFER && transaction.linkedParsedEventIds.size == 1

    private fun decisionRows(random: Random, ids: List<String>) = (0 until random.nextInt(0, 4)).map {
        val subject = ids.random(random)
        val posting = UserDecision(
            subject, UserDecisionKind.FINANCIAL_TYPE, T0,
            transactionType = FinancialTransactionType.EXPENSE, sourceContainerId = "chosen",
            occurredAt = T0, occurredAtZone = "Asia/Riyadh",
        )
        when (random.nextInt(5)) {
            0 -> posting
            1 -> posting.copy(kind = UserDecisionKind.SELF_TRANSFER_PAIR, pairedRawSmsId = ids.random(random).takeIf { it != subject })
            2 -> UserDecision(subject, UserDecisionKind.NON_FINANCIAL, T0)
            3 -> UserDecision(subject, UserDecisionKind.EXTERNAL_TRANSFER, T0)
            else -> UserDecision(subject, UserDecisionKind.RESTORE, T0)
        }
    }
}
