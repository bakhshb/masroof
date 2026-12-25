package com.baraa.masroof.application.ingestion

import android.net.Uri
import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.backup.BackupImportOutcome
import com.baraa.masroof.application.backup.DatabaseBackupService
import com.baraa.masroof.application.sms.SmsScanResult
import com.baraa.masroof.data.room.MasroofDatabase
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.CardReference
import com.baraa.masroof.domain.model.FinancialTransactionType
import com.baraa.masroof.domain.model.OwnershipStatus
import com.baraa.masroof.sms.datasource.InboxRow
import com.baraa.masroof.sms.datasource.SmsDataSource
import com.baraa.masroof.sms.datasource.SmsProviderException
import com.baraa.masroof.sms.mapper.AndroidSmsMapper
import com.baraa.masroof.sms.model.ProviderSmsRecord
import com.baraa.masroof.testsupport.NoOpAppLog
import com.baraa.masroof.testsupport.TestSmsBodies.PURCHASE_BODY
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
import java.io.File
import java.time.Instant

/**
 * An inbox `_id` names a message only inside one phone's inbox. After a move the same message comes under another
 * id, and an old id comes with another message; both go through the real import and posting here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MessageIdentityAfterMoveTest {
    /** The inbox of the phone the app runs on now. */
    private class Phone(var rows: List<ProviderSmsRecord>) : SmsDataSource {
        var lookupsFail = false
        var onlyRead: ProviderSmsRecord? = null
        val lookups = mutableListOf<String>()

        override suspend fun <T> withInbox(receivedAfter: Instant?, block: suspend (Sequence<InboxRow>) -> T): T =
            block((onlyRead?.let(::listOf) ?: rows).sortedBy { it.arrivedAt }.asSequence().map(InboxRow::Valid))

        override suspend fun find(providerMessageId: String): ProviderSmsRecord? {
            lookups += providerMessageId
            if (lookupsFail) throw SmsProviderException("synthetic")
            return rows.firstOrNull { it.providerMessageId == providerMessageId }
        }
    }

    @Test
    fun aNewMessageUnderAReusedId_isStoredAndPosted_andItsOldNamesakeIsStillRecognised() = onPhone { app, phone ->
        phone.rows = listOf(sms("7", amount = 10, minute = 0))
        app.scan()

        phone.rows = listOf(sms("7", amount = 20, minute = 30))
        assertEquals(1, app.scan().inserted)
        assertEquals(listOf("android-sms:7", "android-sms:7#2"), app.storedIds())
        assertEquals(2, app.movements())
        assertEquals(1, app.scan().duplicates)

        // The old message itself was moved too, and came under another id.
        phone.rows += sms("8", amount = 10, minute = 0)
        assertEquals(2, app.scan().duplicates)
        // Another reused id takes the next free name.
        phone.rows = listOf(sms("7", amount = 30, minute = 40))
        assertEquals(1, app.scan().inserted)
        assertEquals(3, app.movements())
    }

    @Test
    fun twoEqualNewMessagesInOneInstant_bothUnderReusedIds_areBothStored() = onPhone { app, phone ->
        phone.rows = listOf(sms("7", amount = 10, minute = 0), sms("8", amount = 11, minute = 1))
        app.scan()

        phone.rows = listOf(sms("7", amount = 20, minute = 30), sms("8", amount = 20, minute = 30))
        assertEquals(2, app.scan().inserted)
        assertEquals(4, app.movements())
        assertEquals(2, app.scan().duplicates)
    }

    @Test
    fun afterARestore_everyOldMessageIsRecognised_onTheSamePhoneAndOnAnotherOne() {
        val firstPhone = listOf(
            sms("1", amount = 10, minute = 0),
            sms("2", amount = 11, minute = 1),
            // Two real, equal messages in one second, and three a second apart.
            sms("3", amount = 12, minute = 2), sms("4", amount = 12, minute = 2),
            sms("5", amount = 13, minute = 3), sms("6", amount = 13, minute = 3, second = 1), sms("7", amount = 13, minute = 3, second = 2),
            // Caught live and met in the inbox later, 1.5 seconds apart.
            sms("8", amount = 14, minute = 5).let { it.copy(receivedAt = it.receivedAt.plusMillis(1_500)) },
            sms("9", amount = 15, minute = 6),
        )
        // Imported before the network time was used: stored with the arrival time, 40 seconds late, two equal ones a minute apart.
        val late = listOf(sms("10", amount = 16, minute = 10), sms("11", amount = 16, minute = 11))
            .map { it.copy(arrivedAt = it.receivedAt.plusSeconds(40)) }
        val liveOnly = sms("12", amount = 17, minute = 20)
        val archive = File.createTempFile("moved", ".masroof")
        lateinit var before: List<Any>
        onPhone { app, phone ->
            app.live(sms("8", amount = 14, minute = 5))
            app.live(liveOnly)
            phone.rows = firstPhone + late.map { it.copy(receivedAt = it.arrivedAt) }
            app.scan()
            app.review.transactionIgnoreService.ignore(app.movementOf("android-sms:1"))
            app.review.transactionReclassificationService.reclassify(app.movementOf("android-sms:2"), FinancialTransactionType.FEE)
            app.review.transactionIgnoreService.ignore(app.movementOf("android-sms:9"))
            app.review.transactionRestoreService.restore("android-sms:9")
            before = app.everything()
            assertEquals(12, app.storedIds().size)
            assertTrue(app.backup.databaseBackupService.exportTo(Uri.fromFile(archive), SECRET.toCharArray()).isSuccess)
        }

        onPhone(restoring = archive) { app, phone ->
            phone.rows = firstPhone + late + liveOnly
            assertEquals(12, app.scan().duplicates)
            assertEquals("the same phone", before, app.everything())
        }
        // Another phone numbers the same messages itself: all numbers new, or each one the number of some other stored message.
        for (firstId in listOf(101, 1)) onPhone(restoring = archive) { app, phone ->
            phone.rows = (firstPhone + late + liveOnly).reversed().mapIndexed { index, row -> row.copy(providerMessageId = "${firstId + index}") }
            assertEquals("missed-message scan", 0, app.scan(after = liveOnly.receivedAt.minusSeconds(600)).inserted)
            assertEquals("import", 12, app.scan().duplicates)
            assertEquals("another phone", before, app.everything())
            assertEquals("second import", 12, app.scan().duplicates)
            assertEquals(before, app.everything())

            phone.rows += sms("200", amount = 13, minute = 3, second = 2)
            assertEquals("one more equal message is a new one", 1, app.scan().inserted)

            phone.rows = firstPhone + late + liveOnly
            assertEquals("back on the first phone", 0, app.scan().inserted)
        }
        archive.delete()
    }

    @Test
    fun twoEqualMessages_onOnePhone_stayTwo_andAnInboxThatCannotAnswerStoresNothing() = onPhone { app, phone ->
        phone.rows = listOf(sms("1", amount = 10, minute = 0))
        app.scan()

        phone.rows += sms("2", amount = 10, minute = 0)
        phone.lookupsFail = true
        assertEquals(1, app.scan().failed)
        assertEquals(1, app.movements())

        phone.lookupsFail = false
        assertEquals(1, app.scan().inserted)
        assertEquals(2, app.scan().duplicates)
        assertEquals(2, app.movements())
    }

    @Test
    fun theSameTextADayLater_underAReusedId_isANewMessage() = onPhone { app, phone ->
        phone.rows = listOf(sms("7", amount = 10, minute = 0))
        app.scan()

        phone.rows = listOf(sms("7", amount = 10, minute = 24 * 60))
        assertEquals(1, app.scan().inserted)
        assertEquals(2, app.movements())
        assertEquals(1, app.scan().duplicates)
    }

    @Test
    fun twoEqualMessages_whoseIdsBothNameOneStoredRow_areTwo_whicheverIsReadFirst() {
        for (first in listOf("1", "2")) onPhone { app, phone ->
            phone.rows = listOf(sms("1", amount = 10, minute = 0))
            app.scan()
            // The second phone holds the message under 2; back on the first phone, 2 is another equal message.
            phone.rows = listOf(sms("2", amount = 10, minute = 0))
            assertEquals(1, app.scan().duplicates)

            phone.rows = listOf(sms("1", amount = 10, minute = 0), sms("2", amount = 10, minute = 0)).sortedBy { it.providerMessageId != first }
            assertEquals(1, app.scan().inserted)
            assertEquals(listOf("android-sms:1", "android-sms:2#2"), app.storedIds())
            assertEquals(2, app.scan().duplicates)
            assertEquals(2, app.movements())
        }
    }

    @Test
    fun aLiveMessage_thatAnotherPhoneAlreadyMetInItsInbox_isRecognisedHere_unlessTwoFit() = onPhone { app, phone ->
        // The inbox copy came 40 seconds late, with no network time.
        val copy = sms("5", amount = 10, minute = 0, second = 40)
        app.live(sms("0", amount = 10, minute = 0))
        phone.rows = listOf(copy)
        assertEquals(1, app.scan().duplicates)

        phone.rows = listOf(copy.copy(providerMessageId = "900"))
        assertEquals(1, app.scan().duplicates)
        assertEquals(1, app.scan().duplicates)
        assertEquals(1, app.movements())

        app.live(sms("0", amount = 10, minute = 1, second = 20))
        phone.rows = listOf(copy.copy(providerMessageId = "901"))
        assertEquals("two live rows fit, neither is chosen", 1, app.scan().inserted)
    }

    @Test
    fun twoEqualMessagesAMinuteApart_whoseIdsWereSwappedByAMove_stayTwo_whicheverIsReadFirst() {
        for (first in listOf("7", "9")) onPhone { app, phone ->
            app.live(sms("7", amount = 10, minute = 0))
            phone.rows = listOf(sms("7", amount = 10, minute = 0))
            assertEquals(1, app.scan().duplicates)
            phone.rows += sms("8", amount = 10, minute = 1)
            assertEquals(1, app.scan().inserted)

            // The new phone gives 7, the live row's alias here, to the later message.
            val moved = listOf(sms("7", amount = 10, minute = 1), sms("9", amount = 10, minute = 0))
            phone.rows = moved
            for (row in moved.sortedBy { it.providerMessageId != first }) assertEquals(1, app.scanOnly(phone, row).duplicates)
            assertEquals(2, app.scan().duplicates)
            assertEquals(2, app.movements())
        }
    }

    @Test
    fun aBurstOfEqualMessages_asksTheInboxForEachStoredIdOnce() = onPhone { app, phone ->
        phone.rows = listOf("1", "2", "3").map { sms(it, amount = 10, minute = 0) }
        assertEquals(3, app.scan().inserted)
        assertEquals(listOf("1", "1", "2"), phone.lookups)

        phone.lookups.clear()
        assertEquals(3, app.scan().duplicates)
        assertEquals(emptyList<String>(), phone.lookups)
    }

    private fun onPhone(restoring: File? = null, block: suspend (AppContainer, Phone) -> Unit) = runBlocking {
        val context = uniqueStorageContext("message-identity")
        if (restoring != null) {
            val empty = MasroofDatabase.builder(context, MasroofDatabase::class.java, MasroofDatabase.NAME).build()
            assertEquals(BackupImportOutcome.SuccessNeedsRestart,
                DatabaseBackupService(context, empty, { empty.close() }, "test", restartProcess = {}, appLogService = NoOpAppLog)
                    .importFrom(Uri.fromFile(restoring), SECRET.toCharArray()))
        }
        val phone = Phone(emptyList())
        withAppContainer(context, phone) { app ->
            app.storage.cardRegistryRepository.setOwnership(CardReference(Bank.BANK_ALJAZIRA, "7271"), OwnershipStatus.OWNED)
            block(app, phone)
        }
    }

    private suspend fun AppContainer.scan(after: Instant? = null): SmsScanResult = sms.historicalSmsScanner.scan(receivedAfter = after)

    /** Reads [row] alone while the inbox still answers for every message it holds. */
    private suspend fun AppContainer.scanOnly(phone: Phone, row: ProviderSmsRecord): SmsScanResult {
        phone.onlyRead = row
        return scan().also { phone.onlyRead = null }
    }

    private suspend fun AppContainer.live(record: ProviderSmsRecord) =
        sms.processRawSmsUseCase.ingest(AndroidSmsMapper.toRawSms(record.copy(providerMessageId = null)))

    private suspend fun AppContainer.storedIds() = storage.rawSmsRepository.listIdsByReceivedAt()

    private suspend fun AppContainer.movements() = storage.financialTransactionRepository.listAll().size

    private suspend fun AppContainer.movementOf(rawSmsId: String) =
        requireNotNull(storage.financialTransactionRepository.findByRawSmsId(rawSmsId)) { rawSmsId }.id

    /** Stored messages, movements, reviews and decisions: what a move must not change. */
    private suspend fun AppContainer.everything(): List<Any> = listOf(
        storage.rawSmsRepository.getByIds(storedIds()).sortedBy { it.id },
        storage.financialTransactionRepository.listAll().sortedBy { it.id },
        storage.reviewRepository.listAll().sortedBy { it.id },
        storage.database.userDecisionDao().listAll(),
    )

    private fun sms(id: String, amount: Int, minute: Int, second: Int = 0) = ProviderSmsRecord(
        id, "AlJazira", PURCHASE_BODY.replace("51.99", "$amount.00"), START.plusSeconds(minute * 60L + second))

    private companion object {
        const val SECRET = "synthetic-move"
        val START: Instant = Instant.parse("2026-08-03T11:32:00Z")
    }
}
