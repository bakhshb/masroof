package com.baraa.masroof.application.patterns

import com.baraa.masroof.testsupport.storeTaughtPattern
import com.baraa.masroof.testsupport.withPatternDatabase
import com.baraa.masroof.data.patterns.MessagePatternStore
import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.data.room.DatabaseRestartRequiredException
import com.baraa.masroof.engine.bank.patterns.BankMessagePatterns
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baraa.masroof.testsupport.NoOpAppLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MessagePatternsWorkflowTest {
    @Test fun everyBundledBankKeepsTheUsersSendersAndYieldsAnOwnedSender() {
        for (file in listOf("BANK_ALJAZIRA", "BANK_SNB")) {
            val seed = com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec
                .decode(java.io.File("src/main/assets/bank-patterns/$file.patterns.json").readText()).banks.single()
            val edited = seed.copy(senders = listOf(seed.senders.first()))
            val installed = com.baraa.masroof.engine.bank.patterns.MessagePatternConfiguration(banks = listOf(edited))
            assertNull("$file: a removed bundled sender is not re-added", MessagePatternStore.installation(installed, seed))
            val other = com.baraa.masroof.engine.bank.patterns.MessagePatternConfiguration(
                banks = listOf(BankMessagePatterns("BANK_USER", listOf(seed.senders.first()))))
            assertNull("$file: a sender the user's bank owns blocks the bundled bank", MessagePatternStore.installation(other, seed))
        }
    }

    @Test fun approvedLinksSurviveRestartsAndTravelWithNewerBundledRules() {
        val text = java.io.File("src/main/assets/bank-patterns/BANK_BARQ.patterns.json").readText()
        fun bank(json: String) = com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.decode(json).banks.single()
        val seed = bank(text)
        val links = listOf(com.baraa.masroof.engine.bank.patterns.PatternAccountBinding(
            com.baraa.masroof.engine.bank.patterns.PatternAccountRole.DESTINATION, com.baraa.masroof.finance.value.BankId("BANK_BARQ"), "1234"))
        val approved = seed.copy(patterns = seed.patterns.map {
            if (it.id != "barq.transfer-in") it else it.copy(revision = 2, factContract = it.factContract!!.copy(version = 2, accountBindings = links))
        })
        val configuration = com.baraa.masroof.engine.bank.patterns.MessagePatternConfiguration(banks = listOf(approved))
        assertNull("Links alone are not a newer bundled rule", MessagePatternStore.installation(configuration, seed))
        val newer = bank(text.replace("\"incoming transfer\"", "\"incoming transfer v2\""))
        val upgraded = MessagePatternStore.installation(configuration, newer)!!.currentPatterns.single { it.id == "barq.transfer-in" }
        assertEquals(3, upgraded.revision)
        assertEquals(newer.patterns.single { it.id == "barq.transfer-in" }.roleProfile, upgraded.roleProfile)
        assertEquals(links, upgraded.factContract!!.accountBindings)
    }

    @Test fun aStoredAlJaziraRefundRuleWithoutReversalWordingGetsTheBundledRuleAndKeepsItsLinks() {
        val text = java.io.File("src/main/assets/bank-patterns/BANK_ALJAZIRA.patterns.json").readText()
        fun bank(json: String) = com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.decode(json).banks.single()
        val seed = bank(text)
        val old = bank(text.replace("                  \"عكس عملية شراء\",\n                  \"حوالة عكسية\",\n", ""))
        assertNotEquals("The old rule lacks the reversal wording", seed, old)
        val links = listOf(com.baraa.masroof.engine.bank.patterns.PatternAccountBinding(
            com.baraa.masroof.engine.bank.patterns.PatternAccountRole.CARD, com.baraa.masroof.finance.value.BankId("BANK_ALJAZIRA"), "7271"))
        val stored = old.copy(patterns = old.patterns.map {
            if (it.id != "bank.refund") it else it.copy(revision = 2, factContract = it.factContract!!.copy(version = 2, accountBindings = links))
        })
        val upgraded = MessagePatternStore.installation(
            com.baraa.masroof.engine.bank.patterns.MessagePatternConfiguration(banks = listOf(stored)), seed)!!
            .currentPatterns.single { it.id == "bank.refund" }
        assertEquals(seed.patterns.single { it.id == "bank.refund" }.roleProfile, upgraded.roleProfile)
        assertEquals(links, upgraded.factContract!!.accountBindings)
    }

    @Test fun aSenderThatDetectsAsAnotherBanksSenderCannotBeAdded() = runBlocking {
        withPatternDatabase { db ->
            val store = MessagePatternStore(db)
            store.saveBank(0, BankMessagePatterns("BANK_ALINMA", listOf("alinma"), "Alinma"))
            val workflow = MessagePatternsWorkflow(store, DatabaseAccessGate(), appLogService = NoOpAppLog)
            val generation = store.load().generation
            for (sender in listOf("ALINMA", "Al-inma", "Alinma-AD", "---")) {
                assertThrows(IllegalArgumentException::class.java) { runBlocking { workflow.addBank(generation, "Mine", sender) } }
            }
            workflow.addBank(generation, "Mine", "Alinma Pay")
            Unit
        }
    }

    @Test fun newerBundledRolesReachInstalledBanksUnlessTheUserDisabledThem() = runBlocking {
        withPatternDatabase { db ->
            val store = MessagePatternStore(db)
            val text = java.io.File("src/main/assets/bank-patterns/BANK_BARQ.patterns.json").readText()
            fun bank(json: String) = com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.decode(json).banks.single()
            val updated = bank(text)
            val old = bank(text.replace("\"incoming transfer\"", "\"incoming transfer v0\"").replace("\"outgoing transfer\"", "\"outgoing transfer v0\""))
            store.installMissingBanks(listOf(old))
            fun workflow() = MessagePatternsWorkflow(store, DatabaseAccessGate(), bundledBanks = listOf(updated), appLogService = NoOpAppLog)
            workflow().setEnabled(store.load().generation, "BANK_BARQ", "barq.transfer-out", false)
            val installed = workflow().load().banks.single().currentPatterns.associateBy { it.id }
            val seeds = updated.patterns.associateBy { it.id }
            assertEquals(seeds.getValue("barq.transfer-in"), installed.getValue("barq.transfer-in").copy(revision = 1))
            assertEquals(2, installed.getValue("barq.transfer-in").revision)
            assertNotEquals(seeds.getValue("barq.transfer-out").roleProfile, installed.getValue("barq.transfer-out").roleProfile)
            val generation = store.load().generation
            workflow().load()
            assertEquals("A current bank is not rewritten again", generation, store.load().generation)
            // Re-enabling hands the rule back to bundled updates.
            workflow().setEnabled(store.load().generation, "BANK_BARQ", "barq.transfer-out", true)
            assertEquals(seeds.getValue("barq.transfer-out").roleProfile,
                workflow().load().banks.single().currentPatterns.single { it.id == "barq.transfer-out" }.roleProfile)
            // Many releases keep one stored revision per role, far below the 128-revision bank limit.
            repeat(200) { release ->
                MessagePatternsWorkflow(store, DatabaseAccessGate(), bundledBanks = listOf(if (release % 2 == 0) old else updated), appLogService = NoOpAppLog).load()
            }
            assertEquals(1, store.load().banks.single().patterns.count { it.id == "barq.transfer-in" })
        }
    }

    @Test fun deletingABundledPatternDoesNotReinstallItOnCatalogLoadOrRestart() = runBlocking {
        withPatternDatabase { db ->
            val store = MessagePatternStore(db)
            val body = "Payment\nAmount:10SAR"
            val seed = com.baraa.masroof.engine.bank.patterns.SavedMessagePattern.fromChoices("bundled", "BANK_TEST", "Sender",
                "PURCHASE", body, listOf(com.baraa.masroof.engine.bank.patterns.FieldChoice("amount", 15, body.length)))
            val bank = BankMessagePatterns("BANK_TEST", listOf("Sender"), patterns = listOf(seed))
            fun workflow() = MessagePatternsWorkflow(store, DatabaseAccessGate(), bundledBanks = listOf(bank), appLogService = NoOpAppLog)
            val w = workflow()
            val installed = w.load()
            assertTrue(runCatching { w.deletePattern(installed.generation, bank.bankId, seed.id) }.isFailure)
            w.setEnabled(installed.generation, bank.bankId, seed.id, false)
            w.deletePattern(installed.generation + 1, bank.bankId, seed.id)
            val deleted = w.load()
            assertTrue(deleted.banks.single().patterns.isEmpty())
            assertEquals(setOf(seed.id), deleted.banks.single().deletedPatternIds)
            assertEquals(deleted, workflow().load())
            assertTrue(runCatching { w.restoreRevision(deleted.generation, bank.bankId, seed.id, 1) }.isFailure)
            assertEquals(deleted, w.load())
        }
    }

    @Test fun bankEditsKeepIdentityAndRejectCrossBankSendersWithoutChangingTheCatalog() = runBlocking {
        withPatternDatabase { db ->
            val workflow = MessagePatternsWorkflow(MessagePatternStore(db), DatabaseAccessGate(), appLogService = NoOpAppLog)
            workflow.addBank(0, "First bank", "FIRST", "FIRST_BANK")
            workflow.addBank(1, "Second bank", "SECOND", "SECOND_BANK")
            workflow.updateBank(2, "FIRST_BANK", "Renamed bank", listOf("FIRST", "FIRST_ALIAS"))
            val saved = workflow.catalog()
            assertEquals("Renamed bank", saved.banks.single { it.bankId == "FIRST_BANK" }.displayName)
            assertEquals(listOf("FIRST", "FIRST_ALIAS"), saved.banks.single { it.bankId == "FIRST_BANK" }.senders)
            assertTrue(runCatching { workflow.updateBank(3, "FIRST_BANK", "Conflict", listOf("SECOND")) }.isFailure)
            assertTrue(runCatching { workflow.addBank(3, "Duplicate", "FIRST_ALIAS") }.isFailure)
            assertEquals(saved, workflow.catalog())
        }
    }

    @Test fun aPatternTaughtBeforeStillReadsMessagesAndCanBeSwitchedOffRestoredAndDeleted() = runBlocking {
        withPatternDatabase { db ->
            val w = MessagePatternsWorkflow(MessagePatternStore(db), DatabaseAccessGate(), appLogService = NoOpAppLog)
            w.saveBank(0, BankMessagePatterns("STC", listOf("STC Bank")))
            val body = "Payment\nAmount:10SAR\nTo:SHOP"
            val id = w.storeTaughtPattern("STC", "STC Bank", PatternOperation.PURCHASE, body, listOf("amount" to "10SAR", "merchant" to "SHOP")).id
            suspend fun reads() = w.load().banks.single().currentPatterns.single()
                .preview("STC", "STC Bank", body.replace("10SAR", "250SAR"))?.fields?.get("amount")?.raw
            suspend fun generation() = w.load().generation
            assertNull(reads())
            w.setEnabled(generation(), "STC", id, true)
            assertEquals("250SAR", reads())
            w.setEnabled(generation(), "STC", id, false)
            assertNull(reads())
            w.restoreRevision(generation(), "STC", id, 2)
            assertEquals("250SAR", reads())
            assertEquals(listOf(1, 2, 3, 4), w.load().banks.single().patterns.map { it.revision })
            w.setEnabled(generation(), "STC", id, false)
            w.deletePattern(generation(), "STC", id)
            assertTrue(w.load().banks.single().patterns.isEmpty())
        }
    }

    @Test fun editsWaitForAdmittedFinancialWorkAndRetiredInstancesCannotEdit() = runBlocking {
        withPatternDatabase { db ->
            val store = MessagePatternStore(db)
            val gate = DatabaseAccessGate()
            val workflow = MessagePatternsWorkflow(store, gate, Dispatchers.Unconfined, appLogService = NoOpAppLog)
            val release = CompletableDeferred<Unit>()
            val reader = async(start = CoroutineStart.UNDISPATCHED) { gate.withAccess { release.await() } }
            val saving = async(start = CoroutineStart.UNDISPATCHED) {
                workflow.saveBank(0, BankMessagePatterns("STC", listOf("STC Bank")))
            }
            assertFalse(saving.isCompleted)
            assertEquals(0L, store.load().generation)
            release.complete(Unit)
            reader.await()
            assertEquals(1L, saving.await().generation)
            gate.retire()
            assertTrue(runCatching { workflow.saveBank(1, BankMessagePatterns("OTHER", listOf("Other"))) }
                .exceptionOrNull() is DatabaseRestartRequiredException)
            assertEquals(listOf("STC"), store.load().banks.map { it.bankId })
        }
    }
}
