package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardNetwork
import com.baraa.masroof.domain.model.CardRegistryEntry
import com.baraa.masroof.domain.model.CardType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.parsing.model.CardSmsChannel
import com.baraa.masroof.testsupport.parsedRecord
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CardRegistryDebitClassifierTest {
    @Test
    fun explicitDebit_isDebit() {
        val entry = card(cardType = CardType.DEBIT)
        assertTrue(CardRegistryDebitClassifier.isDebitRegistryEntry(entry))
        assertFalse(
            CardRegistryDebitClassifier.isCreditRegistryEntry(entry),
        )
    }

    @Test
    fun explicitCredit_isNotDebit() {
        val entry = card(cardType = CardType.CREDIT)
        assertFalse(CardRegistryDebitClassifier.isDebitRegistryEntry(entry))
        assertTrue(CardRegistryDebitClassifier.isCreditRegistryEntry(entry))
    }

    @Test
    fun untypedMadaNetwork_isDebit() {
        val entry = card(cardNetwork = CardNetwork.MADA)
        assertTrue(CardRegistryDebitClassifier.isDebitRegistryEntry(entry))
        assertFalse(CardRegistryDebitClassifier.isCreditRegistryEntry(entry))
    }

    @Test
    fun untypedWithLinkedAccount_isDebit() {
        val entry = card(
            linkedAccountBankId = Bank.BANK_ALJAZIRA.id,
            linkedAccountMaskedNumber = "3401",
        )
        assertTrue(CardRegistryDebitClassifier.isDebitRegistryEntry(entry))
    }

    @Test
    fun untypedWithMadaSms_isDebit() {
        val entry = card(last4 = "8405")
        val body = """
            شراء عبر نقاط البيع (Google Pay)
            بطاقة مدى: 8405
            بمبلغ: 134.00 SAR
        """.trimIndent()
        val parsed = parsedRecord(cardLast4 = "8405", body = body, cardSmsChannel = CardSmsChannel.DEBIT, id = "evt-8405", rawSmsId = "sms-8405")

        assertTrue(
            CardRegistryDebitClassifier.isDebitRegistryEntry(
                entry,
                parsedRecords = listOf(parsed),
            ),
        )
        assertFalse(
            CardRegistryDebitClassifier.isCreditRegistryEntry(
                entry,
                parsedRecords = listOf(parsed),
            ),
        )
    }

    @Test
    fun untypedWithoutSignals_isCredit() {
        val entry = card()
        assertFalse(CardRegistryDebitClassifier.isDebitRegistryEntry(entry))
        assertTrue(CardRegistryDebitClassifier.isCreditRegistryEntry(entry))
    }

    @Test
    fun untypedWithCreditSmsAtRamadanMerchant_isCredit_notDebit() {
        val entry = card(last4 = "7384")
        val body = """
            شراء عبر نقاط البيع (Google Pay)
            بطاقة ائتمانية: 7384
            لدى: Ramadan Gifts
            بمبلغ: 75.00 SAR
            الرصيد المتاح: 13827.64 SAR
            إجمالي المبلغ المستحق:3648.29 SAR
        """.trimIndent()
        val parsed = parsedRecord(cardLast4 = "7384", body = body, cardSmsChannel = CardSmsChannel.CREDIT, id = "evt-7384", rawSmsId = "sms-7384")

        assertFalse(
            CardRegistryDebitClassifier.isDebitRegistryEntry(
                entry,
                parsedRecords = listOf(parsed),
            ),
        )
        assertTrue(
            CardRegistryDebitClassifier.isCreditRegistryEntry(
                entry,
                parsedRecords = listOf(parsed),
            ),
        )
    }

    private fun card(
        last4: String = "5555",
        cardType: CardType? = null,
        cardNetwork: CardNetwork? = null,
        linkedAccountBankId: String? = null,
        linkedAccountMaskedNumber: String? = null,
    ): CardRegistryEntry =
        CardRegistryEntry.forTest(
            bank = Bank.BANK_ALJAZIRA,
            last4 = last4,
            ownership = OwnershipStatus.OWNED,
            cardType = cardType,
            cardNetwork = cardNetwork,
            linkedAccountBankId = linkedAccountBankId,
            linkedAccountMaskedNumber = linkedAccountMaskedNumber,
            firstSeenRawSmsId = "sms",
            lastSeenRawSmsId = "sms",
        )
}
