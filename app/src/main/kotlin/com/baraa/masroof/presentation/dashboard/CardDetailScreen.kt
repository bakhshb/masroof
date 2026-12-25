package com.baraa.masroof.presentation.dashboard

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.baraa.masroof.R
import com.baraa.masroof.application.dashboard.CreditCardDashboardRow
import com.baraa.masroof.presentation.common.MasroofOutlinedButton
import com.baraa.masroof.presentation.common.MasroofText
import com.baraa.masroof.ui.theme.MasroofHeroRole

@Composable
fun CardDetailScreen(
    row: CreditCardDashboardRow,
    state: DashboardUiState,
    onBack: () -> Unit,
    onOpenTransaction: (String) -> Unit,
    onManageCard: (() -> Unit)? = null,
) = CardDetailScaffold(
    state = state,
    cardKey = CardOwnershipKey.of(row),
    cardLabel = row.displayLabel(state.ownedCards),
    transactions = DashboardSummaryTransactionFilter.forCard(
        transactions = state.allTransactions,
        bank = row.bank,
        last4 = row.last4,
        cardInvolvementByTransactionId = state.transactionCardInvolvement,
    ),
    chartExplanation = stringResource(R.string.card_expense_basis),
    showChartAverage = true,
    onBack = onBack,
    onOpenTransaction = onOpenTransaction,
    onManageCard = onManageCard,
) {
    CreditCardDetailSummaryCard(
        row = row,
        facility = state.followedCreditFacilities()?.facilities
            ?.firstOrNull { it.allCards.any { card -> card.bank == row.bank && card.last4 == row.last4 } },
        cardNetwork = state.ownedCards.find { it.bank == row.bank && it.last4 == row.last4 }?.cardNetwork,
        ownedCards = state.ownedCards,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** One card's page, credit or mada: its [summary], the settings button, its chart and its movements. */
@Composable
internal fun CardDetailScaffold(
    state: DashboardUiState,
    cardKey: String,
    cardLabel: String,
    transactions: List<TransactionPreviewUi>,
    chartExplanation: String,
    showChartAverage: Boolean,
    onBack: () -> Unit,
    onOpenTransaction: (String) -> Unit,
    /** Opens this bank's card settings (network, type, account, role). */
    onManageCard: (() -> Unit)?,
    summary: @Composable () -> Unit,
) {
    DashboardSummaryScaffold(
        title = stringResource(R.string.reference_card_detail_title),
        state = state,
        onBack = onBack,
        showPeriod = false,
    ) {
        summary()
        onManageCard?.let { manage ->
            MasroofOutlinedButton(manage, Modifier.fillMaxWidth()) { MasroofText(stringResource(R.string.settings_card_setup)) }
        }
        val trend = state.spendingTrends?.byCard?.get(cardKey)
        trend?.let { CardReferenceAverage(it) }
        SpendingTrendSection(trend, stringResource(R.string.card_daily), role = MasroofHeroRole.Card,
            explanation = chartExplanation, showAverage = showChartAverage, chartKey = "card:$cardKey", scopeLabel = cardLabel)
        DashboardSummaryTransactionsSection(
            transactions = transactions,
            onOpenTransaction = onOpenTransaction,
            ownedCards = state.ownedCards,
            title = stringResource(R.string.reference_card_movements),
        )
    }
}
