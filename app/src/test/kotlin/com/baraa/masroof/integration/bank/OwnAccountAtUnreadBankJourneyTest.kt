package com.baraa.masroof.integration.bank

import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.review.ReviewWorkflowService
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.uniqueStorageContext
import com.baraa.masroof.testsupport.withAppContainer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** The user's account at a bank the app reads no messages from, marked his and back, through the app's own writer and write guard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OwnAccountAtUnreadBankJourneyTest {
    private val unread = AccountReference(Bank("BANK_D360"), "5001")

    @Test fun markingTheOtherAccountHisMovesStoredAndLaterTransfers_andBack() = runBlocking {
        withAppContainer(uniqueStorageContext("unread-bank")) { c ->
            c.review.onboardingOwnershipWorkflow.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3001"))
            ingest(c, "out", outgoing("64.00", "2026-10-06 09:00"), "2026-10-06T06:00:10Z")
            ingest(c, "in", incoming("31.00", "2026-10-08 09:00"), "2026-10-08T06:00:10Z")
            val sent = c.storage.parsedEventRepository.findByRawSmsId("out")!!.event
            val received = c.storage.parsedEventRepository.findByRawSmsId("in")!!.event
            assertEquals(unread to unread, sent.destinationAccountRef to received.sourceAccountRef)
            // The guard checks the pattern behind this evidence, so the journey covers it.
            assertTrue(com.baraa.masroof.application.interpretation.PatternInterpretationWritePolicy.isPatternDerived(
                c.storage.parsedEventRepository.findByRawSmsId("out")!!))
            val external = listOf(FinancialTransactionType.EXTERNAL_TRANSFER_OUT, FinancialTransactionType.EXTERNAL_TRANSFER_IN)
            assertEquals(external, types(c, "out", "in"))

            c.review.ownershipConfirmationService.confirmAccountOwned(unread)
            c.review.reviewWorkflowService.reconcileOwnershipChange(ReviewWorkflowService.OwnershipChange.Account(unread))
            assertEquals(listOf(FinancialTransactionType.SELF_TRANSFER, FinancialTransactionType.SELF_TRANSFER), types(c, "out", "in"))

            ingest(c, "later", outgoing("12.00", "2026-10-10 09:00"), "2026-10-10T06:00:10Z")
            assertEquals(listOf(FinancialTransactionType.SELF_TRANSFER), types(c, "later"))

            c.review.ownershipConfirmationService.markAccountExternal(unread)
            c.review.reviewWorkflowService.reconcileOwnershipChange(ReviewWorkflowService.OwnershipChange.Account(unread))
            assertEquals(external + FinancialTransactionType.EXTERNAL_TRANSFER_OUT, types(c, "out", "in", "later"))
        }
    }

    private suspend fun types(c: AppContainer, vararg ids: String) =
        ids.map { c.storage.financialTransactionRepository.findByRawSmsId(it)?.type }

    private suspend fun ingest(c: AppContainer, id: String, body: String, receivedAt: String) {
        c.sms.processRawSmsUseCase.ingest(RawSms(id, "AlJazira", body, Instant.parse(receivedAt), id, SmsBodyHasher.sha256Hex(body)))
    }

    private fun outgoing(amount: String, at: String) =
        "حوالة مالية صادرة\nمن حساب: 3001\nالى: TEST_OTHER\nالمعرف البديل \\الايبان: 5001\n[بنك دال ثلاثمائة وستون]\nمبلغ العملية: SAR $amount\nفي: $at"

    private fun incoming(amount: String, at: String) =
        "حوالة واردة\nمبلغ: SAR $amount\nمن حساب: 5001\nبنك المرسل: بنك دال ثلاثمائة وستون\nالى حساب: 3001\nفي: $at"
}
