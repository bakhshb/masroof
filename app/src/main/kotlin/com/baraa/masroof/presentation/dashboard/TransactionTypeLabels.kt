package com.baraa.masroof.presentation.dashboard

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.presentation.common.toUiLabelRes
import com.baraa.masroof.domain.model.FinancialTransactionType

@Composable
fun transactionTypeLabel(type: FinancialTransactionType): String =
    stringResource(type.toUiLabelRes())

/** Purchases and refunds name a merchant; when the SMS gave none, say so instead of repeating the type label. */
@Composable
fun transactionTitle(row: TransactionPreviewUi): String = transactionTitle(row.title, row.type, row.typeLabelResHint)

@Composable
fun transactionTitle(name: String?, type: FinancialTransactionType, shownType: FinancialTransactionType = type): String =
    name?.takeIf { it.isNotBlank() } ?: if (type.expectsMerchant()) stringResource(com.baraa.masroof.R.string.transaction_unknown_merchant)
    else transactionTypeLabel(shownType)

internal fun FinancialTransactionType.expectsMerchant() =
    this == FinancialTransactionType.EXPENSE || this == FinancialTransactionType.REFUND
