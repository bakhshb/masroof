package com.baraa.masroof.application.patterns

import com.baraa.masroof.presentation.review.ReviewReasonLabels
import com.baraa.masroof.testsupport.ingest
import com.baraa.masroof.testsupport.storeTaughtPattern
import com.baraa.masroof.testsupport.uniqueStorageContext
import com.baraa.masroof.testsupport.withAppContainer
import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.domain.model.*
import com.baraa.masroof.engine.bank.patterns.PatternAccountRole
import com.baraa.masroof.sms.hash.SmsBodyHasher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** Built-in rules can be linked to an owned account or card; their family and readings stay fixed. Fictional values. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BundledPatternApprovalTest {
    private val incoming = "حوالة واردة داخلية\n100.00 SAR\nحساب المرسل: **5555\n2026-10-02 22:16"
    private val purchase = "شراء\nمبلغ 25 SAR\nلدى TEST\n2026-09-15 12:30"
    private val unusual = "صياغة قديمة\nالقيمة: 250.00 SAR\nالاسم: TEST PERSON\n2026-09-26 16:44"
    private val cardConfig = CardConfiguration(CardNetwork.VISA, CardType.CREDIT, CardRole.STANDALONE)

    @Test fun linkedIncomingTransferPostsPendingAndNewMessagesToTheChosenAccount() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            c.sms.processRawSmsUseCase.ingest(sms("pending", incoming))
            assertTrue(c.storage.financialTransactionRepository.listAll().isEmpty())
            assertTrue(w.catalog().banks.single { it.bankId == BARQ }.currentPatterns.single { it.id == "barq.transfer-in" }.canApprove)
            val account = w.confirmPatternAccount(BARQ, "1234")
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet()))
            val view = w.catalog().banks.single { it.bankId == BARQ }.currentPatterns.single { it.id == "barq.transfer-in" }
            assertEquals(PatternApprovalStatus.BUNDLED, view.status)
            assertEquals("1234", view.approval?.accountLast4)
            assertEquals(1, w.applyPending(BARQ, w.catalog().generation).posted)
            c.sms.processRawSmsUseCase.ingest(sms("live", incoming.replace("100.00", "40.00")))
            val legs = c.storage.parsedEventRepository.findByRawSmsId("live")!!.event
            assertEquals(ParseStatus.SUCCESS, legs.parseStatus)
            assertEquals(AccountReference(Bank(BARQ), "1234"), legs.destinationAccountRef)
            assertEquals(2, c.storage.financialTransactionRepository.listAll().size)
        }
    }

    @Test fun builtInApprovalKeepsItsFamilyAndRejectsReferenceAndFundingAccountChoices() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount(BARQ, "1234")
            fun rejected(block: suspend () -> Unit) = assertTrue(runBlocking { runCatching { block() } }.isFailure)
            rejected { w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_OUT,
                account.id, incoming, null, emptySet()) }
            rejected { w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, "source_account", emptySet()) }
            // A purchase is funded by its card; a funding account would read a credit purchase as an account debit.
            rejected { w.previewFinancial(w.catalog().generation, BARQ, "barq.purchase", PatternOperation.PURCHASE,
                account.id, purchase, null, emptySet()) }
            // Links never cross families: an incoming transfer has no card.
            val card = requireNotNull(c.storage.cardRegistryRepository.get(c.dashboard.settingsRegistryWorkflow.addCard(BARQ, "4321", null, cardConfig)))
            rejected { w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet(), cardId = card.id) }
            assertFalse(w.catalog().banks.single { it.bankId == BARQ }.currentPatterns.single { it.id == "barq.notice" }.canApprove)
        }
    }

    @Test fun purchaseWithoutACardTakesTheLinkedCardAndANamedCardStaysItsOwn() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val card = requireNotNull(c.storage.cardRegistryRepository.get(c.dashboard.settingsRegistryWorkflow.addCard(BARQ, "4321", null, cardConfig)))
            val other = requireNotNull(c.storage.cardRegistryRepository.get(c.dashboard.settingsRegistryWorkflow.addCard(BARQ, "1111", null, cardConfig)))
            val named = "شراء\nمبلغ 25 SAR\nبطاقة مدى: **4321\nلدى TEST\n2026-09-15 12:30"
            assertTrue(runCatching { w.previewFinancial(w.catalog().generation, BARQ, "barq.purchase", PatternOperation.PURCHASE,
                null, named, null, emptySet(), cardId = other.id) }.isFailure)
            // An example that names the chosen card still saves it as the link for messages that name none.
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.purchase", PatternOperation.PURCHASE,
                null, named, null, emptySet(), cardId = card.id))
            val links = w.load().banks.single { it.bankId == BARQ }.currentPatterns.single { it.id == "barq.purchase" }.factContract!!.accountBindings
            assertEquals(listOf(PatternAccountRole.CARD to "4321"), links.map { it.role to it.last4 })
            assertEquals("4321", w.catalog().banks.single { it.bankId == BARQ }.currentPatterns.single { it.id == "barq.purchase" }.approval?.cardLast4)
            c.sms.processRawSmsUseCase.ingest(sms("purchase", purchase))
            assertEquals(CardReference(Bank(BARQ), "4321"), c.storage.parsedEventRepository.findByRawSmsId("purchase")!!.event.cardRef)
            assertEquals(1, c.storage.financialTransactionRepository.listAll().size)
            // A message naming another owned card keeps that card; the link never moves it.
            c.sms.processRawSmsUseCase.ingest(sms("other-card", named.replace("4321", "1111")))
            assertEquals(CardReference(Bank(BARQ), "1111"), c.storage.parsedEventRepository.findByRawSmsId("other-card")!!.event.cardRef)
            assertEquals(2, c.storage.financialTransactionRepository.listAll().size)
        }
    }

    @Test fun losingOwnershipOfALinkedAccountOrCardStopsPosting() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount(BARQ, "1234")
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet()))
            val ref = c.dashboard.settingsRegistryWorkflow.addCard(BARQ, "4321", null, cardConfig)
            val card = requireNotNull(c.storage.cardRegistryRepository.get(ref))
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.purchase", PatternOperation.PURCHASE,
                null, purchase, null, emptySet(), cardId = card.id))
            c.storage.accountRegistryRepository.setOwnership(AccountReference(Bank(BARQ), "1234"), OwnershipStatus.EXTERNAL)
            c.storage.cardRegistryRepository.setOwnership(ref, OwnershipStatus.EXTERNAL)
            c.sms.processRawSmsUseCase.ingest(sms("after-account", incoming))
            c.sms.processRawSmsUseCase.ingest(sms("after-card", purchase))
            assertTrue(c.storage.financialTransactionRepository.listAll().isEmpty())
        }
    }

    @Test fun linkingLaterKeepsMessagesThatNameTheirOwnAccountPostingAndPairing() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val named = "حوالة واردة داخلية\n100.00 SAR\nحساب المرسل: **5555\nلحساب: **1111\n2026-10-02 22:16"
            w.confirmPatternAccount(BARQ, "1111")
            c.sms.processRawSmsUseCase.ingest(sms("before-link", named))
            val posted = requireNotNull(c.storage.parsedEventRepository.findByRawSmsId("before-link"))
            assertEquals(ParseStatus.SUCCESS, posted.event.parseStatus)
            val account = w.confirmPatternAccount(BARQ, "1234")
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet()))
            val policy = com.baraa.masroof.application.interpretation.PatternInterpretationWritePolicy(
                c.storage.messagePatternStore, c.storage.accountRegistryRepository, c.storage.cardRegistryRepository)
            assertTrue("a leg posted before the link still pairs", policy.isCurrent(posted, posted = true))
            // The approval summary shows where an example really posts, not only the chosen link.
            val preview = w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, named, null, emptySet())
            assertEquals("1111", preview.accountLast4)
            assertEquals("1234", w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet()).accountLast4)
            c.sms.processRawSmsUseCase.ingest(sms("after-link", named.replace("100.00", "70.00")))
            assertEquals(AccountReference(Bank(BARQ), "1111"),
                c.storage.parsedEventRepository.findByRawSmsId("after-link")!!.event.destinationAccountRef)
        }
    }

    @Test fun aTransferThatOnlyLacksItsAccountLinkOffersTheLinkInPlaceOfAnActionThatWouldFail() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            c.sms.processRawSmsUseCase.ingest(sms("in", incoming))
            c.sms.processRawSmsUseCase.ingest(sms("no-amount", incoming.replace("100.00 SAR\n", "")))
            val reviewId = c.storage.reviewRepository.findByRawSmsId("in")!!.id
            val refused = c.review.reviewWorkflowService.resolveTransferAsExternal(reviewId,
                com.baraa.masroof.application.review.ExternalTransferDirection.INCOMING)
            assertEquals(com.baraa.masroof.application.review.ReviewWorkflowResult.Rejected("missing_destination"), refused)
            detail(c, "in").let {
                assertFalse(it.showExternalTransferAction)
                assertEquals("barq.transfer-in", it.approvalPatternId)
            }
            // A message that is incomplete for another reason is not one the link would complete.
            assertNull(detail(c, "no-amount").approvalPatternId)
            val account = w.confirmPatternAccount(BARQ, "1234")
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet()))
            assertNull(detail(c, "in").approvalPatternId)
        }
    }

    @Test fun messagesThatOnlyLackTheLinkAreCountedAndOfferedAsExamplesButPostOnlyAfterApproval() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            c.sms.processRawSmsUseCase.ingest(sms("first", incoming))
            c.sms.processRawSmsUseCase.ingest(sms("second", incoming.replace("100.00", "40.00")))
            c.sms.processRawSmsUseCase.ingest(sms("no-amount", incoming.replace("100.00 SAR\n", "")))
            val generation = w.catalog().generation
            assertEquals(2, w.previewPending(BARQ, generation).approvableCount("barq.transfer-in"))
            val examples = w.approvalExamples(BARQ, generation, "barq.transfer-in")
            assertEquals(setOf(incoming, incoming.replace("100.00", "40.00")), examples.map { it.body }.toSet())

            assertEquals(0, w.applyPending(BARQ, generation).processed)
            assertTrue(c.storage.financialTransactionRepository.listAll().isEmpty())

            val account = w.confirmPatternAccount(BARQ, "1234")
            w.saveFinancial(w.previewFinancial(generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, examples.first().body, null, emptySet()))
            assertTrue(c.storage.financialTransactionRepository.listAll().isEmpty())
            val approved = w.catalog().generation
            assertEquals(2, w.previewPending(BARQ, approved).matchingCount("barq.transfer-in"))
            assertEquals(2, w.applyPending(BARQ, approved, patternId = "barq.transfer-in").posted)
        }
    }

    @Test fun aTaughtPatternThatOverlapsAnActiveOneIsNotSwitchedOnOrRestored() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val (first, second) = approvedTwins(w)
            val refused = suspend { step: suspend (Long) -> Unit ->
                val before = w.load()
                val problem = runCatching { step(before.generation) }.exceptionOrNull() as? PatternApprovalException
                assertEquals(PatternApprovalProblem.PATTERN_CONFLICT, problem?.problem)
                assertEquals(before, w.load())
            }
            w.setEnabled(w.load().generation, BARQ, first, true)
            refused { w.setEnabled(it, BARQ, second, true) }
            // Revision 2 is the approved one that was on.
            refused { w.restoreRevision(it, BARQ, second, 2) }
            // Off or without approval it cannot stop a message, and once the other is off nothing overlaps.
            w.restoreRevision(w.load().generation, BARQ, second, 3)
            w.setEnabled(w.load().generation, BARQ, first, false)
            w.setEnabled(w.load().generation, BARQ, second, true)
            assertEquals(listOf(second), w.load().banks.single { it.bankId == BARQ }.currentPatterns
                .filter { it.id in listOf(first, second) && it.enabled }.map { it.id })
        }
    }

    @Test fun approvingAPatternThatOverlapsAnActiveOneIsRefused() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount(BARQ, "1234")
            // The numbered layout reads only digits where the named one reads any text, so the message below fits one of them.
            val numbered = unusual.replace("TEST PERSON", "5555")
            for ((id, field, body) in listOf(Triple("numbered", "reference" to "5555", numbered), Triple("named", "counterparty" to "TEST PERSON", unusual)))
                w.storeTaughtPattern(BARQ, "barq app", PatternOperation.TRANSFER_OUT, body,
                    listOf("amount" to "250.00 SAR", field, "occurred_at" to "2026-09-26 16:44"), id)
            suspend fun check(id: String, body: String) = w.previewFinancial(w.load().generation, BARQ, id, PatternOperation.TRANSFER_OUT,
                account.id, body, null, emptySet())
            w.saveFinancial(check("numbered", numbered))
            val preview = check("named", unusual)
            val before = w.load()
            val refused = runCatching { w.saveFinancial(preview) }.exceptionOrNull() as? PatternApprovalException
            assertEquals(PatternApprovalProblem.PATTERN_CONFLICT, refused?.problem)
            assertEquals(before, w.load())
        }
    }

    @Test fun choosingTheCurrencyFromTheMessageClearsTheOneApprovedBefore() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val account = w.confirmPatternAccount(BARQ, "1234")
            val bare = unusual.replace("250.00 SAR", "250.00")
            w.storeTaughtPattern(BARQ, "barq app", PatternOperation.TRANSFER_OUT, bare,
                listOf("amount" to "250.00", "counterparty" to "TEST PERSON", "occurred_at" to "2026-09-26 16:44"), "bare")
            suspend fun check(currency: com.baraa.masroof.core.money.Currency?) = w.previewFinancial(w.load().generation, BARQ, "bare",
                PatternOperation.TRANSFER_OUT, account.id, bare, null, emptySet(), currency)
            w.saveFinancial(check(com.baraa.masroof.core.money.Currency.SAR))
            val problem = runCatching { check(null) }.exceptionOrNull() as? PatternApprovalException
            assertEquals(PatternApprovalProblem.CURRENCY_REQUIRED, problem?.problem)
        }
    }

    @Test fun theMessageAnApprovalWasOpenedFromIsItsFirstExample() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            repeat(12) { c.sms.processRawSmsUseCase.ingest(sms("wait-$it", incoming.replace("100.00", "${it + 1}.00"))) }
            val generation = w.catalog().generation
            val listed = w.approvalExamples(BARQ, generation, "barq.transfer-in").map { it.reviewId }
            val opened = c.storage.reviewRepository.listRequired().map { it.id }.first { it !in listed }
            val examples = w.approvalExamples(BARQ, generation, "barq.transfer-in", opened).map { it.reviewId }
            assertEquals(listOf(opened) + listed.take(9), examples)
        }
    }

    @Test fun aReviewStoppedByTwoOverlappingPatternsSaysSo() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            val twins = approvedTwins(w)
            // An earlier version could leave both on.
            val bank = w.load().banks.single { it.bankId == BARQ }
            w.saveBank(w.load().generation, bank.copy(patterns = bank.currentPatterns.filter { it.id in twins.toList() }
                .map { it.copy(revision = it.revision + 1, enabled = true) }))
            c.sms.processRawSmsUseCase.ingest(sms("stopped", unusual))
            val stopped = detail(c, "stopped")
            assertEquals(ReviewReasonLabels.PATTERN_CONFLICT, stopped.reasonLabels.first())
            assertNull(stopped.approvalPatternId)
            c.sms.processRawSmsUseCase.ingest(sms("unknown", "رسالة بصياغة جديدة\n100.00 SAR"))
            assertFalse(ReviewReasonLabels.PATTERN_CONFLICT in detail(c, "unknown").reasonLabels)
        }
    }

    /** Two patterns taught before for the same wording, both approved and off. */
    private suspend fun approvedTwins(w: MessagePatternsWorkflow): Pair<String, String> {
        val account = w.confirmPatternAccount(BARQ, "1234")
        val ids = listOf("twin-first", "twin-second").onEach { id ->
            w.storeTaughtPattern(BARQ, "barq app", PatternOperation.TRANSFER_OUT, unusual,
                listOf("amount" to "250.00 SAR", "counterparty" to "TEST PERSON", "occurred_at" to "2026-09-26 16:44"), id)
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, id, PatternOperation.TRANSFER_OUT, account.id, unusual, null, emptySet()))
            w.setEnabled(w.catalog().generation, BARQ, id, false)
        }
        return ids[0] to ids[1]
    }

    private suspend fun detail(c: AppContainer, rawSmsId: String): com.baraa.masroof.presentation.review.ReviewDetailUi {
        val loader = com.baraa.masroof.application.review.ReviewDetailLoader(c.review.reviewWorkflowService, c.storage.rawSmsRepository,
            c.review.effectiveParsedEventProvider, c.storage.userDecisionRepository, provenance = { null })
        return com.baraa.masroof.presentation.review.ReviewPresentationMapper(c.review.reviewWorkflowService, c.review.reviewOwnershipWorkflow,
            emptyList(), c.storage.appLocaleRepository, java.time.ZoneOffset.UTC, c.patterns.messagePatternsWorkflow::reviewPatternState)
            .toDetailUi(requireNotNull(loader.loadDetail(c.storage.reviewRepository.findByRawSmsId(rawSmsId)!!.id)), emptyList())
    }

    private lateinit var context: com.baraa.masroof.testsupport.TestStorageContext
    /** Leaving the patterns screen cancels its scope; an apply that started must still post what it reparsed. */
    @Test fun applyPendingFinishesWhenTheCallerIsCancelled() = runBlocking {
        fixture { c ->
            val w = c.patterns.messagePatternsWorkflow
            c.sms.processRawSmsUseCase.ingest(sms("pending", incoming))
            val account = w.confirmPatternAccount(BARQ, "1234")
            w.saveFinancial(w.previewFinancial(w.catalog().generation, BARQ, "barq.transfer-in", PatternOperation.TRANSFER_IN,
                account.id, incoming, null, emptySet()))
            val generation = w.catalog().generation

            val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { w.applyPending(BARQ, generation) }
            job.cancel()
            job.join()

            assertEquals(1, c.storage.financialTransactionRepository.listAll().size)
        }
    }

    private suspend fun fixture(block: suspend (AppContainer) -> Unit) {
        context = uniqueStorageContext("bundled")
        withAppContainer(context, block = block)
    }
    private fun sms(id: String, body: String) = RawSms(id, "barq app", body, Instant.parse("2026-10-15T10:00:00Z"), id, SmsBodyHasher.sha256Hex(body))

    private companion object { const val BARQ = "BANK_BARQ" }
}
