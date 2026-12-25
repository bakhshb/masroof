package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.model.CardNetwork
import com.baraa.masroof.domain.model.CardRegistryEntry
import com.baraa.masroof.domain.model.CardType
import com.baraa.masroof.parsing.model.isCreditCardSms
import com.baraa.masroof.parsing.model.isDebitCardSms
import com.baraa.masroof.parsing.repository.ParsedEventRecord

/**
 * Recognizes owned Mada/debit registry cards for dashboard hierarchy and spending.
 *
 * Explicit [CardType.DEBIT] is authoritative. Untyped cards with Mada network, a linked
 * account, or Mada SMS history are treated as debit so they appear under accounts summary
 * instead of being dropped or misclassified as credit.
 *
 * [isCreditRegistryEntry] is the rest, where an untyped card is shown; money needs [hasCreditEvidence].
 */
object CardRegistryDebitClassifier {
    fun isDebitRegistryEntry(
        entry: CardRegistryEntry,
        parsedRecords: List<ParsedEventRecord> = emptyList(),
    ): Boolean {
        when (entry.cardType) {
            CardType.DEBIT -> return true
            CardType.CREDIT -> return false
            null -> Unit
        }
        if (entry.cardNetwork == CardNetwork.MADA) return true
        if (entry.linkedAccount != null) return true
        return inferDebitFromSms(entry, parsedRecords)
    }

    fun isCreditRegistryEntry(
        entry: CardRegistryEntry,
        parsedRecords: List<ParsedEventRecord> = emptyList(),
    ): Boolean = !isDebitRegistryEntry(entry, parsedRecords)

    /**
     * Credit by proof: registered as credit, or named by a credit-card message. Only then does a charge leave
     * the account its message names and count as credit spending; an unproven card stays where the message puts it.
     */
    fun hasCreditEvidence(
        entry: CardRegistryEntry,
        parsedRecords: List<ParsedEventRecord>,
    ): Boolean = isCreditRegistryEntry(entry, parsedRecords) &&
        (entry.cardType == CardType.CREDIT || parsedRecords.any {
            it.details.isCreditCardSms() && it.event.bank == entry.bank && it.event.cardRef?.last4 == entry.last4
        })

    private fun inferDebitFromSms(
        entry: CardRegistryEntry,
        parsedRecords: List<ParsedEventRecord>,
    ): Boolean {
        for (record in parsedRecords) {
            val event = record.event
            if (event.bank != entry.bank) continue
            if (event.cardRef?.last4 != entry.last4) continue
            if (record.details.isCreditCardSms()) continue
            if (record.details.isDebitCardSms()) return true
        }
        return false
    }
}
