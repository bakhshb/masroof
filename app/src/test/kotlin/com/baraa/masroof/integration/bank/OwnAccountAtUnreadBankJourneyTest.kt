package com.baraa.masroof.integration.bank

import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.review.ReviewWorkflowService
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.period.FinancialPeriod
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
import java.time.LocalDate

/** The user's account at a bank the app reads no messages from, marked his and back, through the app's own writer and write guard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OwnAccountAtUnreadBankJourneyTest {
    private val unread = AccountReference(Bank("BANK_D360"), "5107")

    @Test fun markingTheOtherAccountHisMovesStoredAndLaterTransfers_andBack() = runBlocking {
        withAppContainer(uniqueStorageContext("unread-bank")) { c ->
            c.review.onboardingOwnershipWorkflow.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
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

            assertEquals(Triple("64.00", "64.00", "31.00"), expenseOutflowInflow(c))
            assertEquals(listOf(unread, unread), listOf(candidate(c, "out"), candidate(c, "in")))

            assertTrue(c.review.counterpartyAccountWorkflow.confirmOwned(transactionId(c, "out"), unread))
            assertEquals(listOf(FinancialTransactionType.SELF_TRANSFER, FinancialTransactionType.SELF_TRANSFER), types(c, "out", "in"))
            assertEquals(Triple("0.00", "0.00", "0.00"), expenseOutflowInflow(c))
            assertNull(candidate(c, "out"))

            ingest(c, "later", outgoing("12.00", "2026-10-10 09:00"), "2026-10-10T06:00:10Z")
            assertEquals(listOf(FinancialTransactionType.SELF_TRANSFER), types(c, "later"))

            // The undo in Settings, which lists the account of a bank outside the catalog too.
            assertEquals(OwnershipStatus.OWNED, c.dashboard.settingsRegistryWorkflow.loadSnapshot().accounts
                .single { it.bank == unread.bank && it.maskedNumber == unread.maskedNumber }.ownership)
            c.dashboard.settingsRegistryWorkflow.markAccountExternal(unread)
            c.review.reviewWorkflowService.reconcileOwnershipChange { ReviewWorkflowService.OwnershipChange.Account(unread) }
            assertEquals(external + FinancialTransactionType.EXTERNAL_TRANSFER_OUT, types(c, "out", "in", "later"))
        }
    }

    @Test fun onlyAnUndecidedExternalTransferNamingAnotherAccountOffersIt() = runBlocking {
        withAppContainer(uniqueStorageContext("unread-bank-offer")) { c ->
            val own = AccountReference(Bank.BANK_ALJAZIRA, "3401")
            c.review.onboardingOwnershipWorkflow.confirmAccountOwned(own)
            ingest(c, "named", outgoing("64.00", "2026-10-06 09:00"), "2026-10-06T06:00:10Z")
            ingest(c, "decided", outgoing("65.00", "2026-10-07 09:00"), "2026-10-07T06:00:10Z")
            ingest(c, "no-bank", outgoing("66.00", "2026-10-08 09:00", bank = "بنك تجريبي"), "2026-10-08T06:00:10Z")
            ingest(c, "no-account", outgoing("67.00", "2026-10-09 09:00", account = null), "2026-10-09T06:00:10Z")
            val external = FinancialTransactionType.EXTERNAL_TRANSFER_OUT
            assertEquals(List(4) { external }, types(c, "named", "decided", "no-bank", "no-account"))
            c.review.transactionReclassificationService.reclassify(transactionId(c, "decided"), FinancialTransactionType.EXPENSE)
            c.review.transactionReclassificationService.reclassify(transactionId(c, "decided"), external)
            assertEquals(listOf(external), types(c, "decided"))

            assertEquals(unread, candidate(c, "named"))
            assertNull("he chose this type himself", candidate(c, "decided"))
            assertNull("the message's bank is not known", candidate(c, "no-bank"))
            assertNull("the message names no account", candidate(c, "no-account"))
            assertNull("no such transaction", c.review.counterpartyAccountWorkflow.candidate("missing"))

            // Neither side his: marking the other one would change nothing.
            c.review.ownershipConfirmationService.markAccountExternal(own)
            assertNull(candidate(c, "named"))
            c.review.ownershipConfirmationService.confirmAccountOwned(own)

            // Marked not his before: he may still say it is his.
            c.review.ownershipConfirmationService.markAccountExternal(unread)
            assertEquals(unread, candidate(c, "named"))

            assertTrue(c.review.counterpartyAccountWorkflow.confirmOwned(transactionId(c, "named"), unread))
            assertEquals(listOf(FinancialTransactionType.SELF_TRANSFER, external), types(c, "named", "decided"))
        }
    }

    /** The button promises a change, so it follows the ledger's own rule: each of these transfers would stay external. */
    @Test fun aTransferTheLedgerWouldKeepExternalOffersNothing() = runBlocking {
        withAppContainer(uniqueStorageContext("unread-bank-kept")) { c ->
            val external = FinancialTransactionType.EXTERNAL_TRANSFER_OUT
            val own = AccountReference(Bank.BANK_ALJAZIRA, "3401")
            c.review.onboardingOwnershipWorkflow.confirmAccountOwned(own)
            ingest(c, "amount", outgoing("64.00", "2026-10-06 09:00"), "2026-10-06T06:00:10Z")
            ingest(c, "unsure", outgoing("65.00", "2026-10-07 09:00"), "2026-10-07T06:00:10Z")
            assertEquals(listOf(unread, unread), listOf(candidate(c, "amount"), candidate(c, "unsure")))

            val stored = c.storage.financialTransactionRepository.findByRawSmsId("amount")!!
            c.storage.financialTransactionRepository.save(stored.copy(amount = Money.of("60.00", stored.amount.currency)), listOf("amount"))
            val record = c.storage.parsedEventRepository.findByRawSmsId("unsure")!!
            c.storage.parsedEventRepository.save(record.event.copy(parseStatus = ParseStatus.REVIEW_REQUIRED), record.details)
            assertNull("the stored amount is not the message's", candidate(c, "amount"))
            assertNull("the message may not post by itself", candidate(c, "unsure"))

            // Two transfers of one amount at one time to an account of the same bank, whose own two messages came too.
            val sameBank = AccountReference(Bank.BANK_ALJAZIRA, "3402")
            for (id in listOf("out-1", "out-2")) ingest(c, id, outgoing("70.00", "2026-10-09 09:00", account = "3402", bank = "بنك الجزيرة"), "2026-10-09T06:00:10Z")
            assertEquals(listOf(external, external), types(c, "out-1", "out-2"))
            assertEquals(listOf(sameBank, sameBank), listOf(candidate(c, "out-1"), candidate(c, "out-2")))
            for (id in listOf("in-1", "in-2")) ingest(c, id, incoming("70.00", "2026-10-09 09:00", from = "3401", to = "3402", bank = "بنك الجزيرة"), "2026-10-09T06:00:20Z")
            assertEquals(listOf(external, external), types(c, "out-1", "out-2"))
            assertNull("which message is the other half is not known", candidate(c, "out-1"))
            assertNull(candidate(c, "out-2"))

            c.review.counterpartyAccountWorkflow.confirmOwned(transactionId(c, "out-1"), sameBank)
            c.review.counterpartyAccountWorkflow.confirmOwned(transactionId(c, "amount"), unread)
            assertEquals("and they do stay", List(4) { external }, types(c, "amount", "unsure", "out-1", "out-2"))
        }
    }

    /** The writer refuses a row whose pattern is off, so marking the account could not move it. */
    @Test fun aTransferWhosePatternIsSwitchedOffOffersNothing() = runBlocking {
        withAppContainer(uniqueStorageContext("unread-bank-pattern-off")) { c ->
            c.review.onboardingOwnershipWorkflow.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
            ingest(c, "out", outgoing("64.00", "2026-10-06 09:00"), "2026-10-06T06:00:10Z")
            assertEquals(unread, candidate(c, "out"))
            val reasons = c.storage.parsedEventRepository.findByRawSmsId("out")!!.event.confidence.reasons
            val patternId = com.baraa.masroof.parsing.model.PatternInterpretationStamp.decode(reasons)!!.patternId
            val patterns = c.patterns.messagePatternsWorkflow

            patterns.setEnabled(patterns.load().generation, "BANK_ALJAZIRA", patternId, false)
            assertNull(candidate(c, "out"))
            assertEquals("offering it changed nothing", listOf(FinancialTransactionType.EXTERNAL_TRANSFER_OUT), types(c, "out"))

            patterns.setEnabled(patterns.load().generation, "BANK_ALJAZIRA", patternId, true)
            assertEquals(unread, candidate(c, "out"))
        }
    }

    /** The pattern approval page confirms an account too, and its stored transfers move as from Settings. */
    @Test fun confirmingAnAccountForAPatternMovesItsStoredTransfers() = runBlocking {
        withAppContainer(uniqueStorageContext("pattern-account")) { c ->
            c.review.onboardingOwnershipWorkflow.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
            ingest(c, "out", outgoing("70.00", "2026-10-09 09:00", account = "3402", bank = "بنك الجزيرة"), "2026-10-09T06:00:10Z")
            assertEquals(listOf(FinancialTransactionType.EXTERNAL_TRANSFER_OUT), types(c, "out"))

            val account = c.patterns.messagePatternsWorkflow.confirmPatternAccount("BANK_ALJAZIRA", "3402")

            assertEquals("3402", account.last4)
            assertEquals(listOf(FinancialTransactionType.SELF_TRANSFER), types(c, "out"))
            assertEquals(emptyList<String>(), c.storage.processingRetryRepository.listRetryableRawSmsIds())
        }
    }

    private suspend fun transactionId(c: AppContainer, id: String) =
        c.storage.financialTransactionRepository.findByRawSmsId(id)!!.id

    private suspend fun candidate(c: AppContainer, id: String) =
        c.review.counterpartyAccountWorkflow.candidate(transactionId(c, id))

    private suspend fun expenseOutflowInflow(c: AppContainer): Triple<String, String, String> {
        val overview = c.dashboard.dashboardService.loadOverview(FinancialPeriod(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 1)))
        val fleet = overview.accountsFleet!!
        return Triple(overview.spendingTrends!!.overall.totalBeforeRefunds.amount.toPlainString(),
            fleet.totalOutflow!!.amount.toPlainString(), fleet.totalInflow!!.amount.toPlainString())
    }

    private suspend fun types(c: AppContainer, vararg ids: String) =
        ids.map { c.storage.financialTransactionRepository.findByRawSmsId(it)?.type }

    private suspend fun ingest(c: AppContainer, id: String, body: String, receivedAt: String) {
        c.sms.processRawSmsUseCase.ingest(RawSms(id, "AlJazira", body, Instant.parse(receivedAt), id, SmsBodyHasher.sha256Hex(body)))
    }

    private fun outgoing(amount: String, at: String, account: String? = "5107", bank: String = "بنك دال ثلاثمائة وستون") =
        "حوالة مالية صادرة\nمن حساب: 3401\nالى: TEST_OTHER\n" + account?.let { "المعرف البديل \\الايبان: $it\n" }.orEmpty() +
            "[$bank]\nمبلغ العملية: SAR $amount\nفي: $at"

    private fun incoming(amount: String, at: String, from: String = "5107", to: String = "3401", bank: String = "بنك دال ثلاثمائة وستون") =
        "حوالة واردة\nمبلغ: SAR $amount\nمن حساب: $from\nبنك المرسل: $bank\nالى حساب: $to\nفي: $at"
}
