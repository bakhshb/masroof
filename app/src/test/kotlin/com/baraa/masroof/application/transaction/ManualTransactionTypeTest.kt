package com.baraa.masroof.application.transaction

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.review.ReviewWorkflowResult
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.data.repository.RoomFinancialTransactionRepository
import com.baraa.masroof.data.repository.RoomLoanRegistryRepository
import com.baraa.masroof.data.repository.RoomParsedEventRepository
import com.baraa.masroof.data.repository.RoomRawSmsRepository
import com.baraa.masroof.data.repository.RoomReviewRepository
import com.baraa.masroof.data.repository.RoomTransactionReclassificationRepository
import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.AccountReference
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.LoanReference
import com.baraa.masroof.domain.model.LoanType
import com.baraa.masroof.domain.model.MessageFamily
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.repository.LoanRegistryRepository
import com.baraa.masroof.parsing.model.CardSmsChannel
import com.baraa.masroof.parsing.model.ParsedEventDetails
import com.baraa.masroof.sms.hash.SmsBodyHasher
import com.baraa.masroof.sms.time.InstantClock
import com.baraa.masroof.testsupport.NoOpAppLog
import com.baraa.masroof.testsupport.RoomReviewWiring
import com.baraa.masroof.testsupport.event
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** The type the user picks means the same movement from the review screen and from the transaction screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ManualTransactionTypeTest {
    private val at = Instant.parse("2026-08-11T12:00:00Z")
    private val source = AccountReference(Bank.BANK_ALJAZIRA, "3001")
    private val destination = AccountReference(Bank.BANK_ALJAZIRA, "3002")
    private val card = CardReference(Bank.BANK_ALJAZIRA, "7271")
    private lateinit var db: MasroofDatabase
    private lateinit var transactions: RoomFinancialTransactionRepository
    private lateinit var wiring: RoomReviewWiring
    private var messages = 0

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), MasroofDatabase::class.java)
            .allowMainThreadQueries().build()
        transactions = RoomFinancialTransactionRepository(db.financialTransactionDao(), db.parsedEventDao())
        wiring = RoomReviewWiring(db, InstantClock { at })
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun aTypeTakesTheMoneyFromAndToTheSamePlacesOnBothScreens() = runBlocking {
        val from = "account:BANK_ALJAZIRA:3001"
        val to = "account:BANK_ALJAZIRA:3002"
        val onCard = "card:BANK_ALJAZIRA:7271"
        val expected = mapOf(
            FinancialTransactionType.EXPENSE to "$onCard > null",
            FinancialTransactionType.INCOME to "null > $to",
            FinancialTransactionType.CREDIT_CARD_PAYMENT to "$from > $onCard",
            FinancialTransactionType.REFUND to "null > $to",
            FinancialTransactionType.CASH_WITHDRAWAL to "$from > null",
            FinancialTransactionType.BILL_PAYMENT to "$from > null",
            FinancialTransactionType.FEE to "$from > null",
        )
        for ((type, movement) in expected) {
            assertEquals("$type", movement to movement, chosenOnBothScreens(type, source, destination, card))
        }
    }

    /** Refused on both screens, so nothing is posted and the loan is not marked his. */
    @Test
    fun aLoanRepaymentNeedsAnAccountOfHisToTakeTheMoneyFrom() = runBlocking {
        val loan = LoanReference(Bank.BANK_ALJAZIRA, LoanType.PERSONAL)
        val details = ParsedEventDetails(loanType = LoanType.PERSONAL)
        wiring.confirmation.confirmAccountOwned(destination)

        assertEquals("loan_missing_source" to "loan_missing_source",
            chosenOnBothScreens(FinancialTransactionType.LOAN_REPAYMENT, details = details))
        assertEquals("loan_source_not_owned" to "loan_source_not_owned",
            chosenOnBothScreens(FinancialTransactionType.LOAN_REPAYMENT, source, details = details))
        assertEquals(OwnershipStatus.UNKNOWN, wiring.resolver.resolveLoan(loan))

        val movement = "account:BANK_ALJAZIRA:3002 > loan:BANK_ALJAZIRA:PERSONAL"
        assertEquals(movement to movement,
            chosenOnBothScreens(FinancialTransactionType.LOAN_REPAYMENT, destination, details = details))
        assertEquals(OwnershipStatus.OWNED, wiring.resolver.resolveLoan(loan))
    }

    @Test
    fun aSavedLoanRepaymentIsNotReportedAsFailedWhenMarkingTheLoanFails() = runBlocking {
        val stored = RoomLoanRegistryRepository.from(db)
        wiring = RoomReviewWiring(db, InstantClock { at }, loans = object : LoanRegistryRepository by stored {
            override suspend fun setOwnership(reference: LoanReference, status: OwnershipStatus) = error("registry unavailable")
        })
        wiring.confirmation.confirmAccountOwned(source)
        val movement = "account:BANK_ALJAZIRA:3001 > loan:BANK_ALJAZIRA:PERSONAL"
        assertEquals(movement to movement, chosenOnBothScreens(FinancialTransactionType.LOAN_REPAYMENT, source,
            details = ParsedEventDetails(loanType = LoanType.PERSONAL)))
    }

    /** Mada spending leaves the account, so without an account in the message the row keeps no container, as before. */
    @Test
    fun aCreditPurchaseTurnedIntoAFeeOrABillStaysOnItsCard() = runBlocking {
        for (type in listOf(FinancialTransactionType.FEE, FinancialTransactionType.BILL_PAYMENT)) {
            val onCard = "card:BANK_ALJAZIRA:7271 > null"
            // A message that does not say which kind of card keeps it too, as the purchase it was did.
            for (channel in listOf(CardSmsChannel.CREDIT, null)) {
                assertEquals("$type $channel", onCard to onCard,
                    chosenOnBothScreens(type, card = card, details = ParsedEventDetails(cardSmsChannel = channel)))
            }
            assertEquals("$type", "null > null" to "null > null",
                chosenOnBothScreens(type, card = card, details = ParsedEventDetails(cardSmsChannel = CardSmsChannel.DEBIT)))
        }
    }

    /** What each screen stored for [type] (review, then the transaction screen), or the reason it refused. */
    private suspend fun chosenOnBothScreens(
        type: FinancialTransactionType,
        source: AccountReference? = null,
        destination: AccountReference? = null,
        card: CardReference? = null,
        details: ParsedEventDetails = ParsedEventDetails(),
    ): Pair<String, String> {
        val key = "${++messages}"
        suspend fun message(id: String) = event(id = "pe-$id", rawSmsId = id, family = MessageFamily.UNKNOWN,
            amount = Money.of("80.00", Currency.SAR), source = source, destination = destination, card = card).also {
            RoomRawSmsRepository(db.rawSmsDao()).insertIfAbsent(
                RawSms(id, "AlJazira", "body-$id", at, id, SmsBodyHasher.sha256Hex("body-$id")))
            RoomParsedEventRepository(db.parsedEventDao()).save(it, details)
        }
        fun FinancialTransaction.movement() = "$sourceContainerId > $destinationContainerId"

        val waiting = message("review-$key")
        val review = RoomReviewRepository(db.reviewItemDao()).upsertRequired(waiting.rawSmsId, ReviewKind.NEEDS_REVIEW, listOf("manual"), at)
        val resolved = when (val result = wiring.workflow.resolveAsFinancialType(review.id, type)) {
            is ReviewWorkflowResult.Success -> result.transaction!!.movement()
            is ReviewWorkflowResult.Rejected -> result.reason
        }
        val posted = message("posted-$key")
        val row = FinancialTransaction.fromSingleEvent(posted, FinancialTransactionType.UNKNOWN, at, null, null, null)
        transactions.save(row, listOf(posted.rawSmsId))
        val reclassified = when (val result = reclassification().reclassify(row.id, type)) {
            is ReclassificationResult.Success -> result.transaction.movement()
            is ReclassificationResult.Rejected -> result.reason
        }
        return resolved to reclassified
    }

    private fun reclassification() = TransactionReclassificationService(
        financialTransactionRepository = transactions,
        effectiveParsedEventProvider = wiring.effective,
        ownershipResolver = wiring.resolver,
        ownershipConfirmationService = wiring.confirmation,
        persistence = RoomTransactionReclassificationRepository(db, transactions, DatabaseAccessGate()),
        appLogService = NoOpAppLog,
    )
}
