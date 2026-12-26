package com.baraa.masroof.domain.matching

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.MerchantNameNormalizer
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParsedEvent
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** One refund message: the facts the matcher reads. */
data class RefundCandidate(val event: ParsedEvent, val occurredAtLocal: LocalDateTime?, val availableBalance: Money?)

/** One refund told twice; [riyals] carries the amount that reached the card. */
data class RefundPair(val riyals: RefundCandidate, val foreign: RefundCandidate)

/**
 * Two messages of one card refund (owner, 2026-12-26): one in the shop's currency, one in riyals with the fee. The two
 * amounts prove nothing about each other, so everything else the bank stated must be equal: bank, card, merchant
 * ([MerchantNameNormalizer]), minute and available balance. A fact either message lacks, or a third message that fits,
 * leaves them apart. Pure, no Room / Android.
 */
object RefundPairMatcher {
    fun isRefund(event: ParsedEvent): Boolean =
        event.messageFamily == MessageFamily.REFUND && event.amount != null && !event.cardRef?.last4.isNullOrBlank()

    fun compatible(riyals: RefundCandidate, foreign: RefundCandidate): Boolean {
        if (!isRefund(riyals.event) || !isRefund(foreign.event) || riyals.event.rawSmsId == foreign.event.rawSmsId) return false
        if (riyals.event.amount?.currency != Currency.SAR || foreign.event.amount?.currency == Currency.SAR) return false
        if (riyals.event.bank != foreign.event.bank || riyals.event.cardRef != foreign.event.cardRef) return false
        if (riyals.availableBalance == null || riyals.availableBalance != foreign.availableBalance) return false
        if (riyals.occurredAtLocal == null || riyals.minute() != foreign.minute()) return false
        return riyals.merchantKey() != null && riyals.merchantKey() == foreign.merchantKey()
    }

    /** Pairs each riyal refund with the one foreign refund it fits when that one fits no other. */
    fun findMutuallyUniquePairs(candidates: List<RefundCandidate>): List<RefundPair> = candidates.mapNotNull { riyals ->
        val foreign = candidates.filter { compatible(riyals, it) }.singleOrNull() ?: return@mapNotNull null
        RefundPair(riyals, foreign).takeIf { candidates.count { compatible(it, foreign) } == 1 }
    }.sortedBy { it.riyals.event.id }

    private fun RefundCandidate.minute(): LocalDateTime? = occurredAtLocal?.truncatedTo(ChronoUnit.MINUTES)
    private fun RefundCandidate.merchantKey(): String? = event.merchant?.let(MerchantNameNormalizer::key)?.takeIf { it.isNotEmpty() }
}
