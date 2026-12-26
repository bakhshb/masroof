package com.baraa.masroof.application.interpretation

import com.baraa.masroof.testsupport.putPatterns
import com.baraa.masroof.testsupport.saveCorrection
import com.baraa.masroof.testsupport.correction
import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.review.EffectiveParsedEventProvider
import com.baraa.masroof.bank.InterpretationDraftMapper
import com.baraa.masroof.data.patterns.MessagePatternStore
import com.baraa.masroof.data.repository.*
import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.repository.FinancialTransactionSaveResult
import com.baraa.masroof.engine.bank.*
import com.baraa.masroof.engine.bank.patterns.*
import com.baraa.masroof.finance.value.BankId
import com.baraa.masroof.finance.value.Currency
import com.baraa.masroof.parsing.model.ParseResult
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import com.baraa.masroof.sms.hash.SmsBodyHasher
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.baraa.masroof.testsupport.withPatternDatabase
import com.baraa.masroof.testsupport.writePatternRow
import java.time.Instant
import com.baraa.masroof.testsupport.StubAccountRegistryRepository
import com.baraa.masroof.testsupport.NoOpCardRegistryRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AutomaticPatternWriteGuardTest {
    @Test fun rolePatternStampIsCheckedAndInvalidatedByDisableOrSameGenerationRestore() = runBlocking {
        withPatternDatabase { db ->
            val store = MessagePatternStore(db)
            val definition = com.baraa.masroof.engine.bank.rules.AlJaziraRuleProfile.current()
                .asMessagePatterns("BANK_ALJAZIRA", listOf("AlJazira"))
            val snapshot = store.saveBank(0, definition)
            val input = MessageInput("role-guard", "AlJazira", "Purchase\nAmount:10 SAR\nCard:1234", Instant.parse("2026-10-15T10:00:00Z"), true)
            val result = InterpretationDraftMapper().map(input,
                PatternFactInterpreter(snapshot).interpretRouted(input, BankId(definition.bankId)), Bank.BANK_ALJAZIRA) as ParseResult.Success
            val record = ParsedEventRecord(result.event, result.details)
            val policy = policyOver(store)
            assertTrue(PatternInterpretationWritePolicy.isPatternDerived(record))
            assertTrue(policy.isCurrent(record))
            val purchase = definition.patterns.single { it.id == "bank.purchase" }
            val changed = snapshot.copy(banks = listOf(definition.copy(patterns = definition.patterns.map {
                if (it.id == purchase.id) it.copy(revision = 2, enabled = false) else it
            })))
            // A restore replaces the file under a store that retires with it; the restarted app opens its own.
            db.putPatterns(com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.encode(changed))
            assertFalse(policyOver(MessagePatternStore(db)).isCurrent(record))
            db.putPatterns(com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.encode(snapshot))
            assertTrue(policyOver(MessagePatternStore(db)).isCurrent(record))
            // A posted leg survives an unrelated save or a new enabled revision, but not a disable.
            val next = store.saveBank(snapshot.generation, definition.copy(patterns = listOf(purchase.copy(revision = 2))))
            assertFalse(policy.isCurrent(record))
            assertTrue(policy.isCurrent(record, posted = true))
            store.saveBank(next.generation, definition.copy(patterns = listOf(purchase.copy(revision = 3, enabled = false))))
            assertFalse(policy.isCurrent(record))
            assertFalse(policy.isCurrent(record, posted = true))
        }
    }

    private val bank = BankId("BANK_STC")
    private val body = "Purchase\nAmount:10SAR\nCard:4321"
    private val input = MessageInput("pattern-sms", "BANK", body, Instant.parse("2026-10-15T10:00:00Z"), true)
    private val pattern = SavedMessagePattern.fromChoices("purchase", bank.value, input.sender, "PURCHASE", body,
        listOf(FieldChoice("amount", 16, 21), FieldChoice("card", 27, 31)))
        .copy(factContract = PatternFactContract(MessageFamily.PURCHASE, MoneyDirection.OUTGOING, cardBank = bank))

    private lateinit var fixtureDatabase: MasroofDatabase

    /** The store the guard reads; a restore test replaces it, as the restart after a restore does. */
    private lateinit var openStore: MessagePatternStore

    private fun policyOver(store: MessagePatternStore) =
        PatternInterpretationWritePolicy(store, accounts = StubAccountRegistryRepository(), cards = NoOpCardRegistryRepository())

    private fun restorePatterns(write: MasroofDatabase.() -> Unit) {
        fixtureDatabase.write()
        openStore = MessagePatternStore(fixtureDatabase)
    }

    private suspend fun withFixture(block: suspend (MessagePatternStore, DatabaseAccessGate, ParsedEventRecord,
        AutomaticInterpretationWriteGuard, EffectiveParsedEventProvider, MasroofDatabase) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java).allowMainThreadQueries().build()
        try {
            // The guard reads the patterns inside its own financial transaction, on the same database.
            val store = MessagePatternStore(db)
            fixtureDatabase = db
            openStore = store
            val gate = DatabaseAccessGate()
            store.saveBank(0, BankMessagePatterns(bank.value, listOf(input.sender), patterns = listOf(pattern)))
            val raws = RoomRawSmsRepository(db.rawSmsDao())
            val parsed = RoomParsedEventRepository(db.parsedEventDao())
            raws.insertIfAbsent(RawSms(id = input.evidenceId, sender = input.sender, body = body,
                bodyHash = SmsBodyHasher.sha256Hex(body), receivedAt = input.receivedAt, deviceMessageId = null))
            val result = InterpretationDraftMapper().map(input, PatternFactInterpreter(store.load()).interpretRouted(input, bank), Bank(bank.value)) as ParseResult.Success
            parsed.save(result.event, result.details)
            val decisions = com.baraa.masroof.data.repository.RoomUserDecisionRepository(db)
            val effective = EffectiveParsedEventProvider(parsed, decisions)
            val guard = AutomaticInterpretationWriteGuard(effective, RoomReviewRepository(db.reviewItemDao()), decisions,
                RoomFinancialTransactionRepository(db.financialTransactionDao(), db.parsedEventDao()), { true },
                { work -> gate.withAccess { db.withTransaction { work() } } },
                patternsCurrent = { record, posted -> check(db.inTransaction()); policyOver(openStore).isCurrent(record, posted) })
            block(store, gate, requireNotNull(effective.findEffectiveByRawSmsId(input.evidenceId)), guard, effective, db)
        } finally { db.close() }
    }

    @Test fun currentProvenanceSurvivesRoomAndAllowsTheGuardedWrite() = runBlocking {
        withFixture { _, _, record, guard, _, _ ->
            var wrote = false
            assertEquals(FinancialTransactionSaveResult.Saved, guard.write(listOf(record)) { wrote = true; FinancialTransactionSaveResult.Saved })
            assertTrue(wrote)
        }
    }

    @Test fun disablingAndRestoringPatternsInvalidatesOldEvidenceWithoutChangingTheStoredEvent() = runBlocking {
        withFixture { store, gate, record, guard, effective, _ ->
            val bank = store.load().banks.single()
            for (revision in 2..3) {
                gate.withRestore { store.saveBank((revision - 1).toLong(), bank.copy(patterns = listOf(pattern.copy(revision = revision, enabled = revision == 3)))) }
                var wrote = false
                assertTrue(guard.write(listOf(record)) { wrote = true; FinancialTransactionSaveResult.Saved } is FinancialTransactionSaveResult.Conflict)
                assertFalse(wrote)
                assertEquals(record, effective.findEffectiveByRawSmsId(input.evidenceId))
            }
        }
    }

    @Test fun restoreWithTheSameGenerationAndCorruptConfigurationBothFailClosed() = runBlocking {
        withFixture { store, gate, record, guard, _, _ ->
            val saved = store.load()
            val changed = saved.copy(banks = saved.banks.map { it.copy(patterns = listOf(pattern.copy(
                factContract = pattern.factContract!!.copy(currency = Currency.USD)))) })
            gate.withRestore { restorePatterns { putPatterns(com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.encode(changed)) } }
            var wrote = false
            assertTrue(guard.write(listOf(record)) { wrote = true; FinancialTransactionSaveResult.Saved } is FinancialTransactionSaveResult.Conflict)
            gate.withRestore { restorePatterns { writePatternRow("{broken") } }
            assertTrue(guard.write(listOf(record)) { wrote = true; FinancialTransactionSaveResult.Saved } is FinancialTransactionSaveResult.Conflict)
            assertFalse(wrote)
        }
    }

    @Test fun configurationEditsWaitUntilTheFinancialTransactionHasFinished() = runBlocking {
        withFixture { store, gate, record, guard, _, _ ->
            val attempted = CompletableDeferred<Unit>()
            var edit: Deferred<Unit>? = null
            assertEquals(FinancialTransactionSaveResult.Saved, guard.write(listOf(record)) {
                edit = async(Dispatchers.Default) {
                    attempted.complete(Unit)
                    gate.withRestore { store.saveBank(1, store.load().banks.single().copy(patterns = listOf(pattern.copy(revision = 2, enabled = false)))) }
                }
                attempted.await()
                assertFalse(edit.isCompleted)
                assertTrue(store.load().banks.single().currentPatterns.single().enabled)
                FinancialTransactionSaveResult.Saved
            })
            withTimeout(5_000) { edit!!.await() }
            assertFalse(store.load().banks.single().currentPatterns.single().enabled)
        }
    }

    @Test fun explicitFinancialCorrectionsRetainAuthorityWhileMerchantEditsDoNot() = runBlocking {
        withFixture { store, gate, _, guard, effective, db ->
            gate.withRestore { store.saveBank(1, store.load().banks.single().copy(patterns = listOf(pattern.copy(revision = 2, enabled = false)))) }
            db.saveCorrection(correction(input.evidenceId,
                null, null, "Edited merchant", null, Instant.parse("2026-10-16T00:00:00Z")))
            val merchantOnly = requireNotNull(effective.findEffectiveByRawSmsId(input.evidenceId))
            var wrote = false
            assertTrue(guard.write(listOf(merchantOnly)) { wrote = true; FinancialTransactionSaveResult.Saved } is FinancialTransactionSaveResult.Conflict)
            assertFalse(wrote)
            db.saveCorrection(correction(input.evidenceId,
                null, com.baraa.masroof.core.money.Money.of("15", com.baraa.masroof.core.money.Currency.SAR),
                null, null, Instant.parse("2026-10-16T00:01:00Z")))
            val confirmed = requireNotNull(effective.findEffectiveByRawSmsId(input.evidenceId))
            assertEquals(FinancialTransactionSaveResult.Saved, guard.write(listOf(confirmed)) { wrote = true; FinancialTransactionSaveResult.Saved })
            assertTrue(wrote)
            // An older assembly still fails after the manual correction.
            assertTrue(guard.write(listOf(merchantOnly)) { fail("Stale evidence wrote"); FinancialTransactionSaveResult.Saved } is FinancialTransactionSaveResult.Conflict)
        }
    }
}
