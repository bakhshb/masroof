package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.model.FinancialTransaction

/** Who the money went to or came from: the merchant, else the counterparty; null when neither is known. */
fun FinancialTransaction.partyName(): String? =
    listOf(merchant, counterparty).firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
