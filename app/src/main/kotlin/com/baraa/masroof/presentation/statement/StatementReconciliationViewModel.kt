package com.baraa.masroof.presentation.statement

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import com.baraa.masroof.application.statement.LedgerLineComparison
import com.baraa.masroof.application.statement.StatementCurrencyTotal
import com.baraa.masroof.application.statement.StatementImportResult
import com.baraa.masroof.application.statement.StatementLineComparison
import com.baraa.masroof.application.statement.StatementReconciliationWorkflow
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.statement.StatementComparisonStatus
import com.baraa.masroof.domain.statement.StatementDirection
import com.baraa.masroof.domain.statement.StatementRejection
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class StatementReconciliationUiState(
    val busy: Boolean = false,
    val rejection: StatementRejection? = null,
    val rejectionLine: Int? = null,
    val unreadable: Boolean = false,
    val hasReport: Boolean = false,
    val matchedCount: Int = 0,
    val statementOnlyCount: Int = 0,
    val ledgerOnlyCount: Int = 0,
    val ambiguousCount: Int = 0,
    val unsupportedCount: Int = 0,
    val matchedFleetPaymentCount: Int = 0,
    val matchedSelfTransferCount: Int = 0,
    val balanceUnsupported: Boolean = false,
    val coverageStart: String = "",
    val coverageEnd: String = "",
    val totals: List<StatementCurrencyTotal> = emptyList(),
    val matchedLines: List<StatementLineUi> = emptyList(),
    val statementOnlyLines: List<StatementLineUi> = emptyList(),
    val ledgerOnlyLines: List<StatementLineUi> = emptyList(),
    val ambiguousLines: List<StatementLineUi> = emptyList(),
    val unsupportedLines: List<StatementLineUi> = emptyList(),
)

data class StatementLineUi(
    /** Statement description, or the ledger movement's merchant; null when the message named none. */
    val title: String?,
    /** Set for a ledger movement, whose type stands in for a missing title. */
    val ledgerType: FinancialTransactionType?,
    val amount: Money,
    val bank: Bank,
    val accountMasked: String,
    val date: String,
    val direction: StatementDirection,
)

fun statementReconciliationUiState(result: StatementImportResult): StatementReconciliationUiState =
    when (result) {
        is StatementImportResult.Rejected ->
            StatementReconciliationUiState(
                rejection = result.reason,
                rejectionLine = result.line,
                unreadable = result.reason == StatementRejection.UNREADABLE,
            )

        is StatementImportResult.Compared -> {
            val report = result.report
            StatementReconciliationUiState(
                hasReport = true,
                matchedCount = report.counts.matched,
                statementOnlyCount = report.counts.statementOnly,
                ledgerOnlyCount = report.counts.ledgerOnly,
                ambiguousCount = report.counts.ambiguous,
                unsupportedCount = report.counts.unsupported,
                matchedFleetPaymentCount = report.matchedFleetPaymentCount,
                matchedSelfTransferCount = report.matchedSelfTransferCount,
                balanceUnsupported = report.balanceCheck == StatementComparisonStatus.UNSUPPORTED,
                coverageStart = report.coverage.periodStart.toString(),
                coverageEnd = report.coverage.periodEnd.toString(),
                totals = report.totals,
                matchedLines = report.statementLines
                    .filter { it.status == StatementComparisonStatus.MATCHED }
                    .map { it.toUi() },
                statementOnlyLines = report.statementLines
                    .filter { it.status == StatementComparisonStatus.STATEMENT_ONLY }
                    .map { it.toUi() },
                ledgerOnlyLines = report.ledgerLines
                    .filter { it.status == StatementComparisonStatus.LEDGER_ONLY }
                    .map { it.toUi() },
                ambiguousLines = report.statementLines
                    .filter { it.status == StatementComparisonStatus.AMBIGUOUS }
                    .map { it.toUi() } +
                    report.ledgerLines
                        .filter { it.status == StatementComparisonStatus.AMBIGUOUS }
                        .map { it.toUi() },
                unsupportedLines = report.ledgerLines
                    .filter { it.status == StatementComparisonStatus.UNSUPPORTED }
                    .map { it.toUi() },
            )
        }
    }

class StatementReconciliationViewModel(
    private val workflow: StatementReconciliationWorkflow,
) : ViewModel() {
    private val _uiState = MutableStateFlow(StatementReconciliationUiState())
    val uiState: StateFlow<StatementReconciliationUiState> = _uiState.asStateFlow()
    private var comparison: kotlinx.coroutines.Job? = null
    private var selectedBankId: String? = null

    fun selectBank(bankId: String?) {
        if (selectedBankId == bankId) return
        selectedBankId = bankId
        comparison?.cancel()
        _uiState.value = StatementReconciliationUiState()
    }

    fun compare(stream: InputStream, bankId: String? = null) {
        selectBank(bankId)
        comparison?.cancel()
        comparison = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(busy = true, rejection = null, unreadable = false)
            val result = try {
                withContext(Dispatchers.IO) {
                    stream.use { workflow.compare(it, bankId) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ignored: Exception) {
                StatementImportResult.Rejected(StatementRejection.UNREADABLE)
            }
            _uiState.value = statementReconciliationUiState(result)
        }
    }

    fun onUnreadable() {
        _uiState.value = StatementReconciliationUiState(unreadable = true)
    }
}

fun statementReconciliationViewModelFactory(
    workflow: StatementReconciliationWorkflow,
): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        StatementReconciliationViewModel(workflow)
    }
}

private fun StatementLineComparison.toUi(): StatementLineUi =
    StatementLineUi(
        title = entry.description,
        ledgerType = null,
        amount = entry.amount,
        bank = entry.bank,
        accountMasked = entry.accountMasked,
        date = entry.bookedDate.toString(),
        direction = entry.direction,
    )

private fun LedgerLineComparison.toUi(): StatementLineUi =
    StatementLineUi(
        title = name,
        ledgerType = type,
        amount = Money.of(amount, currency),
        bank = bank,
        accountMasked = accountMasked,
        date = civilDate.toString(),
        direction = direction,
    )
