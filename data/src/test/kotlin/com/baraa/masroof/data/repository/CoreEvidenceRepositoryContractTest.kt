package com.baraa.masroof.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.core.money.Currency
import com.baraa.masroof.core.money.Money
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.FinancialTransaction
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.model.ReviewKind
import com.baraa.masroof.domain.model.ReviewResolutionKind
import com.baraa.masroof.domain.model.ReviewStatus
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.model.UserDecision
import com.baraa.masroof.domain.model.UserDecisionKind
import com.baraa.masroof.domain.repository.FinancialTransactionSaveResult
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoreEvidenceRepositoryContractTest {
    private lateinit var database: MasroofDatabase
    private lateinit var rawSms: RoomRawSmsRepository
    private lateinit var reviews: RoomReviewRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        rawSms = RoomRawSmsRepository(database.rawSmsDao())
        reviews = RoomReviewRepository(database.reviewItemDao())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun reviewUpsert_mergesReasonsButDoesNotReopenResolvedReview() = runBlocking {
        rawSms.insertIfAbsent(rawSms("sms-1", "device-1"))
        val initial = reviews.upsertRequired(
            rawSmsId = "sms-1",
            kind = ReviewKind.NEEDS_REVIEW,
            reasons = listOf("missing_amount", "missing_amount"),
            now = now,
        )
        assertEquals(listOf("missing_amount"), initial.reasons)
        assertEquals(1, reviews.countRequired())

        val resolved = reviews.markResolved(
            id = initial.id,
            resolutionKind = ReviewResolutionKind.USER_NON_FINANCIAL,
            resolvedAt = now.plusSeconds(1),
            resolvedTransactionId = null,
        )!!
        val afterRefresh = reviews.upsertRequired(
            rawSmsId = "sms-1",
            kind = ReviewKind.PENDING_MATCH,
            reasons = listOf("transfer_pending_match"),
            now = now.plusSeconds(2),
        )

        assertEquals(ReviewStatus.RESOLVED, resolved.status)
        assertEquals(resolved, afterRefresh)
        assertTrue(reviews.listRequired().isEmpty())
        assertEquals(0, reviews.countRequired())
    }

    @Test
    fun reviewUpsert_reopensOnlyARestoredMessageWithNoTransaction() = runBlocking {
        rawSms.insertIfAbsent(rawSms("other", "other"))
        /** A resolved review with [decisions] in append order, refreshed by a pass that names the message. */
        suspend fun refreshed(id: String, resolution: ReviewResolutionKind, vararg decisions: UserDecision, linked: Boolean = false): ReviewItem {
            rawSms.insertIfAbsent(rawSms(id, id))
            val review = reviews.upsertRequired(id, ReviewKind.NEEDS_REVIEW, listOf("needs_review"), now)
            reviews.markResolved(review.id, resolution, now, null)
            decisions.forEach { database.appendDecision(it) }
            if (linked) {
                val posted = FinancialTransaction("tx-$id", FinancialTransactionType.EXPENSE, Money.of("5.00", Currency.SAR), now,
                    null, null, null, null, null, emptyList())
                assertEquals(FinancialTransactionSaveResult.Saved,
                    RoomFinancialTransactionRepository(database.financialTransactionDao(), database.parsedEventDao()).save(posted, listOf(id)))
            }
            return reviews.upsertRequired(id, ReviewKind.PENDING_MATCH, listOf("transfer_pending_match"), now.plusSeconds(1))
        }
        fun decision(id: String, kind: UserDecisionKind) = UserDecision(id, kind, now)
        fun restore(id: String) = decision(id, UserDecisionKind.RESTORE)

        val otherOutcomes = UserDecisionKind.entries - setOf(UserDecisionKind.RESTORE, UserDecisionKind.CORRECTION,
            UserDecisionKind.BANK_SELECTION, UserDecisionKind.RECURRING)
        for (kind in otherOutcomes) {
            val id = "later-$kind"
            assertEquals(kind.name, ReviewStatus.RESOLVED,
                refreshed(id, ReviewResolutionKind.USER_FINANCIAL_TYPE, restore(id), decision(id, kind)).status)
        }
        for (kind in ReviewResolutionKind.entries) {
            assertEquals(kind.name, ReviewStatus.RESOLVED, refreshed("undecided-$kind", kind).status)
        }
        assertEquals(ReviewStatus.RESOLVED, refreshed("paired", ReviewResolutionKind.USER_SELF_TRANSFER_PAIR, restore("paired"),
            decision("other", UserDecisionKind.SELF_TRANSFER_PAIR).copy(pairedRawSmsId = "paired")).status)
        assertEquals(ReviewStatus.RESOLVED,
            refreshed("posted", ReviewResolutionKind.USER_FINANCIAL_TYPE, restore("posted"), linked = true).status)
        assertTrue(reviews.listRequired().isEmpty())

        val reopened = refreshed("restored", ReviewResolutionKind.USER_FINANCIAL_TYPE, restore("restored"))
        assertEquals(listOf(reopened), reviews.listRequired())
        assertEquals(ReviewKind.PENDING_MATCH to listOf("transfer_pending_match"), reopened.kind to reopened.reasons)
        assertEquals(listOf(null, null, null), listOf(reopened.resolutionKind, reopened.resolvedAt, reopened.resolvedTransactionId))
    }

    private fun rawSms(id: String, deviceMessageId: String) = RawSms(
        id = id,
        sender = "AlJazira",
        body = "body-$id",
        receivedAt = now,
        deviceMessageId = deviceMessageId,
        bodyHash = "hash-$id",
    )

    private companion object {
        val now: Instant = Instant.parse("2026-08-10T09:00:00Z")
    }
}
