package com.baraa.masroof.domain.ownership

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.data.repository.RoomAccountRegistryRepository
import com.baraa.masroof.data.repository.RoomCardRegistryRepository
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.repository.NoOpLoanRegistryRepository
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.BankNetworkType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.TransferOwnershipType
import com.baraa.masroof.domain.rules.TransferOwnershipResolver
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OwnershipResolverAndScenariosTest {

    private lateinit var db: MasroofDatabase
    private lateinit var accounts: RoomAccountRegistryRepository
    private lateinit var cards: RoomCardRegistryRepository
    private lateinit var resolver: OwnershipResolver
    private lateinit var confirmation: OwnershipConfirmationService

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        accounts = RoomAccountRegistryRepository.from(db)
        cards = RoomCardRegistryRepository.from(db)
        resolver = OwnershipResolver(accounts, cards, NoOpLoanRegistryRepository)
        confirmation = OwnershipConfirmationService(accounts, cards, NoOpLoanRegistryRepository)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun exactOwnedReference_resolvesOwned() = runBlocking {
        val ref = AccountReference(Bank.BANK_ALJAZIRA, "3401")
        confirmation.confirmAccountOwned(ref)
        assertEquals(OwnershipStatus.OWNED, resolver.resolveAccount(ref))
    }

    @Test
    fun parsedLast4_resolvesOwnedRegistryLongMasked() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "1234567890123401"))
        assertEquals(
            OwnershipStatus.OWNED,
            resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "3401")),
        )
    }

    @Test
    fun parsedLast4_unknownShortRow_prefersOwnedLongMask() = runBlocking {
        accounts.observe(AccountReference(Bank.BANK_ALJAZIRA, "3401"), "sms-transfer-out")
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "1234567890123401"))
        assertEquals(
            OwnershipStatus.OWNED,
            resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "3401")),
        )
    }

    @Test
    fun parsedLast4_ambiguousSuffix_staysUnknown() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "1234567890123401"))
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "98765432123401"))
        assertEquals(
            OwnershipStatus.UNKNOWN,
            resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "3401")),
        )
    }

    @Test
    fun exactExternalReference_resolvesExternal() = runBlocking {
        val ref = AccountReference(Bank.BANK_ALJAZIRA, "3401")
        confirmation.markAccountExternal(ref)
        assertEquals(OwnershipStatus.EXTERNAL, resolver.resolveAccount(ref))
    }

    @Test
    fun missingReference_resolvesUnknown() = runBlocking {
        assertEquals(
            OwnershipStatus.UNKNOWN,
            resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "9999")),
        )
    }

    @Test
    fun ownedAljazira_doesNotResolveUnknownBankSameDigits() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
        assertEquals(
            OwnershipStatus.UNKNOWN,
            resolver.resolveAccount(AccountReference(Bank.UNKNOWN, "3401")),
        )
    }

    @Test
    fun ownedAljazira_doesNotResolveD360SameDigits() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
        assertEquals(
            OwnershipStatus.UNKNOWN,
            resolver.resolveAccount(AccountReference(Bank("D360"), "3401")),
        )
    }

    @Test
    fun ownedD360_doesNotMakeUnknownSameDigitsOwned() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank("D360"), "6724"))
        assertEquals(
            OwnershipStatus.OWNED,
            resolver.resolveAccount(AccountReference(Bank("D360"), "6724")),
        )
        assertEquals(
            OwnershipStatus.UNKNOWN,
            resolver.resolveAccount(AccountReference(Bank.UNKNOWN, "6724")),
        )
        try {
            confirmation.confirmAccountOwned(AccountReference(Bank.UNKNOWN, "6724"))
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertEquals(1, accounts.listAll().size)
    }

    @Test
    fun scenarioA_ownAljaziraAccounts_ownedToOwned() = runBlocking {
        val a = AccountReference(Bank.BANK_ALJAZIRA, "3401")
        val b = AccountReference(Bank.BANK_ALJAZIRA, "3402")
        confirmation.confirmAccountOwned(a)
        confirmation.confirmAccountOwned(b)
        val source = resolver.resolveAccount(a)
        val dest = resolver.resolveAccount(b)
        assertEquals(OwnershipStatus.OWNED, source)
        assertEquals(OwnershipStatus.OWNED, dest)
        assertEquals(
            TransferOwnershipType.SELF_TRANSFER,
            TransferOwnershipResolver.resolve(source, dest),
        )
        assertNotEquals(BankNetworkType.INTRA_BANK, TransferOwnershipType.SELF_TRANSFER)
    }

    @Test
    fun scenarioB_wifeIntraBank_externalToOwned_notSelfTransfer() = runBlocking {
        val wife = AccountReference(Bank.BANK_ALJAZIRA, "wife1")
        val user = AccountReference(Bank.BANK_ALJAZIRA, "3401")
        confirmation.markAccountExternal(wife)
        confirmation.confirmAccountOwned(user)
        val source = resolver.resolveAccount(wife)
        val dest = resolver.resolveAccount(user)
        assertEquals(OwnershipStatus.EXTERNAL, source)
        assertEquals(OwnershipStatus.OWNED, dest)
        assertEquals(
            TransferOwnershipType.EXTERNAL_INCOMING,
            TransferOwnershipResolver.resolve(source, dest),
        )
        assertNotEquals(
            TransferOwnershipType.SELF_TRANSFER,
            TransferOwnershipResolver.resolve(source, dest),
        )
    }

    @Test
    fun scenarioC_aljaziraToD360ViaUnknownDestination_staysUnknown() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
        confirmation.confirmAccountOwned(AccountReference(Bank("D360"), "6724"))
        val source = resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
        val dest = resolver.resolveAccount(AccountReference(Bank.UNKNOWN, "6724"))
        assertEquals(OwnershipStatus.OWNED, source)
        assertEquals(OwnershipStatus.UNKNOWN, dest)
        assertEquals(
            TransferOwnershipType.UNKNOWN,
            TransferOwnershipResolver.resolve(source, dest),
        )
    }

    @Test
    fun scenarioD_externalRecipientStaysUnknownBank_unresolved() = runBlocking {
        val sourceRef = AccountReference(Bank.BANK_ALJAZIRA, "3401")
        val destRef = AccountReference(Bank.UNKNOWN, "0684")
        confirmation.confirmAccountOwned(sourceRef)
        // Bank.UNKNOWN must not become a durable EXTERNAL/OWNED registry identity
        val source = resolver.resolveAccount(sourceRef)
        val dest = resolver.resolveAccount(destRef)
        assertEquals(OwnershipStatus.OWNED, source)
        assertEquals(OwnershipStatus.UNKNOWN, dest)
        assertEquals(
            TransferOwnershipType.UNKNOWN,
            TransferOwnershipResolver.resolve(source, dest),
        )
        assertEquals(1, accounts.listAll().size)
    }

    @Test
    fun scenarioE_sameLast4DifferentBanks() = runBlocking {
        confirmation.confirmAccountOwned(AccountReference(Bank.BANK_ALJAZIRA, "3401"))
        assertEquals(
            OwnershipStatus.OWNED,
            resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "3401")),
        )
        assertEquals(
            OwnershipStatus.UNKNOWN,
            resolver.resolveAccount(AccountReference(Bank("D360"), "3401")),
        )
    }

    @Test
    fun p2Integration_unknownCombinations() = runBlocking {
        assertEquals(
            TransferOwnershipType.UNKNOWN,
            TransferOwnershipResolver.resolve(
                resolver.resolveAccount(AccountReference(Bank.BANK_ALJAZIRA, "1")),
                OwnershipStatus.OWNED,
            ),
        )
    }
}
