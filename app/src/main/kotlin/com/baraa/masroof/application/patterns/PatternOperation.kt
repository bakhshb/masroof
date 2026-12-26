package com.baraa.masroof.application.patterns

import com.baraa.masroof.engine.bank.patterns.TextSpan

/** The movement a pattern is approved for and the fields it may read: an explicit user choice, not posting authority or ownership. */
enum class PatternOperation(val fields: List<String>) {
    PURCHASE(listOf("amount", "merchant", "card", "occurred_at", "available_balance")),
    TRANSFER_IN(listOf("amount", "counterparty", "account_reference", "funding_reference", "source_account", "destination_account", "counterparty_bank", "occurred_at", "reference")),
    TRANSFER_OUT(listOf("amount", "counterparty", "account_reference", "source_account", "destination_account", "counterparty_bank", "occurred_at", "reference")),
    BILL_PAYMENT(listOf("amount", "biller", "source_account", "occurred_at", "reference")),
    CARD_PAYMENT(listOf("amount", "card", "source_account", "occurred_at")),
    REFUND(listOf("amount", "merchant", "card", "occurred_at")),
    WITHDRAWAL(listOf("amount", "source_account", "card", "occurred_at")),
    FEE(listOf("amount", "source_account", "occurred_at", "reference")),
    FINANCING_INSTALLMENT(listOf("amount", "source_account", "counterparty", "occurred_at", "reference")),
}

data class PatternText(val text: String, val start: Int, val end: Int)
data class PatternMatch(val patternId: String, val revision: Int, val operation: String, val fields: Map<String, PatternText>)

internal fun Map<String, TextSpan>.displayFields() = mapValues { (_, span) -> PatternText(span.raw, span.start, span.end) }
