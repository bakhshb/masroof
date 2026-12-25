package com.baraa.masroof.integration.bank

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.baraa.masroof.testsupport.putPatterns
import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.maintenance.StartupMaintenanceOutcome
import com.baraa.masroof.application.patterns.PatternOperation
import com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.runOffMainThread
import com.baraa.masroof.testsupport.uniqueStorageContext
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigDecimal
import java.time.Instant

/**
 * An install from before the STC layouts below were bundled gets them with an update: the next start installs them
 * and links them to the wallet's one confirmed account before any message is read, so the owner's wordings post.
 * Bodies are the owner's STC wordings with the names and numbers replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StcBuiltInUpgradeJourneyTest {
    private val addedLater = setOf("stc-outward-internal", "stc-prepaid-payment", "stc-qattah-in", "stc-visa-purchase")
    private val qattah = "Pay qattah\nAmount: 84.86 SAR\nTo: SECOND PERSON\nAt: 08/10/26 12:34"

    @Before fun workManager() {
        WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext<Context>(),
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    }

    @Test fun anUpdateLinksTheNewStcLayoutsAtStartupSoThePaymentsAndOutwardTransfersPost() {
        val context = uniqueStorageContext("stc-upgrade")
        try {
            open(context) { c ->
                val w = c.patterns.messagePatternsWorkflow
                val account = w.confirmPatternAccount("BANK_STC", "4321")
                w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_STC", "stc-qattah", PatternOperation.TRANSFER_OUT,
                    account.id, qattah, null, emptySet()))
                // The stored configuration as an older version left it: the later layouts were never installed.
                val store = c.storage.messagePatternStore
                val stored = store.load()
                c.storage.database.putPatterns(MessagePatternConfigurationCodec.encode(stored.copy(banks = stored.banks.map { bank ->
                    if (bank.bankId != "BANK_STC") bank else bank.copy(patterns = bank.patterns.filterNot { it.id in addedLater })
                })))
            }
            open(context) { c ->
                c.maintenance.runStartupMaintenance()
                assertEquals(StartupMaintenanceOutcome.READY, c.maintenance.awaitStartupMaintenance())
                c.maintenance.awaitPostStartupBackgroundWorkForTesting()
                val stc = c.patterns.messagePatternsWorkflow.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns
                assertEquals(addedLater, stc.map { it.id }.filter { it in addedLater }.toSet())
                // A card purchase names a card, never the wallet account, so it keeps its own approval.
                assertEquals(setOf("stc-outward-internal", "stc-prepaid-payment", "stc-qattah-in"),
                    stc.filter { it.id in addedLater && it.factContract?.accountBindings?.singleOrNull()?.last4 == "4321" }.map { it.id }.toSet())

                for ((id, body, expected) in listOf(
                    Triple("prepaid", "stc prepaid services payment\nAmount: 23.00 SAR\nAt: 28/11/26 16:18", FinancialTransactionType.BILL_PAYMENT),
                    Triple("prepaid-2", "stc prepaid services payment\nAmount: 28.75 SAR\nAt: 01/12/26 10:48", FinancialTransactionType.BILL_PAYMENT),
                    Triple("outward", "Outward Internal transfer\nAmount:75SR\nTo:T PERSON\nAcc:111\nAt:01/12/26 17:16",
                        FinancialTransactionType.EXTERNAL_TRANSFER_OUT),
                    Triple("outward-2", "Outward Internal transfer\nAmount:200SR\nTo:S PERSON\nAcc:222\nAt:02/12/26 06:37",
                        FinancialTransactionType.EXTERNAL_TRANSFER_OUT),
                )) {
                    c.sms.processRawSmsUseCase.ingest(RawSms(id, "STC Bank", body, Instant.parse("2026-12-01T10:00:00Z"), id,
                        SmsBodyHasher.sha256Hex(body)))
                    val event = c.storage.parsedEventRepository.findByRawSmsId(id)!!.event
                    assertEquals(body, ParseStatus.SUCCESS, event.parseStatus)
                    assertEquals(body, if (expected == FinancialTransactionType.BILL_PAYMENT) MessageFamily.BILL_PAYMENT
                        else MessageFamily.TRANSFER_OUT, event.messageFamily)
                    assertEquals(body, "4321", event.sourceAccountRef?.maskedNumber)
                    val posted = c.storage.financialTransactionRepository.findByRawSmsId(id)!!
                    assertEquals(body, expected, posted.type)
                    assertEquals(body, 0, posted.amount.amount.compareTo(BigDecimal(body.substringAfter("Amount:").trim()
                        .takeWhile { it.isDigit() || it == '.' })))
                }
            }
        } finally {
            context.getDatabasePath("masroof.db").parentFile?.deleteRecursively()
        }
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
