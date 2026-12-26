package com.baraa.masroof.domain.matching

import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParsedEvent
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.Locale

/**
 * Facts required for conservative TRANSFER_OUT ↔ TRANSFER_IN matching.
 * Does not import parsing-layer types.
 */
data class TransferMatchCandidate(
    val event: ParsedEvent,
    val transactionReference: String?,
    val occurredAtLocal: LocalDateTime?,
    val receivedAt: Instant,
    val sourceOwnership: OwnershipStatus,
    val destinationOwnership: OwnershipStatus,
    /**
     * Caller-supplied instant for this leg: local wall time in the bank zone when
     * present, otherwise [receivedAt]. The matcher does not read a clock or zone.
     * Used only when exactly one leg has [occurredAtLocal].
     */
    val effectiveOccurredAt: Instant? = null,
) {
    val amount: Money? get() = event.amount
}

data class TransferMatchPair(
    val outgoing: TransferMatchCandidate,
    val incoming: TransferMatchCandidate,
)

/**
 * Pure conservative transfer-pair matcher. No Room / Android.
 *
 * Requires exact Money equality, documented time window, OWNED local sides,
 * mutually unique relationship, and at least one strong identity bridge.
 */
object TransactionMatcher {
    /** Maximum |t1 − t2| for automatic transfer pairing. */
    val TRANSFER_MATCH_WINDOW: Duration = Duration.ofMinutes(10)

    /**
     * How much later the incoming message of a transfer between the user's own accounts at two banks may come, when the
     * holder's name or the exact account proves the pair ([isLateOwnTransfer]). Nothing else is matched past
     * [TRANSFER_MATCH_WINDOW].
     */
    val OWN_TRANSFER_MATCH_WINDOW: Duration = Duration.ofMinutes(30)

    /**
     * Pairs transfer legs inside the caller-supplied candidate set.
     *
     * Callers pass a receipt or bank-local window, not the whole ledger.
     * An exact shared reference or equal bank-local time wins over any other
     * candidate that is merely inside [TRANSFER_MATCH_WINDOW]. Equal best
     * candidates stay unpaired.
     */
    fun findMutuallyUniquePairs(
        candidates: List<TransferMatchCandidate>,
    ): List<TransferMatchPair> {
        val outgoing = candidates.filter {
            it.event.messageFamily == MessageFamily.TRANSFER_OUT &&
                it.event.amount != null &&
                it.sourceOwnership == OwnershipStatus.OWNED
        }
        val incoming = candidates.filter {
            it.event.messageFamily == MessageFamily.TRANSFER_IN &&
                it.event.amount != null &&
                it.destinationOwnership == OwnershipStatus.OWNED
        }

        val byAmount = (outgoing + incoming).groupBy { it.amount }

        val pairs = mutableListOf<TransferMatchPair>()
        for ((_, group) in byAmount) {
            val outs = group.filter { it.event.messageFamily == MessageFamily.TRANSFER_OUT }
            val inns = group.filter { it.event.messageFamily == MessageFamily.TRANSFER_IN }
            if (outs.isEmpty() || inns.isEmpty()) continue
            pairs += uniqueBestPairs(outs, inns)
        }
        return pairs
    }

    private fun uniqueBestPairs(
        outs: List<TransferMatchCandidate>,
        inns: List<TransferMatchCandidate>,
    ): List<TransferMatchPair> {
        val edges = mutableListOf<RankedPair>()
        for (outgoing in outs) {
            for (incoming in inns) {
                val rank = pairRank(outgoing, incoming) ?: continue
                edges += RankedPair(outgoing, incoming, rank)
            }
        }
        if (edges.isEmpty()) return emptyList()

        val bestForOut = edges.groupBy { it.outgoing.event.id }.mapValues { (_, group) ->
            val best = group.minOf { it.rank }
            group.filter { it.rank == best }
        }
        val bestForIn = edges.groupBy { it.incoming.event.id }.mapValues { (_, group) ->
            val best = group.minOf { it.rank }
            group.filter { it.rank == best }
        }

        val pairs = mutableListOf<TransferMatchPair>()
        for ((outId, outEdges) in bestForOut) {
            if (outEdges.size != 1) continue
            val edge = outEdges.single()
            val inEdges = bestForIn[edge.incoming.event.id].orEmpty()
            if (inEdges.size != 1 || inEdges.single().outgoing.event.id != outId) continue
            pairs += TransferMatchPair(edge.outgoing, edge.incoming)
        }
        return pairs
    }

    /**
     * Best identity for a compatible pair. Lower ordinal is stronger.
     * [WINDOW] is only the best rank when nothing more specific is compatible.
     */
    private enum class PairRank {
        REFERENCE,
        EXACT_LOCAL_TIME,
        EXACT_RECEIPT,
        WINDOW,
        /** Bridged only by the holder's name ([hasSameHolderBridge]): every other bridge wins over it, whatever the time. */
        HOLDER,
        /** Past [TRANSFER_MATCH_WINDOW] ([isLateOwnTransfer]): any pair inside it wins. */
        LATE,
    }

    private data class RankedPair(
        val outgoing: TransferMatchCandidate,
        val incoming: TransferMatchCandidate,
        val rank: PairRank,
    )

    private fun pairRank(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): PairRank? {
        if (!compatiblePair(outgoing, incoming)) return null
        if (!withinWindow(outgoing, incoming)) return PairRank.LATE
        if (referencesConflict(outgoing, incoming) || !hasStrongBridge(outgoing, incoming)) return PairRank.HOLDER
        val outRef = normalizedReference(outgoing.transactionReference)
        val inRef = normalizedReference(incoming.transactionReference)
        if (outRef.isNotEmpty() && outRef == inRef) return PairRank.REFERENCE
        val outLocal = outgoing.occurredAtLocal
        val inLocal = incoming.occurredAtLocal
        if (outLocal != null && outLocal == inLocal) return PairRank.EXACT_LOCAL_TIME
        if (outLocal == null && inLocal == null && outgoing.receivedAt == incoming.receivedAt) {
            return PairRank.EXACT_RECEIPT
        }
        return PairRank.WINDOW
    }

    /** Trimmed, case-folded reference; statement matching uses the same reading. */
    fun normalizedReference(value: String?): String =
        value?.trim()?.lowercase(Locale.ROOT).orEmpty()

    private fun referencesConflict(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): Boolean {
        val outRef = normalizedReference(outgoing.transactionReference)
        val inRef = normalizedReference(incoming.transactionReference)
        return outRef.isNotEmpty() && inRef.isNotEmpty() && outRef != inRef
    }

    fun compatiblePair(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): Boolean {
        if (outgoing.event.id == incoming.event.id) return false
        if (outgoing.event.rawSmsId == incoming.event.rawSmsId) return false
        if (outgoing.event.messageFamily != MessageFamily.TRANSFER_OUT) return false
        if (incoming.event.messageFamily != MessageFamily.TRANSFER_IN) return false

        val outAmount = outgoing.event.amount ?: return false
        val inAmount = incoming.event.amount ?: return false
        if (outAmount != inAmount) return false

        if (outgoing.sourceOwnership != OwnershipStatus.OWNED) return false
        if (incoming.destinationOwnership != OwnershipStatus.OWNED) return false
        // Two banks number one movement each in their own way; the holder's name bridges such a pair instead.
        val holder = holderBridge(outgoing, incoming)
        if (referencesConflict(outgoing, incoming) && !holder) return false

        if (!withinWindow(outgoing, incoming)) return isLateOwnTransfer(outgoing, incoming, holder)
        return holder || hasStrongBridge(outgoing, incoming)
    }

    /**
     * An incoming leg at another bank that came after [TRANSFER_MATCH_WINDOW] but inside [OWN_TRANSFER_MATCH_WINDOW],
     * proven by the holder's name or by the exact account; a shared reference alone is not enough this late. Both ends
     * are owned (the caller's check).
     */
    private fun isLateOwnTransfer(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
        holder: Boolean,
    ): Boolean {
        val delay = delay(outgoing, incoming) ?: return false
        if (delay <= TRANSFER_MATCH_WINDOW || delay > OWN_TRANSFER_MATCH_WINDOW) return false
        val banks = listOf(outgoing.event.bank, incoming.event.bank)
        if (Bank.UNKNOWN in banks || banks.first() == banks.last()) return false
        return holder || hasExactAccountBridge(outgoing, incoming)
    }

    /** [hasSameHolderBridge] for an incoming leg that did not arrive before the money left (one minute of clock skew). */
    private fun holderBridge(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): Boolean {
        if (!hasSameHolderBridge(outgoing.event, incoming.event)) return false
        val delay = delay(outgoing, incoming) ?: return false
        return delay >= HOLDER_CLOCK_SKEW.negated()
    }

    /** From [a] to [b], negative when [b] came first: SMS-local times, receipt times, or one of each as instants. */
    private fun delay(a: TransferMatchCandidate, b: TransferMatchCandidate): Duration? {
        val aLocal = a.occurredAtLocal
        val bLocal = b.occurredAtLocal
        if (aLocal != null && bLocal != null) return Duration.between(aLocal, bLocal)
        if (aLocal == null && bLocal == null) return Duration.between(a.receivedAt, b.receivedAt)
        return Duration.between(a.effectiveOccurredAt ?: return null, b.effectiveOccurredAt ?: return null)
    }

    // Exact and symmetric: whole seconds rounded toward negative infinity, so -600.5 s and +600.5 s differed.
    private fun withinWindow(a: TransferMatchCandidate, b: TransferMatchCandidate): Boolean =
        delay(a, b)?.let { it.abs() <= TRANSFER_MATCH_WINDOW } == true

    private fun hasStrongBridge(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): Boolean {
        val outRef = normalizedReference(outgoing.transactionReference)
        val inRef = normalizedReference(incoming.transactionReference)
        if (outRef.isNotEmpty() && outRef == inRef) return true

        return hasIntraBankAccountBridge(outgoing, incoming) || hasExactAccountBridge(outgoing, incoming)
    }

    /** UNKNOWN-side suffix bridge: outgoing UNKNOWN dest masked ↔ incoming known dest masked. */
    private fun hasExactAccountBridge(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): Boolean {
        val outDest = outgoing.event.destinationAccountRef ?: return false
        val inDest = incoming.event.destinationAccountRef ?: return false
        if (outDest.bank != Bank.UNKNOWN) return false
        if (inDest.bank == Bank.UNKNOWN) return false
        val outSuffix = outDest.maskedNumber?.trim().orEmpty()
        val inSuffix = inDest.maskedNumber?.trim().orEmpty()
        if (outSuffix.isEmpty() || inSuffix.isEmpty()) return false
        return outSuffix == inSuffix
    }

    /**
     * An inter-bank transfer whose beneficiary on the OUT leg is the sender on the IN leg, e.g. AlJazira
     * "to: FIRST PERS**" and the STC wallet's "From FIRST PERSON" a minute later. With the OUT source and the IN
     * destination both owned (the caller's check) that person holds both accounts, so it is a move between the
     * user's own accounts. The two banks differ and neither leg names a bank the other contradicts; one name may be
     * masked with trailing `*`, its visible part a prefix of the other, written in full. Short or single-word names
     * never bridge, and neither do two masked ones.
     */
    fun hasSameHolderBridge(
        outgoing: ParsedEvent,
        incoming: ParsedEvent,
    ): Boolean {
        if (outgoing.messageFamily != MessageFamily.TRANSFER_OUT) return false
        if (incoming.messageFamily != MessageFamily.TRANSFER_IN) return false
        if (outgoing.bankNetworkType != BankNetworkType.INTER_BANK) return false
        if (incoming.bankNetworkType == BankNetworkType.INTRA_BANK) return false
        if (outgoing.bank == Bank.UNKNOWN || incoming.bank == Bank.UNKNOWN || outgoing.bank == incoming.bank) return false
        val outDestinationBank = outgoing.destinationAccountRef?.bank
        if (outDestinationBank != null && outDestinationBank != Bank.UNKNOWN && outDestinationBank != incoming.bank) return false
        val inSourceBank = incoming.sourceAccountRef?.bank
        if (inSourceBank != null && inSourceBank != Bank.UNKNOWN && inSourceBank != outgoing.bank) return false
        val beneficiary = HolderName.of(outgoing.counterparty) ?: return false
        val sender = HolderName.of(incoming.counterparty) ?: return false
        return when {
            beneficiary.masked && sender.masked -> false
            beneficiary.masked -> beneficiary.isStartOf(sender.visible)
            sender.masked -> sender.isStartOf(beneficiary.visible)
            else -> beneficiary.visible == sender.visible
        }
    }

    private val HOLDER_CLOCK_SKEW: Duration = Duration.ofMinutes(1)

    /**
     * A counterparty name as the holder bridge compares it: upper case, single spaces, trailing `*` mask removed.
     * At least 8 visible characters in two words, the last of them 3 letters or more ("FIRST PERS**", not "FIRST P**").
     */
    private data class HolderName(val visible: String, val masked: Boolean, val maskedWholeWords: Boolean) {
        /** A masked name starts [full]; a mask after a space hides whole words, so "FIRST PERSON **" is not "FIRST PERSONA". */
        fun isStartOf(full: String): Boolean =
            full == visible || full.startsWith(if (maskedWholeWords) "$visible " else visible)

        companion object {
            private const val MIN_VISIBLE = 8
            private const val MIN_LAST_WORD = 3
            private val SPACES = Regex("\\s+")

            fun of(raw: String?): HolderName? {
                val text = raw?.trim()?.uppercase(Locale.ROOT)?.replace(SPACES, " ") ?: return null
                val visible = text.trimEnd('*', ' ')
                if (visible.length < MIN_VISIBLE || ' ' !in visible || '*' in visible) return null
                if (visible.substringAfterLast(' ').length < MIN_LAST_WORD) return null
                return HolderName(visible, masked = visible.length != text.length, maskedWholeWords = text.trimEnd('*').endsWith(' '))
            }
        }
    }

    /**
     * True when an OUT leg and an IN leg describe the same intra-bank movement
     * (matching source/destination account suffixes on known-bank refs).
     */
    fun hasIntraBankAccountBridge(
        outgoing: TransferMatchCandidate,
        incoming: TransferMatchCandidate,
    ): Boolean = hasIntraBankAccountBridge(outgoing.event, incoming.event)

    fun hasIntraBankAccountBridge(
        outgoing: ParsedEvent,
        incoming: ParsedEvent,
    ): Boolean {
        if (outgoing.messageFamily != MessageFamily.TRANSFER_OUT) return false
        if (incoming.messageFamily != MessageFamily.TRANSFER_IN) return false
        if (outgoing.bankNetworkType != BankNetworkType.INTRA_BANK) {
            return false
        }
        if (incoming.bankNetworkType != BankNetworkType.INTRA_BANK) {
            return false
        }

        val outSource = outgoing.sourceAccountRef ?: return false
        val outDest = outgoing.destinationAccountRef ?: return false
        val inSource = incoming.sourceAccountRef ?: return false
        val inDest = incoming.destinationAccountRef ?: return false

        if (outSource.bank == Bank.UNKNOWN || outDest.bank == Bank.UNKNOWN) return false
        if (inSource.bank == Bank.UNKNOWN || inDest.bank == Bank.UNKNOWN) return false

        val outSourceSuffix = outSource.maskedNumber?.trim().orEmpty()
        val outDestSuffix = outDest.maskedNumber?.trim().orEmpty()
        val inSourceSuffix = inSource.maskedNumber?.trim().orEmpty()
        val inDestSuffix = inDest.maskedNumber?.trim().orEmpty()
        if (outSourceSuffix.isEmpty() || outDestSuffix.isEmpty()) return false
        if (inSourceSuffix.isEmpty() || inDestSuffix.isEmpty()) return false
        if (outgoing.bank != incoming.bank) return false
        if (outSource.bank != inSource.bank || outDest.bank != inDest.bank) return false

        return outSourceSuffix == inSourceSuffix && outDestSuffix == inDestSuffix
    }

    /**
     * Whether [candidate] has a pending opposite-leg intra-bank counterpart in [pending].
     * Used to defer single-leg external posting until ownership can confirm self-transfer.
     */
    fun hasPendingIntraBankCounterpart(
        candidate: TransferMatchCandidate,
        pending: List<TransferMatchCandidate>,
    ): Boolean {
        val amount = candidate.event.amount ?: return false
        return pending.any { other ->
            if (other.event.id == candidate.event.id) return@any false
            if (other.event.rawSmsId == candidate.event.rawSmsId) return@any false
            if (other.event.amount != amount) return@any false
            if (!withinWindow(candidate, other)) return@any false

            when (candidate.event.messageFamily) {
                MessageFamily.TRANSFER_OUT ->
                    other.event.messageFamily == MessageFamily.TRANSFER_IN &&
                        hasIntraBankAccountBridge(candidate.event, other.event)

                MessageFamily.TRANSFER_IN ->
                    other.event.messageFamily == MessageFamily.TRANSFER_OUT &&
                        hasIntraBankAccountBridge(other.event, candidate.event)

                else -> false
            }
        }
    }
}
