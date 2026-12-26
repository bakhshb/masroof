package com.baraa.masroof.domain.ownership

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.data.repository.RoomAccountRegistryRepository
import com.baraa.masroof.data.repository.RoomCardRegistryRepository
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.repository.NoOpLoanRegistryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AccountCardRegistryTest {

    private lateinit var db: MasroofDatabase
    private lateinit var accounts: RoomAccountRegistryRepository
    private lateinit var cards: RoomCardRegistryRepository
    private lateinit var confirmation: OwnershipConfirmationService

    private val alj3401 = AccountReference(Bank.BANK_ALJAZIRA, "3401")
    private val d3603401 = AccountReference(Bank("D360"), "3401")
    private val card7384 = CardReference(Bank.BANK_ALJAZIRA, "7384")
    private val d360Card7384 = CardReference(Bank("D360"), "7384")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        accounts = RoomAccountRegistryRepository.from(db)
        cards = RoomCardRegistryRepository.from(db)
        confirmation = OwnershipConfirmationService(accounts, cards, NoOpLoanRegistryRepository)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun accountObserve_createsUnknownCandidate() = runBlocking {
        accounts.observe(alj3401, "sms-1")
        val entry = accounts.get(alj3401)
        assertNotNull(entry)
        assertEquals(OwnershipStatus.UNKNOWN, entry!!.ownership)
        assertEquals("sms-1", entry.firstSeenRawSmsId)
        assertEquals("sms-1", entry.lastSeenRawSmsId)
    }

    @Test
    fun cardObserve_createsUnknownCandidate() = runBlocking {
        cards.observe(card7384, "sms-1")
        val entry = cards.get(card7384)
        assertNotNull(entry)
        assertEquals(OwnershipStatus.UNKNOWN, entry!!.ownership)
        assertEquals("sms-1", entry.firstSeenRawSmsId)
    }

    @Test
    fun accountBacklogRerun_ab_isGloballyIdempotent() = runBlocking {
        accounts.observe(alj3401, "sms-A")
        accounts.observe(alj3401, "sms-B")
        val afterFirst = accounts.get(alj3401)!!

        accounts.observe(alj3401, "sms-A")
        accounts.observe(alj3401, "sms-B")
        val afterSecond = accounts.get(alj3401)!!

        assertEquals(afterFirst, afterSecond)
        assertEquals("sms-A", afterSecond.firstSeenRawSmsId)
        assertEquals("sms-B", afterSecond.lastSeenRawSmsId)
        assertEquals(1, accounts.listAll().size)
    }

    @Test
    fun cardBacklogRerun_ab_isGloballyIdempotent() = runBlocking {
        cards.observe(card7384, "sms-A")
        cards.observe(card7384, "sms-B")
        val afterFirst = cards.get(card7384)!!

        cards.observe(card7384, "sms-A")
        cards.observe(card7384, "sms-B")
        val afterSecond = cards.get(card7384)!!

        assertEquals(afterFirst, afterSecond)
        assertEquals("sms-A", afterSecond.firstSeenRawSmsId)
        assertEquals("sms-B", afterSecond.lastSeenRawSmsId)
        assertEquals(1, cards.listAll().size)
    }

    @Test
    fun ownedSurvivesLaterObservation() = runBlocking {
        accounts.observe(alj3401, "sms-1")
        confirmation.confirmAccountOwned(alj3401)
        accounts.observe(alj3401, "sms-2")
        assertEquals(OwnershipStatus.OWNED, accounts.resolve(alj3401))
    }

    @Test
    fun externalSurvivesLaterObservation() = runBlocking {
        accounts.observe(alj3401, "sms-1")
        confirmation.markAccountExternal(alj3401)
        accounts.observe(alj3401, "sms-2")
        assertEquals(OwnershipStatus.EXTERNAL, accounts.resolve(alj3401))
    }

    @Test
    fun bankScopedIdentitiesRemainSeparate() = runBlocking {
        confirmation.confirmAccountOwned(alj3401)
        assertEquals(OwnershipStatus.OWNED, accounts.resolve(alj3401))
        assertEquals(OwnershipStatus.UNKNOWN, accounts.resolve(d3603401))
        assertNull(accounts.get(d3603401))
    }

    @Test
    fun sameLast4AcrossBanksRemainSeparate() = runBlocking {
        confirmation.confirmCardOwned(card7384)
        assertEquals(OwnershipStatus.OWNED, cards.resolve(card7384))
        assertEquals(OwnershipStatus.UNKNOWN, cards.resolve(d360Card7384))
    }

    @Test
    fun missingRegistryLookup_isUnknown() = runBlocking {
        assertEquals(OwnershipStatus.UNKNOWN, accounts.resolve(alj3401))
        assertEquals(OwnershipStatus.UNKNOWN, cards.resolve(card7384))
    }

    @Test
    fun bankUnknown_cannotBeConfirmedOwned() = runBlocking {
        val unknown = AccountReference(Bank.UNKNOWN, "6724")
        try {
            confirmation.confirmAccountOwned(unknown)
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertNull(accounts.get(unknown))
        assertEquals(OwnershipStatus.UNKNOWN, accounts.resolve(unknown))
        assertEquals(0, accounts.listAll().size)
    }

    @Test
    fun bankUnknown_observeDoesNotPersist() = runBlocking {
        accounts.observe(AccountReference(Bank.UNKNOWN, "0684"), "sms-x")
        assertEquals(0, accounts.listAll().size)
    }

    @Test
    fun concurrentAccountObservations_areSafe() = runBlocking {
        val jobs = (1..20).map { i ->
            async(Dispatchers.IO) {
                accounts.observe(alj3401, "sms-$i")
            }
        }
        jobs.awaitAll()
        assertEquals(1, accounts.listAll().size)
        assertEquals(OwnershipStatus.UNKNOWN, accounts.resolve(alj3401))
        assertNotNull(accounts.get(alj3401)!!.firstSeenRawSmsId)
    }

    @Test
    fun concurrentCardObservations_areSafe() = runBlocking {
        val jobs = (1..20).map { i ->
            async(Dispatchers.IO) {
                cards.observe(card7384, "sms-$i")
            }
        }
        jobs.awaitAll()
        assertEquals(1, cards.listAll().size)
        assertEquals(OwnershipStatus.UNKNOWN, cards.resolve(card7384))
    }

    @Test
    fun observationRacingConfirmOwned_preservesOwned() = runBlocking {
        val observeJobs = (1..30).map { i ->
            async(Dispatchers.IO) { accounts.observe(alj3401, "obs-$i") }
        }
        val confirmJob = async(Dispatchers.IO) {
            confirmation.confirmAccountOwned(alj3401)
        }
        (observeJobs + confirmJob).awaitAll()
        assertEquals(1, accounts.listAll().size)
        assertEquals(OwnershipStatus.OWNED, accounts.resolve(alj3401))
    }

    @Test
    fun observationRacingMarkExternal_preservesExternal() = runBlocking {
        val observeJobs = (1..30).map { i ->
            async(Dispatchers.IO) { accounts.observe(alj3401, "obs-$i") }
        }
        val externalJob = async(Dispatchers.IO) {
            confirmation.markAccountExternal(alj3401)
        }
        (observeJobs + externalJob).awaitAll()
        assertEquals(1, accounts.listAll().size)
        assertEquals(OwnershipStatus.EXTERNAL, accounts.resolve(alj3401))
    }

    @Test
    fun confirmationBeforeObservation_keepsOwnedAndPopulatesSeenMetadata() = runBlocking {
        confirmation.confirmAccountOwned(alj3401)
        val before = accounts.get(alj3401)!!
        assertEquals(OwnershipStatus.OWNED, before.ownership)
        assertNull(before.firstSeenRawSmsId)
        assertNull(before.lastSeenRawSmsId)

        accounts.observe(alj3401, "sms-later")
        val after = accounts.get(alj3401)!!
        assertEquals(OwnershipStatus.OWNED, after.ownership)
        assertEquals("sms-later", after.firstSeenRawSmsId)
        assertEquals("sms-later", after.lastSeenRawSmsId)
        assertEquals(1, accounts.listAll().size)
    }

    @Test
    fun cardConfirmationBeforeObservation_keepsOwnedAndPopulatesSeenMetadata() = runBlocking {
        confirmation.confirmCardOwned(card7384)
        val before = cards.get(card7384)!!
        assertEquals(OwnershipStatus.OWNED, before.ownership)
        assertNull(before.firstSeenRawSmsId)
        assertNull(before.lastSeenRawSmsId)

        cards.observe(card7384, "sms-card-later")
        val after = cards.get(card7384)!!
        assertEquals(OwnershipStatus.OWNED, after.ownership)
        assertEquals("sms-card-later", after.firstSeenRawSmsId)
        assertEquals("sms-card-later", after.lastSeenRawSmsId)
        assertEquals(1, cards.listAll().size)
    }
}
