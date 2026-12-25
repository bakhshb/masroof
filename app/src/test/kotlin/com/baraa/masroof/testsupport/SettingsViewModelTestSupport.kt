package com.baraa.masroof.testsupport

import com.baraa.masroof.application.review.EffectiveParsedEventProvider
import com.baraa.masroof.application.settings.SettingsRegistryWorkflow
import com.baraa.masroof.application.transaction.TransactionReclassificationService
import com.baraa.masroof.application.transaction.TransactionReconciliationService
import com.baraa.masroof.application.transaction.TransactionRestoreService
import com.baraa.masroof.domain.ownership.OwnershipConfirmationService
import com.baraa.masroof.domain.ownership.OwnershipResolver
import com.baraa.masroof.domain.repository.AccountRegistryRepository
import com.baraa.masroof.domain.repository.NoOpLoanRegistryRepository
import com.baraa.masroof.domain.repository.CardRegistryRepository
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import com.baraa.masroof.sms.time.InstantClock

internal object SettingsViewModelTestSupport {
    fun settingsRegistryWorkflow(
        cards: CardRegistryRepository = emptyCardRegistry(),
        accounts: AccountRegistryRepository = emptyAccountRegistry(),
        loans: com.baraa.masroof.domain.repository.LoanRegistryRepository = NoOpLoanRegistryRepository,
        transactions: FinancialTransactionRepository = EmptyFinancialTransactionRepository(),
        parsedEvents: ParsedEventRepository = EmptyParsedEventRepository(),
    ): SettingsRegistryWorkflow =
        SettingsRegistryWorkflow(
            cardRegistryRepository = cards,
            accountRegistryRepository = accounts,
            loanRegistryRepository = loans,
            ownershipConfirmationService = OwnershipConfirmationService(
                accountRegistry = accounts,
                cardRegistry = cards,
                loanRegistry = loans,
            ),
            transactions = transactions,
            ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            parsedEvents = parsedEvents,
        )

    fun restoreService(
        reviewRepository: ReviewRepository = emptyReviewRepository(),
        financialTransactionRepository: FinancialTransactionRepository = emptyFinancialTransactionRepository(),
        clock: InstantClock = InstantClock.System,
        reconciledEvents: ParsedEventRepository = emptyParsedEventRepository(),
        reclassificationEvents: ParsedEventRepository = emptyParsedEventRepository(),
        reviewQueueUpdater: com.baraa.masroof.application.review.ReviewQueueUpdater = noOpReviewQueueUpdater(),
    ): TransactionRestoreService {
        val ownershipResolver = OwnershipResolver(
            accountRegistry = emptyAccountRegistry(),
            cardRegistry = emptyCardRegistry(),
            loanRegistry = NoOpLoanRegistryRepository,
        )
        return TransactionRestoreService(
            reviewRepository = reviewRepository,
            userDecisionRepository = NoOpUserDecisionRepository,
            financialTransactionRepository = financialTransactionRepository,
            reconciliation = TransactionReconciliationService(
                rawSmsRepository = object : EmptyRawSmsRepository() {
                    override suspend fun receivedAtByIds(ids: Collection<String>) = ids.associateWith { clock.now() }
                },
                financialTransactionRepository = financialTransactionRepository,
                ownershipResolver = ownershipResolver,
                effectiveParsedEventProvider = noOpEffectiveParsedEventProvider(reconciledEvents),
                ownershipConfirmationService = noOpOwnershipConfirmation(),
                reviewRepository = EmptyReviewRepository(),
                userDecisionRepository = NoOpUserDecisionRepository,
            ),
            reclassification = TransactionReclassificationService(
                financialTransactionRepository = financialTransactionRepository,
                effectiveParsedEventProvider = EffectiveParsedEventProvider(
                    parsedEventRepository = reclassificationEvents,
                    userDecisionRepository = NoOpUserDecisionRepository,
                ),
                ownershipResolver = ownershipResolver,
                appLogService = NoOpAppLog,
                ownershipConfirmationService = noOpOwnershipConfirmation(),
                persistence = noOpReclassificationRepository(financialTransactionRepository),
            ),
            clock = clock,
            reviewQueueUpdater = reviewQueueUpdater,
            appLogService = NoOpAppLog,
            processingRecovery = noOpProcessingRecovery(),
            chooseReviewType = { _, _ -> error("no type is chosen in review here") },
        )
    }

    fun emptyRawSmsRepository(): RawSmsRepository = EmptyRawSmsRepository()


    fun emptyReviewRepository(): ReviewRepository = EmptyReviewRepository()


    internal fun emptyFinancialTransactionRepository(): FinancialTransactionRepository =
        EmptyFinancialTransactionRepository()


    internal fun emptyParsedEventRepository(): ParsedEventRepository = EmptyParsedEventRepository()

    internal fun emptyAccountRegistry(): AccountRegistryRepository = StubAccountRegistryRepository()

    internal fun emptyCardRegistry(): CardRegistryRepository = NoOpCardRegistryRepository()
}
