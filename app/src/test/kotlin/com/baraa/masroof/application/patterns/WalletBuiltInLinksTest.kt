package com.baraa.masroof.application.patterns

import com.baraa.masroof.testsupport.TestSmsBodies.BARQ_MARKETPLACE_PURCHASE
import com.baraa.masroof.testsupport.TestSmsBodies.VOUCHER_CODE
import com.baraa.masroof.testsupport.bundledPatterns
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.putPatterns
import com.baraa.masroof.testsupport.storeTaughtPattern
import com.baraa.masroof.testsupport.uniqueStorageContext
import com.baraa.masroof.testsupport.withAppContainer
import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec
import com.baraa.masroof.domain.model.*
import com.baraa.masroof.engine.bank.patterns.PatternAccountRole
import com.baraa.masroof.sms.hash.SmsBodyHasher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** One confirmed account covers a wallet bank's built-in patterns. Fictional values. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WalletBuiltInLinksTest {
    private val qattah = "Pay qattah\nAmount: 84.86 SAR\nTo: SECOND PERSON\nAt: 08/10/26 12:34"

    @Test fun approvingOneStcPatternLinksTheOtherStcBuiltInsThatNameNoAccount() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount("BANK_STC", "4321")
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_STC", "stc-qattah", PatternOperation.TRANSFER_OUT,
                account.id, qattah, null, emptySet()))

            val stc = w.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns
            assertEquals(12, stc.size)
            // An "Acc:", "Account" or "From <account>" number may be one of the user's own accounts, so those layouts keep their own approval.
            assertEquals(setOf("stc-qattah", "stc-qattah-ar", "stc-top-up", "stc-outward-internal", "stc-prepaid-payment", "stc-qattah-in"),
                stc.filter { it.factContract != null }.map { it.id }.toSet())
            stc.filter { it.factContract != null }.forEach { pattern ->
                val link = pattern.factContract!!.accountBindings.single()
                assertEquals(pattern.id, "4321", link.last4)
                val incoming = pattern.label == "TRANSFER_IN"
                assertEquals(pattern.id, if (incoming) PatternAccountRole.DESTINATION else PatternAccountRole.SOURCE, link.role)
            }
            assertPosted(c, "ar-out", "STC Bank", "دفع قطة\nمبلغ:37.50 ر.س\nإلى:TEST PERSON A\nفي:13/10/26 12:30", sourceLast4 = "4321")
            assertPosted(c, "in", "STC Bank", "Adding money to account\nAmount: 300.00 SAR\nVia: *6789\nAt: 2026-10-12 18:06", destinationLast4 = "4321")
        }
    }

    @Test fun aBuiltInSwitchedOnLaterTakesTheLinkButARemovedLinkIsNotAddedBack() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            w.setEnabled(w.load().generation, "BANK_STC", "stc-qattah-ar", false)
            val account = w.confirmPatternAccount("BANK_STC", "4321")
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_STC", "stc-qattah", PatternOperation.TRANSFER_OUT,
                account.id, qattah, null, emptySet()))
            suspend fun arabic() = w.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns.single { it.id == "stc-qattah-ar" }
            assertNull("a switched-off built-in is not linked", arabic().factContract)

            // Like a layout that arrives with an update: on, never linked.
            w.setEnabled(w.load().generation, "BANK_STC", "stc-qattah-ar", true)
            w.linkWalletBuiltIns()
            assertEquals("4321", arabic().factContract!!.accountBindings.single().last4)

            w.restoreRevision(w.load().generation, "BANK_STC", "stc-qattah-ar", 1)
            w.linkWalletBuiltIns()
            assertNull("the user removed this link", arabic().factContract)
        }
    }

    @Test fun ownApprovedCopyOfAStcLayoutKeepsThatBuiltInUnlinkedAndKeepsPosting() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val body = "دفع قطة\nمبلغ:37.50 ر.س\nإلى:TEST PERSON A\nفي:13/10/26 12:30"
            val mine = w.storeTaughtPattern("BANK_STC", "STC Bank", PatternOperation.TRANSFER_OUT, body,
                listOf("amount" to "37.50 ر.س", "counterparty" to "TEST PERSON A", "occurred_at" to "13/10/26 12:30")).id
            w.setEnabled(w.load().generation, "BANK_STC", mine, true)
            val account = w.confirmPatternAccount("BANK_STC", "4321")
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_STC", mine, PatternOperation.TRANSFER_OUT,
                account.id, body, null, emptySet()))

            val stc = w.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns
            assertNull("the built-in with the same layout stays unlinked", stc.single { it.id == "stc-qattah-ar" }.factContract)
            assertEquals("4321", stc.single { it.id == "stc-qattah" }.factContract!!.accountBindings.single().last4)
            assertTrue(stc.any { it.id == mine && it.enabled })
            assertPosted(c, "own-ar", "STC Bank", body.replace("37.50", "12.00"), sourceLast4 = "4321")
        }
    }

    @Test fun twoOwnedAccountsOrAMessageKeyedLinkLinkNothing() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount("BANK_STC", "4321")
            w.confirmPatternAccount("BANK_STC", "8765")
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_STC", "stc-qattah", PatternOperation.TRANSFER_OUT,
                account.id, qattah, null, emptySet()))
            assertEquals(1, w.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns.count { it.factContract != null })
        }
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount("BANK_STC", "4321")
            // "Acc:321 is my account": the message number tells accounts apart, so no account is assumed for other layouts.
            val incoming = "Internal incoming transfer\nAmount:10SAR\nFrom:TEST PERSON\nAcc:321\nAt:15/10/26 12:30"
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_STC", "stc-internal-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, "account_reference", emptySet()))
            assertEquals(1, w.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns.count { it.factContract != null })
        }
    }

    @Test fun noConfirmedLinkLeavesBuiltInsWaitingForApproval() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            w.confirmPatternAccount("BANK_STC", "4321")
            w.linkWalletBuiltIns()
            assertTrue(w.load().banks.single { it.bankId == "BANK_STC" }.currentPatterns.all { it.factContract == null })
        }
    }

    @Test fun ownBarqPatternKeepsPostingBesideALinkedBuiltInRule() = runBlocking {
        val body = "حوالة واردة داخلية\n100.00 SAR\nحساب المرسل: **5555\n2026-10-02 22:01"
        for (builtInOn in listOf(true, false)) fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount("BANK_BARQ", "1482")
            if (!builtInOn) w.setEnabled(w.load().generation, "BANK_BARQ", "barq.transfer-in", false)
            val mine = w.storeTaughtPattern("BANK_BARQ", "barq app", PatternOperation.TRANSFER_IN, body,
                listOf("amount" to "100.00 SAR", "source_account" to "**5555", "occurred_at" to "2026-10-02 22:01")).id
            w.setEnabled(w.load().generation, "BANK_BARQ", mine, true)
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_BARQ", mine, PatternOperation.TRANSFER_IN,
                account.id, body, null, setOf("source_account")))

            val barq = w.load().banks.single { it.bankId == "BANK_BARQ" }
            val builtIn = barq.currentPatterns.single { it.id == "barq.transfer-in" }
            assertEquals(builtInOn, builtIn.enabled)
            // A role rule is completed by the user's same-family pattern, so a link never makes them conflict; an off rule stays unlinked.
            assertEquals(if (builtInOn) "1482" else null, builtIn.factContract?.accountBindings?.singleOrNull()?.last4)
            assertTrue("the user's own pattern is never removed", barq.currentPatterns.any { it.id == mine && it.enabled })
            assertEquals("1482", barq.currentPatterns.single { it.id == "barq.withdrawal" }.factContract!!.accountBindings.single().last4)
            // Card movements never take the account link.
            assertNull(barq.currentPatterns.single { it.id == "barq.purchase" }.factContract!!.accountBindings.singleOrNull())
            assertPosted(c, "barq-in", "barq app", body, destinationLast4 = "1482")
            assertPosted(c, "barq-cash", "barq app", "سحب نقدي\nمبلغ 200 SAR\n2026-09-15 12:30", sourceLast4 = "1482")
        }
    }

    /**
     * Barq's marketplace purchase (layout from December 2026, values invented) was stored as a code before the update.
     * A wallet linked back then links the new layout by itself, and the next re-analysis posts the purchase.
     */
    @Test fun aLinkedBarqWalletPostsTheMarketplacePurchaseItOnceStoredAsACode() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val store = c.storage.messagePatternStore
            val fresh = store.load()
            c.storage.database.putPatterns(MessagePatternConfigurationCodec.encode(fresh.copy(generation = fresh.generation + 1,
                banks = fresh.banks.map { bank -> bank.copy(patterns = bank.patterns.filterNot { it.id == MARKETPLACE }) })))
            val account = w.confirmPatternAccount("BANK_BARQ", "1482")
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_BARQ", "barq.withdrawal", PatternOperation.WITHDRAWAL,
                account.id, "سحب نقدي\nمبلغ 200 SAR\n2026-09-15 12:30", null, emptySet()))
            val raw = RawSms("voucher", "barq app", BARQ_MARKETPLACE_PURCHASE, Instant.parse("2026-10-08T14:13:20Z"), "voucher",
                SmsBodyHasher.sha256Hex(BARQ_MARKETPLACE_PURCHASE))
            c.storage.rawSmsRepository.insertIfAbsent(raw)
            c.storage.parsedEventRepository.save(ParsedEvent(id = "voucher-code", rawSmsId = raw.id, bank = Bank("BANK_BARQ"),
                messageFamily = MessageFamily.OTP, direction = MoneyDirection.UNKNOWN, amount = null, purchaseChannel = null,
                sourceAccountRef = null, destinationAccountRef = null, cardRef = null, merchant = null, counterparty = null,
                occurredAt = null, bankNetworkType = null, confidence = Confidence(1.0), parseStatus = ParseStatus.NON_FINANCIAL))

            store.installMissingBanks(bundledPatterns("BANK_BARQ").banks)
            w.linkWalletBuiltIns()
            c.sms.reparseAllStoredEvents()

            val event = c.storage.parsedEventRepository.findByRawSmsId(raw.id)!!
            assertEquals(ParseStatus.SUCCESS, event.event.parseStatus)
            assertEquals("SAMPLE GAMES", event.event.merchant)
            assertEquals(java.time.LocalDateTime.parse("2026-10-08T17:13:00"), event.details.occurredAtLocal)
            assertFalse("the voucher code stays in the message only", "$event".contains(VOUCHER_CODE))
            val row = c.storage.financialTransactionRepository.findByRawSmsId(raw.id)!!
            assertEquals(FinancialTransactionType.EXPENSE, row.type)
            assertEquals("account:BANK_BARQ:1482", row.sourceContainerId)
            assertEquals(Money.of("34.5", Currency.SAR), row.amount)
        }
    }

    @Test fun aMarketplacePurchaseWaitsInReviewUntilTheWalletIsLinked() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            c.sms.processRawSmsUseCase.ingest(RawSms("voucher", "barq app", BARQ_MARKETPLACE_PURCHASE,
                Instant.parse("2026-10-08T14:13:20Z"), "voucher", SmsBodyHasher.sha256Hex(BARQ_MARKETPLACE_PURCHASE)))
            assertEquals(ParseStatus.REVIEW_REQUIRED, c.storage.parsedEventRepository.findByRawSmsId("voucher")!!.event.parseStatus)

            suspend fun status() = w.catalog().banks.single { it.bankId == "BANK_BARQ" }.currentPatterns.single { it.id == MARKETPLACE }.status
            val review = c.storage.reviewRepository.findByRawSmsId("voucher")!!.id
            val shipped = w.catalog().generation
            assertEquals("no wallet pays it yet", PatternApprovalStatus.PREVIEW_ONLY, status())
            assertEquals(1, w.previewPending("BANK_BARQ", shipped).approvableCount(MARKETPLACE))
            assertEquals(listOf(BARQ_MARKETPLACE_PURCHASE), w.approvalExamples("BANK_BARQ", shipped, MARKETPLACE).map { it.body })
            assertEquals(ReviewPatternState(awaitingApproval = MARKETPLACE), w.reviewPatternState("BANK_BARQ", review))
            assertEquals(0, w.applyPending("BANK_BARQ", shipped).processed)

            // The layout names its own currency, so approving it asks for the account only.
            val account = w.confirmPatternAccount("BANK_BARQ", "1482")
            w.saveFinancial(w.previewFinancial(w.load().generation, "BANK_BARQ", MARKETPLACE, PatternOperation.PURCHASE,
                account.id, BARQ_MARKETPLACE_PURCHASE, null, emptySet()))
            assertEquals(PatternApprovalStatus.APPROVED, status())
            // Approving it again still reads the currency it ships with.
            assertEquals(Currency.SAR, w.previewFinancial(w.load().generation, "BANK_BARQ", MARKETPLACE, PatternOperation.PURCHASE,
                account.id, BARQ_MARKETPLACE_PURCHASE, null, emptySet()).amount.currency)
            assertEquals(1, w.applyPending("BANK_BARQ", w.catalog().generation).posted)
            assertEquals("account:BANK_BARQ:1482", c.storage.financialTransactionRepository.findByRawSmsId("voucher")!!.sourceContainerId)
        }
    }

    private val BUNDLED_STC = setOf("stc-internal-in", "stc-internal-out", "stc-internal-out-ar", "stc-local-in", "stc-qattah",
        "stc-qattah-ar", "stc-sarie-in", "stc-top-up", "stc-outward-internal", "stc-prepaid-payment", "stc-qattah-in", "stc-visa-purchase")

    private suspend fun assertPosted(c: AppContainer, id: String, sender: String, body: String,
        sourceLast4: String? = null, destinationLast4: String? = null) {
        c.sms.processRawSmsUseCase.ingest(RawSms(id, sender, body, Instant.parse("2026-10-15T10:00:00Z"), id, SmsBodyHasher.sha256Hex(body)))
        val event = c.storage.parsedEventRepository.findByRawSmsId(id)!!.event
        assertEquals(body, ParseStatus.SUCCESS, event.parseStatus)
        sourceLast4?.let { assertEquals(it, event.sourceAccountRef?.maskedNumber) }
        destinationLast4?.let { assertEquals(it, event.destinationAccountRef?.maskedNumber) }
    }

    private suspend fun fixture(block: suspend (AppContainer) -> Unit) =
        withAppContainer(uniqueStorageContext("wallet"), block = block)

    private companion object {
        const val MARKETPLACE = "barq.marketplace-purchase"
    }
}
