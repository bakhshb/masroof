package com.baraa.masroof.integration.bank

import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.patterns.PatternOperation
import com.baraa.masroof.domain.model.CardConfiguration
import com.baraa.masroof.domain.model.CardNetwork
import com.baraa.masroof.domain.model.CardRole
import com.baraa.masroof.domain.model.CardType
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.uniqueStorageContext
import com.baraa.masroof.testsupport.withAppContainer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * The owner's Barq and STC wallet messages (2026-12): names, numbers and the card masked. A credit-card purchase at
 * the wallet and the wallet's top-up naming that card are one transfer between the owner's accounts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WalletCardTopUpJourneyTest {
    private val purchaseAtBarq = "شراء عبر الانترنت \nبطاقة ائتمانية: 4821\nبمبلغ :100.00 SAR\nلدى :barq\n" +
        "في :16:28 07-12-2026\nالرصيد المتاح :SAR 1000.00\nإجمالي المستحق:500.00 SAR"
    private val moneyAdded = "Money Added to your Barq wallet\namount: 100.0 SAR\nvia: Card\ncard number: **4821, visa\n2026-12-07 16:28"
    private val arabicTopUp = "إضافة اموال لمحفظة برق\nالمبلغ: 300.0 SAR\nالبطاقة: **4821\nفي: 2026-11-26 18:18"
    private val purchaseAtStc = "شراء عبر الانترنت \nبطاقة ائتمانية: 4821\nبمبلغ :300.00 SAR\nلدى :STC BANK\n" +
        "في :18:06 12-10-2026\nالرصيد المتاح :SAR 1000.00\nإجمالي المستحق:500.00 SAR"
    private val stcTopUp = "Adding money to account\nAmount: 300.00 SAR\nVia: *4821\nAt: 2026-10-12 18:06"

    @Test fun aPurchaseAtBarqAndBarqsMoneyAddedAreOneTransferFromTheCardToTheWallet() = runBlocking {
        fixture { c ->
            ownedCard(c)
            linkWallet(c, "BANK_BARQ", "barq.transfer-in", PatternOperation.TRANSFER_IN, arabicTopUp)
            ingest(c, "aj-1", "AlJazira", purchaseAtBarq, "2026-12-07T13:28:10Z")
            ingest(c, "barq-1", "barq app", moneyAdded, "2026-12-07T13:28:20Z")

            val topUp = c.storage.parsedEventRepository.findByRawSmsId("barq-1")!!.event
            assertEquals(ParseStatus.SUCCESS, topUp.parseStatus)
            assertEquals(MessageFamily.TRANSFER_IN, topUp.messageFamily)
            assertEquals("4821", topUp.sourceAccountRef?.maskedNumber)
            val row = c.storage.financialTransactionRepository.findByRawSmsId("aj-1")!!
            assertEquals(row, c.storage.financialTransactionRepository.findByRawSmsId("barq-1"))
            assertEquals(FinancialTransactionType.SELF_TRANSFER, row.type)
            assertEquals("card:BANK_ALJAZIRA:4821", row.sourceContainerId)
            assertEquals("account:BANK_BARQ:5555", row.destinationContainerId)
            // The wallet's card number never becomes a card of the wallet's bank.
            assertTrue(c.storage.cardRegistryRepository.listAll().none { it.bank.id == "BANK_BARQ" })
        }
    }

    @Test fun aPurchaseAtStcBankAndTheStcTopUpAreOneTransferWhicheverArrivesFirst() = runBlocking {
        fixture { c ->
            ownedCard(c)
            linkWallet(c, "BANK_STC", "stc-top-up", PatternOperation.TRANSFER_IN, stcTopUp)
            ingest(c, "stc-1", "STC Bank", stcTopUp, "2026-10-12T15:06:05Z")
            ingest(c, "aj-2", "AlJazira", purchaseAtStc, "2026-10-12T15:06:30Z")

            val row = c.storage.financialTransactionRepository.findByRawSmsId("stc-1")!!
            assertEquals(row, c.storage.financialTransactionRepository.findByRawSmsId("aj-2"))
            assertEquals(FinancialTransactionType.SELF_TRANSFER, row.type)
            assertEquals("account:BANK_STC:5555", row.destinationContainerId)
        }
    }

    /** AlJazira's December 2026 wording of the same top-up: «تحويل رصيد فيزا … من: barq»; card, amount and time invented. */
    private val visaBalanceTransfer = "تحويل رصيد فيزا\nبطاقة إئتمانية: 4821\nمن: barq\nبمبلغ: 180.00 SAR \nفي: 21:40 03-12-2026"
    private val moneyAdded180 = "Money Added to your Barq wallet\namount: 180.0 SAR\nvia: Card\ncard number: **4821, visa\n2026-12-03 21:40"

    @Test fun aVisaBalanceTransferToBarqAndBarqsMoneyAddedAreOneTransferWhicheverArrivesFirst() = runBlocking {
        for (barqFirst in listOf(false, true)) fixture { c ->
            ownedCard(c)
            linkWallet(c, "BANK_BARQ", "barq.transfer-in", PatternOperation.TRANSFER_IN, arabicTopUp)
            val legs = listOf(
                listOf("aj-visa", "Jazira Bank", visaBalanceTransfer, "2026-12-03T18:40:10Z"),
                listOf("barq-180", "barq app", moneyAdded180, "2026-12-03T18:40:20Z"),
            )
            for ((id, sender, body, at) in if (barqFirst) legs.reversed() else legs) ingest(c, id, sender, body, at)

            val event = c.storage.parsedEventRepository.findByRawSmsId("aj-visa")!!.event
            assertEquals("barqFirst=$barqFirst", ParseStatus.SUCCESS, event.parseStatus)
            val row = c.storage.financialTransactionRepository.findByRawSmsId("aj-visa")!!
            assertEquals("barqFirst=$barqFirst", row, c.storage.financialTransactionRepository.findByRawSmsId("barq-180"))
            assertEquals("barqFirst=$barqFirst", FinancialTransactionType.SELF_TRANSFER, row.type)
            assertEquals(0, row.amount.amount.compareTo(java.math.BigDecimal("180.00")))
            assertEquals("card:BANK_ALJAZIRA:4821", row.sourceContainerId)
            assertEquals("account:BANK_BARQ:5555", row.destinationContainerId)
        }
    }

    @Test fun aVisaBalanceTransferWithNoBarqMessageStaysAnExpenseAtBarq() = runBlocking {
        fixture { c ->
            ownedCard(c)
            linkWallet(c, "BANK_BARQ", "barq.transfer-in", PatternOperation.TRANSFER_IN, arabicTopUp)
            ingest(c, "aj-alone", "Jazira Bank", visaBalanceTransfer, "2026-12-03T18:40:10Z")

            val row = c.storage.financialTransactionRepository.findByRawSmsId("aj-alone")!!
            assertEquals(FinancialTransactionType.EXPENSE, row.type)
            assertEquals("card:BANK_ALJAZIRA:4821", row.sourceContainerId)
        }
    }

    @Test fun barqEnglishTransfersAndCodesFromDecember() = runBlocking {
        fixture { c ->
            linkWallet(c, "BANK_BARQ", "barq.transfer-in", PatternOperation.TRANSFER_IN, arabicTopUp)
            val local = "Debit Transfer local\nAmount: 30.00 SAR\nFees: 0.00 SAR\nTo: TEST PERSON\nBank: RAJHI BANK \na/c: **6002\n 2026-12-06 21:07"
            val internal = "Debit Transfer Internal\nAmount: 99.00 SAR\nTo: TEST PERSON**\nTo A/C:**7001\n2026-12-07 16:31"
            for ((id, body) in listOf("local" to local, "internal" to internal)) {
                ingest(c, id, "barq app", body, "2026-12-07T13:31:00Z")
                val event = c.storage.parsedEventRepository.findByRawSmsId(id)!!.event
                assertEquals(id, ParseStatus.SUCCESS, event.parseStatus)
                assertEquals(id, MessageFamily.TRANSFER_OUT, event.messageFamily)
                assertEquals(id, "5555", event.sourceAccountRef?.maskedNumber)
            }
            val codes = listOf(
                "OTP:123456\nFor: Debit Transfer local\nAmount: 30.00 SAR\nDo not share OTP for security purpose",
                "OTP:654321\nFor: Debit Transfer Internal\nAmount: 99.00 SAR\nDo not share this code",
                "New beneficiary activated: TEST PERSON IBAN: **6002\n Bank: RAJHI BANK\n 2026-12-06 21:06",
            )
            codes.forEachIndexed { index, body ->
                ingest(c, "code-$index", "barq app", body, "2026-12-07T13:30:00Z")
                assertNull(body, c.storage.financialTransactionRepository.findByRawSmsId("code-$index"))
                assertEquals(body, ParseStatus.NON_FINANCIAL, c.storage.parsedEventRepository.findByRawSmsId("code-$index")!!.event.parseStatus)
            }
        }
    }

    private suspend fun ownedCard(c: AppContainer) {
        c.dashboard.settingsRegistryWorkflow.addCard("BANK_ALJAZIRA", "4821", null, CardConfiguration(CardNetwork.VISA, CardType.CREDIT, CardRole.PRIMARY))
    }

    /** The user confirms the wallet account once; the app links the other built-ins of that wallet itself. */
    private suspend fun linkWallet(c: AppContainer, bankId: String, patternId: String, operation: PatternOperation, body: String) {
        val w = c.patterns.messagePatternsWorkflow
        val account = w.confirmPatternAccount(bankId, "5555")
        val context = if (bankId == "BANK_STC") setOf("funding_reference") else emptySet()
        w.saveFinancial(w.previewFinancial(w.load().generation, bankId, patternId, operation, account.id, body, null, context))
    }

    private suspend fun ingest(c: AppContainer, id: String, sender: String, body: String, at: String) {
        c.sms.processRawSmsUseCase.ingest(RawSms(id, sender, body, Instant.parse(at), id, SmsBodyHasher.sha256Hex(body)))
    }

    private suspend fun fixture(block: suspend (AppContainer) -> Unit) =
        withAppContainer(uniqueStorageContext("wallet-top-up"), block = block)
}
