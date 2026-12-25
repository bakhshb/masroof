package com.baraa.masroof.presentation.dashboard

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.R
import com.baraa.masroof.application.dashboard.DebitCardOverview

@Composable
fun DebitCardDetailScreen(
    debit: DebitCardOverview,
    state: DashboardUiState,
    cardNetwork: com.baraa.masroof.domain.model.CardNetwork?,
    onBack: () -> Unit,
    onOpenTransaction: (String) -> Unit,
    onManageCard: (() -> Unit)? = null,
) = CardDetailScaffold(
    state = state,
    cardKey = CardOwnershipKey.of(debit),
    cardLabel = debit.displayLabel(state.ownedCards),
    transactions = DashboardSummaryTransactionFilter.forDebitCard(
        transactions = state.allTransactions,
        bank = debit.bank,
        last4 = debit.last4,
        debitSpendInvolvementByTransactionId = state.transactionDebitSpendInvolvement,
    ),
    chartExplanation = stringResource(R.string.dashboard_mada_trend_basis),
    showChartAverage = false,
    onBack = onBack,
    onOpenTransaction = onOpenTransaction,
    onManageCard = onManageCard,
) {
    DebitCardDetailSummaryCard(
        debit = debit,
        network = cardNetwork,
        modifier = Modifier.fillMaxWidth(),
        trend = state.spendingTrends?.byCard?.get(CardOwnershipKey.of(debit)),
        ownedCards = state.ownedCards,
    )
}
