package com.baraa.masroof.testsupport

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.sms.hash.SmsBodyHasher
import java.time.Instant

/** One stored transaction, `tx-pair`, made of the two messages `sms-a` and `sms-b`. */
suspend fun saveSelfTransferPair(rawRepo: RawSmsRepository, ftRepo: FinancialTransactionRepository) {
    listOf("sms-a", "sms-b").forEach { smsId ->
        rawRepo.insertIfAbsent(
            RawSms(
                id = smsId,
                sender = "AlJazira",
                body = "body-$smsId",
                bodyHash = SmsBodyHasher.sha256Hex("body-$smsId"),
                receivedAt = Instant.parse("2026-08-01T10:00:00Z"),
                deviceMessageId = smsId,
            ),
        )
    }
    val tx = FinancialTransaction(
        id = "tx-pair",
        type = FinancialTransactionType.SELF_TRANSFER,
        amount = Money.of("100.00", Currency.SAR),
        occurredAt = Instant.parse("2026-08-01T10:00:00Z"),
        sourceContainerId = null,
        destinationContainerId = null,
        merchant = null,
        counterparty = null,
        categoryId = null,
        linkedParsedEventIds = emptyList(),
    )
    ftRepo.save(tx, listOf("sms-a", "sms-b"))
}
