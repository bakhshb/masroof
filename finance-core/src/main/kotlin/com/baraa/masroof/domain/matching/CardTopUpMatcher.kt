package com.baraa.masroof.domain.matching

import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParsedEvent
import java.time.Duration
import java.time.Instant

/** One leg of a card top-up: the facts the matcher reads, with ownership resolved by the caller. */
data class CardTopUpCandidate(
    val event: ParsedEvent,
    /** The leg's effective time (`TransactionTiming.effectiveOccurredAt`). */
    val occurredAt: Instant,
    /** A purchase: its card. A top-up: its destination account. */
    val ownership: OwnershipStatus,
)

data class CardTopUpPair(val purchase: CardTopUpCandidate, val topUp: CardTopUpCandidate)

/**
 * A purchase on one of the user's cards that paid for a top-up of one of the user's own accounts, e.g. an AlJazira
 * credit-card purchase at barq and the barq wallet's "money added, card **1234". The top-up names the paying card
 * only as its source at a bank the message does not name, so the bridge is the card's last four digits, the exact
 * amount, a purchase merchant that names the topped-up bank (owner: "a purchase at barq or STC BANK") and the
 * [TransactionMatcher.TRANSFER_MATCH_WINDOW]; both sides must be owned and the pair mutually unique. The merchant
 * keeps an ordinary transfer from an account that happens to end in the card's digits out. Pure, no Room / Android.
 */
object CardTopUpMatcher {
    fun isPurchase(event: ParsedEvent): Boolean =
        event.messageFamily == MessageFamily.PURCHASE && event.amount != null && !event.cardRef?.last4.isNullOrBlank()

    fun isTopUp(event: ParsedEvent): Boolean =
        event.messageFamily == MessageFamily.TRANSFER_IN && event.amount != null &&
            event.sourceAccountRef?.bank == Bank.UNKNOWN && !event.sourceAccountRef.maskedNumber.isNullOrBlank()

    /** The facts alone, before ownership and time: same amount, the top-up's source is the card, the merchant is its bank. */
    fun mayPay(purchase: ParsedEvent, topUp: ParsedEvent): Boolean =
        isPurchase(purchase) && isTopUp(topUp) && purchase.rawSmsId != topUp.rawSmsId && purchase.amount == topUp.amount &&
            purchase.cardRef?.last4?.trim() == topUp.sourceAccountRef?.maskedNumber?.trim() &&
            merchantNamesBank(purchase.merchant, topUp.bank)

    /** "barq" names BANK_BARQ, "STC BANK" names BANK_STC: the bank id without its prefix, inside the merchant's words. */
    private fun merchantNamesBank(merchant: String?, bank: Bank): Boolean {
        val name = bank.id.removePrefix("BANK_").lowercase()
        if (name.isBlank() || bank == Bank.UNKNOWN) return false
        return merchant.orEmpty().lowercase().split(Regex("[^\\p{L}\\p{N}]+")).any { it == name }
    }

    fun compatible(purchase: CardTopUpCandidate, topUp: CardTopUpCandidate): Boolean {
        if (!mayPay(purchase.event, topUp.event)) return false
        if (purchase.ownership != OwnershipStatus.OWNED || topUp.ownership != OwnershipStatus.OWNED) return false
        return Duration.between(purchase.occurredAt, topUp.occurredAt).abs() <= TransactionMatcher.TRANSFER_MATCH_WINDOW
    }

    /** Pairs each purchase with the one top-up it fits when that top-up fits no other purchase. */
    fun findMutuallyUniquePairs(candidates: List<CardTopUpCandidate>): List<CardTopUpPair> {
        val purchases = candidates.filter { isPurchase(it.event) }
        val topUps = candidates.filter { isTopUp(it.event) }
        return purchases.mapNotNull { purchase ->
            val topUp = topUps.filter { compatible(purchase, it) }.singleOrNull() ?: return@mapNotNull null
            CardTopUpPair(purchase, topUp).takeIf { purchases.count { compatible(it, topUp) } == 1 }
        }.sortedBy { it.purchase.event.id }
    }
}
