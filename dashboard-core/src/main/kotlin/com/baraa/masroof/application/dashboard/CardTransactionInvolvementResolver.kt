package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.ids.FinancialContainerIdParser
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.parsing.repository.ParsedEventRecord

/**
 * Maps each transaction to card keys (`bankId:last4`) from linked parsed events and card containers.
 * The bank stays in the key, so the same last4 at two banks never shares a card.
 */
object CardTransactionInvolvementResolver {
    fun buildIndex(
        transactions: List<FinancialTransaction>,
        parsedRecords: List<ParsedEventRecord>,
    ): Map<String, Set<String>> {
        if (transactions.isEmpty()) return emptyMap()
        val parsedById = parsedRecords.associateBy { it.event.id }
        return transactions.associate { it.id to cardKeys(it, parsedById) }
    }

    /** Every card one transaction involves: named by its messages, or stored on either side of the row. */
    fun cardKeys(tx: FinancialTransaction, parsedById: Map<String, ParsedEventRecord>): Set<String> {
        val linked = tx.linkedParsedEventIds.mapNotNull { parsedById[it]?.event?.cardRef?.toCardKey() }
        val stored = listOf(tx.sourceContainerId, tx.destinationContainerId).mapNotNull { container ->
            val last4 = FinancialContainerIdParser.cardLast4(container) ?: return@mapNotNull null
            FinancialContainerIdParser.cardBankId(container)?.let { cardKey(it, last4) }
        }
        return (linked + stored).toSet()
    }

    fun resolvePrimaryCardKey(
        transaction: FinancialTransaction,
        index: Map<String, Set<String>>,
    ): String? = index[transaction.id]?.minOrNull()

    fun matchesCard(
        transactionId: String,
        bankId: String,
        last4: String,
        index: Map<String, Set<String>>,
    ): Boolean = cardKey(bankId, last4) in index[transactionId].orEmpty()

    private fun CardReference.toCardKey(): String? {
        val digits = last4 ?: return null
        return cardKey(bank.id, digits)
    }

    fun cardKey(bankId: String, last4: String): String = "$bankId:$last4"
}
