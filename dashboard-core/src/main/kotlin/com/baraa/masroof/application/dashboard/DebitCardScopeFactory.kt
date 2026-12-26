package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.AccountRegistryEntry
import com.baraa.masroof.domain.model.CardRegistryEntry
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.parsing.repository.ParsedEventRecord

data class DebitCardScopeFacts(
    val ownedDebitCardContainerIds: Set<String> = emptySet(),
    val debitCardLinkedAccountIds: Map<String, String> = emptyMap(),
    /** Card keys of owned cards proven credit: they type a card message that does not name its type. */
    val ownedCreditCardKeys: Set<String> = emptySet(),
    /** Card keys marked not his, except a debit card linked to one of his accounts: that account pays its charges. */
    val externalCardKeys: Set<String> = emptySet(),
)

object DebitCardScopeFactory {
    fun fromRegistry(
        cards: List<CardRegistryEntry>,
        parsedRecords: List<ParsedEventRecord> = emptyList(),
        registryAccounts: List<AccountRegistryEntry> = emptyList(),
    ): DebitCardScopeFacts {
        val owned = cards.filter { it.ownership == OwnershipStatus.OWNED }
        val ownedDebit = owned.filter { CardRegistryDebitClassifier.isDebitRegistryEntry(it, parsedRecords) }
        val ownedCredit = owned.filter { CardRegistryDebitClassifier.hasCreditEvidence(it, parsedRecords) }
        val ownedDebitCardContainerIds = ownedDebit.map { entry ->
            FinancialContainerIdFactory.cardId(entry.bank, entry.last4)
        }.toSet()
        val debitCardLinkedAccountIds = ownedDebit.mapNotNull { entry ->
            val cardId = FinancialContainerIdFactory.cardId(entry.bank, entry.last4)
            val accountId = resolveLinkedAccountId(entry, parsedRecords, registryAccounts)
                ?: return@mapNotNull null
            cardId to accountId
        }.toMap()
        val ownedAccountIds = registryAccounts.filter { it.ownership == OwnershipStatus.OWNED }
            .mapTo(mutableSetOf()) { FinancialContainerIdFactory.accountId(it.bank, it.maskedNumber) }
        val external = cards.filter { it.ownership == OwnershipStatus.EXTERNAL }.filterNot {
            CardRegistryDebitClassifier.isDebitRegistryEntry(it, parsedRecords) &&
                resolveLinkedAccountId(it, parsedRecords, registryAccounts) in ownedAccountIds
        }
        return DebitCardScopeFacts(
            ownedDebitCardContainerIds = ownedDebitCardContainerIds,
            debitCardLinkedAccountIds = debitCardLinkedAccountIds,
            ownedCreditCardKeys = cardKeys(ownedCredit),
            externalCardKeys = cardKeys(external),
        )
    }

    private fun cardKeys(cards: List<CardRegistryEntry>): Set<String> =
        cards.mapTo(mutableSetOf()) { CardTransactionInvolvementResolver.cardKey(it.bank.id, it.last4) }

    private fun resolveLinkedAccountId(
        entry: CardRegistryEntry,
        parsedRecords: List<ParsedEventRecord>,
        registryAccounts: List<AccountRegistryEntry>,
    ): String? {
        entry.linkedAccount?.let(FinancialContainerIdFactory::accountId)?.let { return it }
        val inferredLast4 = DebitLinkedAccountInferrer.inferAccountLast4(
            bank = entry.bank,
            cardLast4 = entry.last4,
            parsedRecords = parsedRecords,
        ) ?: return null
        val account = registryAccounts.find {
            it.bank == entry.bank &&
                (it.maskedNumber == inferredLast4 || it.maskedNumber.endsWith(inferredLast4))
        } ?: return FinancialContainerIdFactory.accountId(entry.bank, inferredLast4)
        return FinancialContainerIdFactory.accountId(account.bank, account.maskedNumber)
    }
}
