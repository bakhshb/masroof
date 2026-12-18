package com.baraa.masroof.integration.bank

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.interpretation.ModelRefreshWorkflow
import com.baraa.masroof.application.maintenance.StartupMaintenanceOutcome
import com.baraa.masroof.application.patterns.PatternOperation
import com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec
import com.baraa.masroof.domain.model.CardConfiguration
import com.baraa.masroof.domain.model.CardNetwork
import com.baraa.masroof.domain.model.CardRole
import com.baraa.masroof.domain.model.CardType
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.engine.bank.ExtractionField
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.runOffMainThread
import com.baraa.masroof.testsupport.uniqueStorageContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * The owner's «تحويل رصيد فيزا» top-up of 18 Dec 2026 reached an install whose AlJazira purchase rule did not know
 * that wording, so it waited in review with Barq's «Money Added» posted alone. After the update the next start
 * upgrades the built-in rule and the refresh after start re-reads the undecided message: the two become one transfer between his accounts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AlJaziraVisaTopUpUpgradeJourneyTest {
    private val title = "تحويل رصيد فيزا"
    private val visaBalanceTransfer = "تحويل رصيد فيزا\nبطاقة إئتمانية: 4821\nمن: barq\nبمبلغ: 250.00 SAR \nفي: 11:15 18-12-2026"
    private val moneyAdded = "Money Added to your Barq wallet\namount: 250.0 SAR\nvia: Card\ncard number: **4821, visa\n2026-12-18 11:15"
    private val arabicTopUp = "إضافة اموال لمحفظة برق\nالمبلغ: 300.0 SAR\nالبطاقة: **4821\nفي: 2026-11-26 18:18"

    @Before fun workManager() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext<Context>(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    }

    @Test fun anUpdateReadsTheWaitingVisaBalanceTransferAndPairsItWithBarq() {
        val context = uniqueStorageContext("visa-top-up-upgrade")
        try {
            open(context) { c ->
                c.dashboard.settingsRegistryWorkflow.addCard("BANK_ALJAZIRA", "4821", null,
                    CardConfiguration(CardNetwork.VISA, CardType.CREDIT, CardRole.PRIMARY))
                val w = c.patterns.messagePatternsWorkflow
                val account = w.confirmPatternAccount("BANK_BARQ", "5555")
                w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_BARQ", "barq.transfer-in", PatternOperation.TRANSFER_IN,
                    account.id, arabicTopUp, null, emptySet()))
                // The AlJazira purchase rule as the previous version shipped it, without the «تحويل رصيد فيزا» wording.
                val store = c.storage.messagePatternStore
                val stored = store.load()
                store.restoreRaw(MessagePatternConfigurationCodec.encode(stored.copy(banks = stored.banks.map { bank ->
                    if (bank.bankId != "BANK_ALJAZIRA") bank else bank.copy(patterns = bank.patterns.map { p ->
                        val profile = p.roleProfile
                        if (p.id != "bank.purchase" || profile == null) p else p.copy(roleProfile = profile.copy(rules = profile.rules.map { r ->
                            r.copy(phrases = r.phrases - title, observations = r.observations - "transfer.title",
                                labels = r.labels.mapValues { (field, labels) -> if (field == ExtractionField.MERCHANT) labels - "من" else labels })
                        }))
                    })
                })))
                ingest(c, "aj-visa", "Jazira Bank", visaBalanceTransfer, "2026-12-18T08:15:10Z")
                ingest(c, "barq-250", "barq app", moneyAdded, "2026-12-18T08:15:20Z")

                val waiting = c.storage.parsedEventRepository.findByRawSmsId("aj-visa")!!.event
                assertEquals(MessageFamily.UNKNOWN, waiting.messageFamily)
                assertNull(c.storage.financialTransactionRepository.findByRawSmsId("aj-visa"))
                assertNotNull(c.storage.reviewRepository.findByRawSmsId("aj-visa"))
                assertEquals(FinancialTransactionType.EXTERNAL_TRANSFER_IN,
                    c.storage.financialTransactionRepository.findByRawSmsId("barq-250")!!.type)
            }
            open(context) { c ->
                c.maintenance.runStartupMaintenance()
                assertEquals(StartupMaintenanceOutcome.READY, c.maintenance.awaitStartupMaintenance())
                c.maintenance.awaitPostStartupBackgroundWorkForTesting()
                // What the learning loop and ModelRefreshWorker do after start: the upgraded rules make the waiting
                // message stale, so it is scheduled and read again (it was never posted or decided).
                val service = requireNotNull(c.learning.interpretationService)
                service.synchronizeFeedback()
                assertTrue(service.needsRefresh(c.storage.parsedEventRepository.findByRawSmsId("aj-visa")!!))
                ModelRefreshWorkflow(c.storage.reviewRepository, c.storage.parsedEventRepository, c.storage.rawSmsRepository,
                    c.storage.processingRetryRepository, c.sms.processStoredSmsUseCase, service::mayRefresh,
                    service.refreshFilter(readHistory = false), { c.storage.withDatabaseTransaction(it) },
                    { c.sms.historicalDerivedRecovery.recoverPending() }, c.storage.clock, extra = { service.revokedMemories() }).refresh()

                val event = c.storage.parsedEventRepository.findByRawSmsId("aj-visa")!!.event
                assertEquals(ParseStatus.SUCCESS, event.parseStatus)
                assertEquals(MessageFamily.PURCHASE, event.messageFamily)
                val row = c.storage.financialTransactionRepository.findByRawSmsId("aj-visa")!!
                assertEquals(row, c.storage.financialTransactionRepository.findByRawSmsId("barq-250"))
                assertEquals(FinancialTransactionType.SELF_TRANSFER, row.type)
                assertEquals("card:BANK_ALJAZIRA:4821", row.sourceContainerId)
                assertEquals("account:BANK_BARQ:5555", row.destinationContainerId)
            }
        } finally {
            context.getDatabasePath("masroof.db").parentFile?.deleteRecursively()
        }
    }

    private suspend fun ingest(c: AppContainer, id: String, sender: String, body: String, at: String) {
        c.sms.processRawSmsUseCase.ingest(RawSms(id, sender, body, Instant.parse(at), id, SmsBodyHasher.sha256Hex(body)))
    }

    private fun open(context: Context, block: suspend (AppContainer) -> Unit) {
        val container = AppContainer(context)
        try {
            runOffMainThread { block(container) }
        } finally {
            container.close()
            container.storage.database.close()
        }
    }
}
