package com.baraa.masroof.ledger

import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.ids.TransactionIdFactory
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.ExchangeRateSource
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.LoanReference
import com.baraa.masroof.domain.model.LoanType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** One case per rule of the old reconciliation that the derived ledger must reproduce. */
class LedgerProjectorTest {
    private val ownedA = account("1111")
    private val ownedB = account("2222")
    private val card = CardReference(AJ, "7271")
    private val owned = OwnershipFacts(
        accounts = mapOf(ownedA to OwnershipStatus.OWNED, ownedB to OwnershipStatus.OWNED),
        cards = mapOf(card to OwnershipStatus.OWNED),
    )

    private fun purchase(id: String, status: ParseStatus = ParseStatus.SUCCESS) =
        evidence(event(id, MessageFamily.PURCHASE, card = card, status = status), T0)

    private fun intraBank(id: String, family: MessageFamily, at: Instant = T0, reference: String? = null) =
        evidence(
            event(id, family, source = ownedA, destination = ownedB, network = BankNetworkType.INTRA_BANK),
            at, transactionReference = reference,
        )

    @Test
    fun resolvedReviewShortCircuits() {
        val posted = Instant.parse("2026-07-31T21:00:00Z")
        val decisions = fold(
            listOf(
                UserDecision("p1", UserDecisionKind.NON_FINANCIAL, T0),
                UserDecision(
                    "p2", UserDecisionKind.FINANCIAL_TYPE, T0, transactionType = FinancialTransactionType.INCOME,
                    destinationContainerId = "dest", occurredAt = posted, occurredAtZone = "Asia/Riyadh",
                ),
                UserDecision("p3", UserDecisionKind.EXTERNAL_TRANSFER, T0),
                UserDecision("p4", UserDecisionKind.RESTORE, T0),
                UserDecision(
                    "out", UserDecisionKind.SELF_TRANSFER_PAIR, T0, pairedRawSmsId = "in",
                    transactionType = FinancialTransactionType.SELF_TRANSFER, occurredAt = posted,
                    occurredAtZone = "Asia/Riyadh",
                ),
            ),
        )
        val result = project(
            listOf(
                purchase("p1"), purchase("p2"), purchase("p3"), purchase("p4", ParseStatus.REVIEW_REQUIRED),
                intraBank("out", MessageFamily.TRANSFER_OUT), intraBank("in", MessageFamily.TRANSFER_IN),
            ),
            decisions, owned,
        )

        val byIds = result.rows.associateBy { it.rawSmsIds }
        assertEquals(setOf(listOf("p2"), listOf("p4"), listOf("in", "out")), byIds.keys)
        val decided = byIds.getValue(listOf("p2")).transaction
        assertEquals(FinancialTransactionType.INCOME, decided.type)
        assertEquals("dest", decided.destinationContainerId)
        assertEquals(posted, decided.occurredAt)
        assertEquals(FinancialTransactionType.EXPENSE, byIds.getValue(listOf("p4")).transaction.type)
        val pair = byIds.getValue(listOf("in", "out")).transaction
        assertEquals(TransactionIdFactory.fromRawSmsIds(listOf("in", "out")), pair.id)
        assertEquals(listOf("e-in", "e-out"), pair.linkedParsedEventIds)
        assertEquals(setOf("p1", "p2", "p3", "p4", "out", "in"), result.settledRawSmsIds)
        assertEquals(emptyList<LedgerReviewCandidate>(), result.reviewCandidates)
    }

    @Test
    fun informationalFamiliesAreIgnoredEvenWhenAStoredRowLinksThem() {
        val result = project(
            listOf(
                evidence(event("otp", MessageFamily.OTP, card = card), T0),
                evidence(event("note", MessageFamily.BALANCE_NOTICE, source = ownedA), T0),
                evidence(event("unknown", MessageFamily.UNKNOWN), T0),
            ),
            registry = owned,
            stored = StoredFacts(rows = listOf(storedRow("otp"))),
        )

        assertEquals(emptyList<LedgerRow>(), result.rows)
        assertEquals(setOf("otp", "note"), result.settledRawSmsIds)
        assertEquals(
            listOf(LedgerReviewCandidate("unknown", ReviewKind.NEEDS_REVIEW, listOf("unknown_message_family"))),
            result.reviewCandidates,
        )
    }

    @Test
    fun aStoredSingleLegSelfTransferGivesWayToItsPair_andAnAmbiguousOneIsKept() {
        val stored = StoredFacts(rows = listOf(storedRow("out", type = FinancialTransactionType.SELF_TRANSFER)))
        val paired = project(
            listOf(intraBank("out", MessageFamily.TRANSFER_OUT), intraBank("in", MessageFamily.TRANSFER_IN, T0.plusSeconds(60))),
            registry = owned, stored = stored,
        )
        assertEquals(listOf(listOf("in", "out")), paired.rows.map { it.rawSmsIds })
        assertEquals(FinancialTransactionType.SELF_TRANSFER, paired.rows.single().transaction.type)

        val ambiguous = project(
            listOf(
                intraBank("out", MessageFamily.TRANSFER_OUT),
                intraBank("in1", MessageFamily.TRANSFER_IN, T0.plusSeconds(60)),
                intraBank("in2", MessageFamily.TRANSFER_IN, T0.plusSeconds(60)),
            ),
            registry = owned, stored = stored,
        )
        // Keep rule (ii): the projection derives no row for "out", so its stored row stays (the old pass released it).
        assertEquals(stored.rows, ambiguous.rows)
        assertEquals(listOf("in1", "in2"), ambiguous.reviewCandidates.map { it.rawSmsId })
        assertTrue(ambiguous.reviewCandidates.all { it.kind == ReviewKind.PENDING_MATCH })
        assertTrue("out" in ambiguous.settledRawSmsIds)
    }

    private val sameMinuteLegs = listOf(
        intraBank("out1", MessageFamily.TRANSFER_OUT),
        intraBank("out2", MessageFamily.TRANSFER_OUT, T0.plusSeconds(1)),
        intraBank("in1", MessageFamily.TRANSFER_IN, T0.plusSeconds(2)),
        intraBank("in2", MessageFamily.TRANSFER_IN, T0.plusSeconds(3)),
    )

    private fun singleLegSelf(vararg ids: String) =
        StoredFacts(rows = ids.map { storedRow(it, type = FinancialTransactionType.SELF_TRANSFER) })

    @Test
    fun doublePostedAmbiguousLegsAreReleasedToPendingMatch_inAFullAndAScopedProjection() {
        val stored = singleLegSelf("out1", "out2", "in1", "in2")
        val result = project(sameMinuteLegs, registry = owned, stored = stored)
        assertEquals(emptyList<LedgerRow>(), result.rows)
        assertEquals(listOf("in1", "in2", "out1", "out2"), result.reviewCandidates.map { it.rawSmsId })
        assertTrue(result.reviewCandidates.all { it.kind == ReviewKind.PENDING_MATCH })
        // The scope of one leg reaches every row the rule reads.
        assertEquals(setOf("out1", "out2", "in1", "in2"), LedgerProjector.scope(listOf("out1"), sameMinuteLegs, emptyMap(), stored))
    }

    @Test
    fun lonePostedLegsWhoseCounterpartIsUnlinkedAreKept() {
        // Two transfers posted alone as they arrived, then one ambiguous in-leg: today's own ledger, never released.
        val stored = singleLegSelf("out1", "out2")
        val result = project(sameMinuteLegs.take(3), registry = owned, stored = stored)
        assertEquals(stored.rows, result.rows)
        assertEquals(listOf("in1"), result.reviewCandidates.map { it.rawSmsId })
    }

    @Test
    fun aProtectedDoublePostedLegIsKept_andTheUnprotectedOnesAreReleased() {
        val stored = singleLegSelf("out1", "out2", "in1", "in2")
        val decisions = fold(listOf(UserDecision("out1", UserDecisionKind.FINANCIAL_TYPE, T0)))
        val result = project(sameMinuteLegs, decisions, owned, stored)
        assertEquals(listOf(listOf("out1")), result.rows.map { it.rawSmsIds })
        assertEquals(listOf("in1", "in2", "out2"), result.reviewCandidates.map { it.rawSmsId })
        assertTrue(result.reviewCandidates.all { it.kind == ReviewKind.PENDING_MATCH })
    }

    @Test
    fun aLoneOwnedLegPostsAlone_butAnUnpairableCounterpartKeepsBothPending() {
        val lone = project(listOf(intraBank("out", MessageFamily.TRANSFER_OUT)), registry = owned)
        assertEquals(FinancialTransactionType.SELF_TRANSFER, lone.rows.single().transaction.type)
        assertEquals(listOf("out"), lone.rows.single().rawSmsIds)

        // Conflicting references never pair, but the intra-bank bridge still makes each the other's counterpart.
        val pending = project(
            listOf(
                intraBank("out", MessageFamily.TRANSFER_OUT, reference = "A"),
                intraBank("in", MessageFamily.TRANSFER_IN, T0.plusSeconds(60), reference = "B"),
            ),
            registry = owned,
        )
        assertEquals(emptyList<LedgerRow>(), pending.rows)
        assertEquals(
            listOf("in", "out").map { LedgerReviewCandidate(it, ReviewKind.PENDING_MATCH, listOf("transfer_pending_match")) },
            pending.reviewCandidates,
        )
    }

    @Test
    fun postedExternalLegsJoinIntoOnePair_unlessACorrectionClosureProtectsOne() {
        val externalDestination = account("99", D360)
        val ownedDestination = account("9999", D360)
        val registry = owned.copy(
            accounts = owned.accounts + mapOf(
                externalDestination to OwnershipStatus.EXTERNAL, ownedDestination to OwnershipStatus.OWNED,
            ),
        )
        val events = listOf(
            evidence(
                event("out", MessageFamily.TRANSFER_OUT, source = ownedA, destination = externalDestination,
                    network = BankNetworkType.INTER_BANK),
                T0, transactionReference = "REF1",
            ),
            evidence(
                event("in", MessageFamily.TRANSFER_IN, bank = D360, destination = ownedDestination,
                    network = BankNetworkType.INTER_BANK),
                T0.plusSeconds(120), transactionReference = "ref1",
            ),
        )

        val joined = project(events, registry = registry).rows.single()
        assertEquals(FinancialTransactionType.SELF_TRANSFER, joined.transaction.type)
        assertEquals(listOf("in", "out"), joined.rawSmsIds)
        assertEquals(FinancialContainerIdFactory.accountId(ownedDestination), joined.transaction.destinationContainerId)

        val protected = project(events, registry = registry, stored = StoredFacts(correctionClosedRawSmsIds = setOf("out")))
        assertEquals(
            listOf(FinancialTransactionType.EXTERNAL_TRANSFER_IN, FinancialTransactionType.EXTERNAL_TRANSFER_OUT),
            protected.rows.sortedBy { it.rawSmsIds.single() }.map { it.transaction.type },
        )
    }

    /**
     * in2 makes out and in1 ambiguous, so all three wait. A correction closure keeps in2 out of the upgrade, where out
     * and in1 are then unique, but the upgrade joins only a posted external or single-leg self-transfer leg: neither
     * is posted, so they stay pending.
     */
    @Test
    fun theUpgradeNeverPairsTwoLegsThatAreBothUnposted() {
        val result = project(
            listOf(intraBank("out", MessageFamily.TRANSFER_OUT), intraBank("in1", MessageFamily.TRANSFER_IN), intraBank("in2", MessageFamily.TRANSFER_IN)),
            registry = owned, stored = StoredFacts(correctionClosedRawSmsIds = setOf("in2")),
        )
        assertEquals(emptyList<LedgerRow>(), result.rows)
        assertEquals(listOf("in1", "in2", "out"), result.reviewCandidates.map { it.rawSmsId })
    }

    @Test
    fun aFinancingInstallmentRepaysAPreConfirmedLoan_whateverTheOrder() {
        val loan = LoanReference(AJ, LoanType.PERSONAL)
        fun installment(id: String, source: AccountReference, loanType: LoanType?) =
            evidence(event(id, MessageFamily.FINANCING_INSTALLMENT, source = source), T0, loanType = loanType)
        val events = listOf(
            installment("i1", account("5555"), LoanType.PERSONAL),
            installment("i2", ownedA, LoanType.PERSONAL),
            installment("i3", ownedA, null),
        )
        // i2 was stored as FEE by an older assembler.
        val stored = StoredFacts(rows = listOf(storedRow("i2", type = FinancialTransactionType.FEE)))

        val result = project(events, registry = owned, stored = stored)
        assertEquals(setOf(loan), result.confirmedLoans)
        val repayment = result.rows.single()
        assertEquals(listOf("i2"), repayment.rawSmsIds)
        assertEquals(FinancialTransactionType.LOAN_REPAYMENT, repayment.transaction.type)
        assertEquals(FinancialContainerIdFactory.loanId(AJ, LoanType.PERSONAL), repayment.transaction.destinationContainerId)
        assertEquals(
            mapOf(
                "i1" to listOf("loan_repayment_ownership_unresolved"),
                "i3" to listOf("loan_repayment_missing_containers_or_type"),
            ),
            result.reviewCandidates.associate { it.rawSmsId to it.reasons },
        )
        assertEquals(result, project(events.reversed(), registry = owned, stored = stored))
        // An owned loan is not confirmed again.
        assertEquals(emptySet<LoanReference>(), project(events, registry = owned.copy(loans = mapOf(loan to OwnershipStatus.OWNED))).confirmedLoans)
    }

    @Test
    fun completeExchangeRatePairIsAnInputAndTheZoneIsAlwaysRiyadh() {
        val d360Card = CardReference(D360, "4444")
        val evidence = evidence(
            event("fx", MessageFamily.PURCHASE, bank = D360, card = d360Card), T0,
            occurredAtLocal = LocalDateTime.parse("2026-08-01T10:00:00"),
        )
        val registry = OwnershipFacts(cards = mapOf(d360Card to OwnershipStatus.OWNED))
        val stored = StoredFacts(
            rows = listOf(storedRow("fx", zone = "Asia/Dubai", rate = BigDecimal("3.75"), rateSource = ExchangeRateSource.SMS)),
        )

        val row = project(listOf(evidence), registry = registry, stored = stored).rows.single().transaction
        assertEquals(Instant.parse("2026-08-01T07:00:00Z"), row.occurredAt)
        assertEquals("Asia/Riyadh", row.occurredAtZone)
        assertEquals(BigDecimal("3.75"), row.appliedExchangeRate)
        assertEquals(ExchangeRateSource.SMS, row.exchangeRateSource)

        val fresh = project(listOf(evidence), registry = registry).rows.single().transaction
        assertEquals(Instant.parse("2026-08-01T07:00:00Z"), fresh.occurredAt)
        assertEquals("Asia/Riyadh", fresh.occurredAtZone)
        assertEquals(null, fresh.appliedExchangeRate)

        val half = StoredFacts(rows = listOf(storedRow("fx", zone = "Asia/Dubai", rate = BigDecimal("3.75"))))
        assertEquals(null, project(listOf(evidence), registry = registry, stored = half).rows.single().transaction.appliedExchangeRate)
    }

    @Test
    fun aDecidedPairThatConflictsWithAnEarlierDecisionIsRetried() {
        val posted = Instant.parse("2026-07-31T21:00:00Z")
        val decisions = fold(
            listOf(
                UserDecision(
                    "b", UserDecisionKind.SELF_TRANSFER_PAIR, T0, pairedRawSmsId = "a",
                    transactionType = FinancialTransactionType.SELF_TRANSFER, occurredAt = posted, occurredAtZone = "UTC",
                ),
                UserDecision(
                    "a", UserDecisionKind.FINANCIAL_TYPE, T0, transactionType = FinancialTransactionType.EXPENSE,
                    occurredAt = posted, occurredAtZone = "UTC",
                ),
            ),
        )
        val result = project(listOf(purchase("a"), purchase("b")), decisions, owned)
        assertEquals(listOf(listOf("a")), result.rows.map { it.rawSmsIds })
        assertEquals(setOf("b"), result.retryRawSmsIds)
        assertEquals(setOf("a"), result.settledRawSmsIds)
    }

    /** "a" is left to automatic assembly by a later bare decision, but b's pair already linked it: its row conflicts. */
    @Test
    fun anAutomaticRowThatConflictsWithADecidedPairIsRetried() {
        val posted = Instant.parse("2026-07-31T21:00:00Z")
        val decisions = fold(
            listOf(
                UserDecision(
                    "b", UserDecisionKind.SELF_TRANSFER_PAIR, T0, pairedRawSmsId = "a",
                    transactionType = FinancialTransactionType.SELF_TRANSFER, occurredAt = posted, occurredAtZone = "UTC",
                ),
                UserDecision("a", UserDecisionKind.FINANCIAL_TYPE, T0),
            ),
        )
        val result = project(listOf(purchase("a"), purchase("b")), decisions, owned)
        assertEquals(listOf(listOf("a", "b")), result.rows.map { it.rawSmsIds })
        assertEquals(setOf("a"), result.retryRawSmsIds)
    }

    /**
     * Legs without an SMS-local time pair on receipt times, inclusive of the window's end, even when their parsed
     * times lie further apart; the scope of one leg must then reach the other.
     */
    @Test
    fun theScopeReachesALegReceivedExactlyOneWindowLater() {
        val window = Duration.ofMinutes(10)
        fun leg(id: String, family: MessageFamily, received: Instant, parsed: Instant) =
            intraBank(id, family, received).let { it.copy(event = it.event.copy(occurredAt = parsed)) }
        val events = listOf(
            leg("out", MessageFamily.TRANSFER_OUT, T0, T0),
            leg("in", MessageFamily.TRANSFER_IN, T0.plus(window), T0.plus(window).plusSeconds(60)),
        )
        assertEquals(listOf(listOf("in", "out")), project(events, registry = owned).rows.map { it.rawSmsIds })
        assertEquals(setOf("in", "out"), LedgerProjector.scope(listOf("out"), events, emptyMap()))
    }

    /** A decided pair takes the counterparty of the decision's subject first; a leg of zero, either one, rebuilds no row. */
    @Test
    fun aDecidedPairNamesTheSubjectsCounterparty_andAZeroAmountOnAnyLegRebuildsNothing() {
        val decision = UserDecision(
            "out", UserDecisionKind.SELF_TRANSFER_PAIR, T0, pairedRawSmsId = "in",
            transactionType = FinancialTransactionType.SELF_TRANSFER, occurredAt = T0, occurredAtZone = "Asia/Riyadh",
        )
        val out = intraBank("out", MessageFamily.TRANSFER_OUT).event.copy(counterparty = "FIRST PERS**")
        val inn = intraBank("in", MessageFamily.TRANSFER_IN).event.copy(counterparty = "FIRST PERSON")
        assertEquals("FIRST PERS**", LedgerProjector.decidedRow(decision, listOf(out, inn))?.transaction?.counterparty)
        assertEquals(null, LedgerProjector.decidedRow(decision, listOf(out.copy(amount = sar("0")), inn)))
        assertEquals(null, LedgerProjector.decidedRow(decision, listOf(out, inn.copy(amount = sar("0")))))
        assertEquals(null, LedgerProjector.decidedRow(decision, listOf(out, inn.copy(amount = null))))
    }

    /**
     * A decided pair refused for a leg of zero sends both its SMS to review; neither is left to automatic matching,
     * where the subject leg would pair with a third transfer of the same amount.
     */
    @Test
    fun aDecidedPairWithAZeroLegSendsBothLegsToReview() {
        val decisions = fold(
            listOf(
                UserDecision(
                    "out", UserDecisionKind.SELF_TRANSFER_PAIR, T0, pairedRawSmsId = "in",
                    transactionType = FinancialTransactionType.SELF_TRANSFER, occurredAt = T0, occurredAtZone = "Asia/Riyadh",
                ),
            ),
        )
        val zeroIn = intraBank("in", MessageFamily.TRANSFER_IN).let { it.copy(event = it.event.copy(amount = sar("0"))) }
        val result = project(
            listOf(intraBank("out", MessageFamily.TRANSFER_OUT), zeroIn, intraBank("other-in", MessageFamily.TRANSFER_IN)),
            decisions, owned,
        )
        assertEquals(emptyList<List<String>>(), result.rows.map { it.rawSmsIds }.filter { "out" in it || "in" in it })
        assertEquals(
            listOf(
                LedgerReviewCandidate("in", ReviewKind.NEEDS_REVIEW, listOf("needs_review")),
                LedgerReviewCandidate("out", ReviewKind.NEEDS_REVIEW, listOf("needs_review")),
            ),
            result.reviewCandidates.filter { it.rawSmsId == "in" || it.rawSmsId == "out" },
        )
    }

    /** A backfilled decision of a row with no stored zone rebuilds that row from nothing, still without a zone. */
    @Test
    fun aDecidedPostingWithoutAZoneRebuildsTheRowWithoutOne() {
        val posted = Instant.parse("2026-07-31T21:00:00Z")
        val decisions = fold(
            listOf(
                UserDecision(
                    "a", UserDecisionKind.FINANCIAL_TYPE, T0, transactionType = FinancialTransactionType.INCOME,
                    occurredAt = posted, sourceContainerId = "account:x",
                ),
            ),
        )
        val row = project(listOf(purchase("a")), decisions, owned).rows.single().transaction
        assertEquals(FinancialTransactionType.INCOME to posted, row.type to row.occurredAt)
        assertEquals(null to "account:x", row.occurredAtZone to row.sourceContainerId)
        val noTime = fold(listOf(UserDecision("a", UserDecisionKind.FINANCIAL_TYPE, T0, transactionType = FinancialTransactionType.INCOME)))
        assertEquals(null, LedgerProjector.decidedRow(noTime.getValue("a").outcome!!, listOf(purchase("a").event)))
    }
}
