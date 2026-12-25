package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import java.math.BigDecimal

internal data class AccountDailySpendingTrends(
    val aggregate: DailySpendingTrend,
    val byAccount: Map<String, DailySpendingTrend>,
)

/** Confirmed cash-account outflows; internal transfers affect their source account only. */
internal object AccountDailySpendingTrendsBuilder {
    fun build(context: DashboardProjectionContext, involvement: Map<String, Set<String>>): AccountDailySpendingTrends = with(context) {
        val flowContext = AccountFlowClassifier.buildContext(parsedRecords, primaryCurrency, sarEquivalents)
        val aggregateAmounts = linkedMapOf<String, BigDecimal>()
        val allowed = setOf(ChartDataCategory.EXTERNAL_TRANSFERS, ChartDataCategory.CREDIT_SETTLEMENTS,
            ChartDataCategory.CASH_WITHDRAWALS, ChartDataCategory.BILLS, ChartDataCategory.ACCOUNT_PURCHASES,
            ChartDataCategory.FEES, ChartDataCategory.LOAN_REPAYMENTS, ChartDataCategory.UNATTRIBUTED_REFUNDS)
        val aggregateCategories = allowed.associateWith { linkedMapOf<String, BigDecimal>() }
        fun trend(amounts: Map<String, BigDecimal>) = DailySpendingTrendBuilder.buildWithAmounts(
            period, transactions, primaryCurrency, zoneId, today, amounts)
        val perAccount = ownedAccounts.associate { account ->
            val id = FinancialContainerIdFactory.accountId(account.bank, account.maskedNumber)
            val scope = CurrentAccountTransactionScope(setOf(id), AccountFlowScopeMode.SingleAccount, debitCardScope)
            val amounts = linkedMapOf<String, BigDecimal>()
            val categories = (allowed + ChartDataCategory.INTERNAL_TRANSFERS).associateWith { linkedMapOf<String, BigDecimal>() }
            transactions.distinctBy { it.id }.forEach { transaction ->
                if (transaction.sourceContainerId != id && transaction.destinationContainerId != id &&
                    id !in involvement[transaction.id].orEmpty()) return@forEach
                val amount = TransactionAmountResolver.effectiveAmount(transaction, primaryCurrency, sarEquivalents)?.amount
                    ?: return@forEach
                val assignments = AccountFlowClassifier.classifyWithAmount(transaction, scope, flowContext)
                val expense = assignments.filterIsInstance<FlowAssignment.Expense>().firstOrNull()
                val contribution = when {
                    expense != null -> amount
                    assignments.any { it is FlowAssignment.Income && it.category == FlowIncomeCategory.ACCOUNT_REFUND } -> amount.negate()
                    assignments.any { it is FlowAssignment.SelfTransfer && it.leg == SelfTransferLeg.OUT } -> amount
                    else -> return@forEach
                }
                amounts[transaction.id] = contribution
                val category = when (expense?.category) {
                    FlowExpenseCategory.EXTERNAL_TRANSFER_OUT -> ChartDataCategory.EXTERNAL_TRANSFERS
                    FlowExpenseCategory.CREDIT_CARD_PAYMENT -> ChartDataCategory.CREDIT_SETTLEMENTS
                    FlowExpenseCategory.CASH_WITHDRAWAL -> ChartDataCategory.CASH_WITHDRAWALS
                    FlowExpenseCategory.BILL_PAYMENT -> ChartDataCategory.BILLS
                    FlowExpenseCategory.POS_PURCHASE -> ChartDataCategory.ACCOUNT_PURCHASES
                    FlowExpenseCategory.FEE -> ChartDataCategory.FEES
                    FlowExpenseCategory.LOAN_REPAYMENT -> ChartDataCategory.LOAN_REPAYMENTS
                    null -> if (transaction.type == FinancialTransactionType.SELF_TRANSFER)
                        ChartDataCategory.INTERNAL_TRANSFERS else ChartDataCategory.UNATTRIBUTED_REFUNDS
                }
                categories.getValue(category)[transaction.id] = contribution
                if (transaction.type != FinancialTransactionType.SELF_TRANSFER) {
                    aggregateAmounts[transaction.id] = contribution
                    aggregateCategories.getValue(category)[transaction.id] = contribution
                }
            }
            "${account.bank.id}:${account.maskedNumber}" to trend(amounts).copy(categoryTrends = categories.mapValues { trend(it.value) })
        }
        AccountDailySpendingTrends(trend(aggregateAmounts).copy(categoryTrends = aggregateCategories.mapValues { trend(it.value) }), perAccount)
    }
}
