package com.baraa.masroof.application.dashboard

import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.ids.FinancialContainerIdFactory
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.ids.FinancialContainerIdParser
import com.baraa.masroof.parsing.model.isCreditCardSms
import com.baraa.masroof.parsing.model.isDebitCardSms
import com.baraa.masroof.parsing.repository.ParsedEventRecord

enum class SelfTransferLeg {
    IN,
    OUT,
}

sealed interface FlowAssignment {
    data class Expense(val category: FlowExpenseCategory) : FlowAssignment

    data class Income(val category: FlowIncomeCategory) : FlowAssignment

    data class SelfTransfer(val leg: SelfTransferLeg) : FlowAssignment
}

data class AccountFlowClassificationContext(
    val parsedRecordsById: Map<String, ParsedEventRecord>,
    val primaryCurrency: Currency,
    val sarEquivalents: Map<String, Money>,
)

object AccountFlowClassifier {
    fun classify(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): List<FlowAssignment> {
        if (
            TransactionAmountResolver.effectiveAmount(
                tx = tx,
                primaryCurrency = context.primaryCurrency,
                sarEquivalents = context.sarEquivalents,
            ) == null
        ) {
            return emptyList()
        }

        return classifyWithAmount(tx, scope, context)
    }

    internal fun classifyWithAmount(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): List<FlowAssignment> {
        val assignments = assignmentsByType(tx, scope, context)
        return if (isCreditCardCharge(tx, scope, context, assignments)) emptyList() else assignments
    }

    private val SETTLEMENTS = setOf(
        FlowAssignment.Expense(FlowExpenseCategory.CREDIT_CARD_PAYMENT),
        FlowAssignment.Expense(FlowExpenseCategory.LOAN_REPAYMENT),
    )

    private val CARD_CHARGE_TYPES = setOf(
        FinancialTransactionType.EXPENSE,
        FinancialTransactionType.FEE,
        FinancialTransactionType.BILL_PAYMENT,
        FinancialTransactionType.CASH_WITHDRAWAL,
        FinancialTransactionType.REFUND,
    )

    /**
     * A credit-card charge or refund changes the card's debt, not the account's cash, also when its
     * message names an account: the account pays once, at the settlement. The message says which kind of
     * card it is; the registry answers only when no message does. The statement comparison asks the same.
     */
    fun isCreditCardCharge(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): Boolean = isCreditCardCharge(tx, scope, context, assignmentsByType(tx, scope, context))

    private fun isCreditCardCharge(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
        assignments: List<FlowAssignment>,
    ): Boolean {
        if (tx.type !in CARD_CHARGE_TYPES || assignments.any { it in SETTLEMENTS }) return false
        val records = linkedRecords(tx, context)
        if (records.any { it.details.isCreditCardSms() }) return true
        if (records.any { it.details.isDebitCardSms() }) return false
        return CardTransactionInvolvementResolver.cardKeys(tx, context.parsedRecordsById)
            .any { it in scope.cards.ownedCreditCardKeys }
    }

    private fun assignmentsByType(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): List<FlowAssignment> {
        val parsedRecordsById = context.parsedRecordsById
        fun income(category: FlowIncomeCategory): List<FlowAssignment> = when {
            !scope.involvesOwnedDestination(tx, parsedRecordsById) -> emptyList()
            SalaryIncomeHeuristics.isSalaryIncome(tx, parsedRecordsById) -> listOf(FlowAssignment.Income(FlowIncomeCategory.SALARY))
            else -> listOf(FlowAssignment.Income(category))
        }
        fun expense(category: FlowExpenseCategory): List<FlowAssignment> =
            if (scope.involvesOwnedSource(tx, parsedRecordsById)) listOf(FlowAssignment.Expense(category)) else emptyList()

        return when (tx.type) {
            FinancialTransactionType.INCOME -> income(FlowIncomeCategory.OTHER_INCOME)
            FinancialTransactionType.EXTERNAL_TRANSFER_IN -> income(FlowIncomeCategory.EXTERNAL_TRANSFER_IN)
            FinancialTransactionType.CREDIT_CARD_PAYMENT -> expense(FlowExpenseCategory.CREDIT_CARD_PAYMENT)
            FinancialTransactionType.EXTERNAL_TRANSFER_OUT -> expense(FlowExpenseCategory.EXTERNAL_TRANSFER_OUT)
            FinancialTransactionType.CASH_WITHDRAWAL -> expense(FlowExpenseCategory.CASH_WITHDRAWAL)
            FinancialTransactionType.BILL_PAYMENT -> expense(FlowExpenseCategory.BILL_PAYMENT)
            FinancialTransactionType.LOAN_REPAYMENT -> expense(FlowExpenseCategory.LOAN_REPAYMENT)

            FinancialTransactionType.EXPENSE -> when {
                scope.isCreditCardSourcedExpenseWithoutOwnedAccount(tx, parsedRecordsById) -> emptyList()
                scope.isCreditCardPayment(tx, parsedRecordsById) -> expense(FlowExpenseCategory.CREDIT_CARD_PAYMENT)
                scope.isCashWithdrawal(tx, parsedRecordsById) -> expense(FlowExpenseCategory.CASH_WITHDRAWAL)
                scope.isBillPayment(tx, parsedRecordsById) -> expense(FlowExpenseCategory.BILL_PAYMENT)
                else -> expense(FlowExpenseCategory.POS_PURCHASE)
            }

            FinancialTransactionType.FEE -> when {
                scope.isCreditCardSourcedExpenseWithoutOwnedAccount(tx, parsedRecordsById) -> emptyList()
                scope.isFinancingInstallment(tx, parsedRecordsById) -> expense(FlowExpenseCategory.LOAN_REPAYMENT)
                scope.isBillPayment(tx, parsedRecordsById) -> expense(FlowExpenseCategory.BILL_PAYMENT)
                scope.isCashWithdrawal(tx, parsedRecordsById) -> expense(FlowExpenseCategory.CASH_WITHDRAWAL)
                else -> expense(FlowExpenseCategory.FEE)
            }

            FinancialTransactionType.SELF_TRANSFER -> buildList {
                if (scope.involvesOwnedDestination(tx, parsedRecordsById)) {
                    add(FlowAssignment.SelfTransfer(SelfTransferLeg.IN))
                }
                if (scope.involvesOwnedSource(tx, parsedRecordsById)) {
                    add(FlowAssignment.SelfTransfer(SelfTransferLeg.OUT))
                }
            }

            FinancialTransactionType.REFUND -> classifyRefund(tx, scope, context)

            FinancialTransactionType.ADJUSTMENT,
            FinancialTransactionType.UNKNOWN,
            -> emptyList()
        }
    }

    /**
     * A refund credited to a verified current account is cash inflow.
     * It is not salary and not ordinary income.
     * A refund with no verified account destination stays unattributed.
     */
    private fun classifyRefund(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): List<FlowAssignment> {
        val accountId = verifiedCurrentAccountCredit(tx, scope, context) ?: return emptyList()
        if (!creditsScopedAccount(scope, accountId)) return emptyList()
        return listOf(FlowAssignment.Income(FlowIncomeCategory.ACCOUNT_REFUND))
    }

    private fun verifiedCurrentAccountCredit(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): String? {
        directAccountDestination(tx, context)?.let { return it }
        return linkedDebitAccount(tx, scope, context)
    }

    private fun directAccountDestination(
        tx: FinancialTransaction,
        context: AccountFlowClassificationContext,
    ): String? {
        tx.destinationContainerId?.takeIf { isAccountContainer(it) }?.let { return it }
        return linkedRecords(tx, context).firstNotNullOfOrNull { record ->
            record.event.destinationAccountRef?.let(FinancialContainerIdFactory::accountId)
        }
    }

    /**
     * A debit-card refund with a registry link credits that current account.
     * An unlinked card destination does not.
     */
    private fun linkedDebitAccount(
        tx: FinancialTransaction,
        scope: CurrentAccountTransactionScope,
        context: AccountFlowClassificationContext,
    ): String? {
        val cardId = tx.destinationContainerId?.takeIf { isCardContainer(it) } ?: return null
        val debitCard = cardId in scope.cards.ownedDebitCardContainerIds ||
            linkedRecords(tx, context).any { it.details.isDebitCardSms() }
        if (!debitCard) return null
        return scope.cards.debitCardLinkedAccountIds[cardId]
    }

    private fun creditsScopedAccount(
        scope: CurrentAccountTransactionScope,
        accountId: String,
    ): Boolean {
        val bankId = FinancialContainerIdParser.accountBankId(accountId) ?: return false
        val masked = FinancialContainerIdParser.accountMaskedNumber(accountId) ?: return false
        if (scope.ownedContainerIds.isEmpty()) return true
        return scope.ownedContainerIds.any { ownedId ->
            FinancialContainerIdParser.accountBankId(ownedId)?.equals(bankId, ignoreCase = true) == true &&
                FinancialContainerIdParser.accountMaskedNumber(ownedId) == masked
        }
    }


    private fun isAccountContainer(containerId: String): Boolean = FinancialContainerIdParser.isAccountContainer(containerId)

    private fun isCardContainer(containerId: String): Boolean = FinancialContainerIdParser.isCardContainer(containerId)

    fun buildContext(
        parsedRecords: List<ParsedEventRecord>,
        primaryCurrency: Currency,
        sarEquivalents: Map<String, Money>,
    ): AccountFlowClassificationContext =
        AccountFlowClassificationContext(
            parsedRecordsById = parsedRecords.associateBy { it.event.id },
            primaryCurrency = primaryCurrency,
            sarEquivalents = sarEquivalents,
        )
}
