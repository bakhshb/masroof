package com.baraa.masroof.parsing.model

import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.Confidence
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.MoneyDirection
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.ParsedEvent
import com.baraa.masroof.domain.model.PurchaseChannel
import java.time.Instant

/**
 * Intermediate parse draft before validation finalizes a [ParsedEvent].
 *
 * Must never carry ownership or [com.baraa.masroof.domain.model.FinancialTransactionType].
 *
 * [details] holds typed parse-time facts not modeled on [ParsedEvent].
 * [amountCandidates] / [selectedAmount] preserve extraction provenance for V-001…V-007.
 *
 * [occurredAt] ([Instant]) is intentionally unused when only a local SMS timestamp
 * is known; use [ParsedEventDetails.occurredAtLocal] instead.
 */
data class ParsedEventDraft(
    val rawSmsId: String,
    val bank: Bank,
    val messageFamily: MessageFamily,
    val direction: MoneyDirection? = null,
    val amount: Money? = null,
    val purchaseChannel: PurchaseChannel? = null,
    val sourceAccountRef: AccountReference? = null,
    val destinationAccountRef: AccountReference? = null,
    val cardRef: CardReference? = null,
    val merchant: String? = null,
    val counterparty: String? = null,
    val occurredAt: Instant? = null,
    val bankNetworkType: BankNetworkType? = null,
    val confidence: Confidence,
    val parseStatus: ParseStatus? = null,
    val details: ParsedEventDetails = ParsedEventDetails(),
    val amountCandidates: List<AmountCandidate> = emptyList(),
    val selectedAmount: AmountCandidate? = null,
) {
    /**
     * Builds a [ParsedEvent] only when a declared [ParseStatus.SUCCESS] draft is
     * complete enough for automatic use (financial families must carry an amount).
     *
     * Callers that emit [ParseResult.Success] must go through
     * [com.baraa.masroof.parsing.finalize.ParseFinalizer] so validation runs first.
     */
    fun toParsedEvent(id: String): ParsedEvent {
        val status = requireNotNull(parseStatus) { "parseStatus required to build ParsedEvent" }

        if (status == ParseStatus.SUCCESS && messageFamily.isFinancialFamily && amount == null) {
            throw IllegalArgumentException(
                "Cannot build SUCCESS ParsedEvent for financial family $messageFamily without amount",
            )
        }

        return ParsedEvent(
            id = id,
            rawSmsId = rawSmsId,
            bank = bank,
            messageFamily = messageFamily,
            direction = direction,
            amount = amount,
            purchaseChannel = purchaseChannel,
            sourceAccountRef = sourceAccountRef,
            destinationAccountRef = destinationAccountRef,
            cardRef = cardRef,
            merchant = merchant,
            counterparty = counterparty,
            occurredAt = occurredAt,
            bankNetworkType = bankNetworkType,
            confidence = confidence,
            parseStatus = status,
        )
    }
}

private val OUTGOING = setOf(MoneyDirection.OUTGOING)
private val INCOMING = setOf(MoneyDirection.INCOMING)

/**
 * Financial families and the directions their parse facts may carry. Direction is
 * relative to the referenced account or card, so a card payment may be reported
 * from either side.
 */
internal val FINANCIAL_FAMILY_DIRECTIONS: Map<MessageFamily, Set<MoneyDirection>> = mapOf(
    MessageFamily.PURCHASE to OUTGOING,
    MessageFamily.TRANSFER_IN to INCOMING,
    MessageFamily.TRANSFER_OUT to OUTGOING,
    MessageFamily.CARD_PAYMENT to setOf(MoneyDirection.OUTGOING, MoneyDirection.INCOMING),
    MessageFamily.BILL_PAYMENT to OUTGOING,
    MessageFamily.FINANCING_INSTALLMENT to OUTGOING,
    MessageFamily.WITHDRAWAL to OUTGOING,
    MessageFamily.REFUND to INCOMING,
    MessageFamily.FEE to OUTGOING,
)

internal val MessageFamily.isFinancialFamily: Boolean
    get() = this in FINANCIAL_FAMILY_DIRECTIONS
