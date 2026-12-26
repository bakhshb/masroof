package com.baraa.masroof.instrumentation

import com.baraa.masroof.domain.assembly.TransactionAssembler
import com.baraa.masroof.data.room.MasroofDatabase
import androidx.room.Room
import androidx.activity.ComponentActivity
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.baraa.masroof.R
import com.baraa.masroof.application.patterns.MessagePatternsWorkflow
import com.baraa.masroof.data.patterns.MessagePatternStore
import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.engine.bank.patterns.BankMessagePatterns
import com.baraa.masroof.presentation.locale.AppLocaleContext
import com.baraa.masroof.presentation.patterns.MessagePatternsScreen
import com.baraa.masroof.testsupport.ScreenshotArtifactWriter
import com.baraa.masroof.testsupport.ar
import com.baraa.masroof.testsupport.clickAr
import com.baraa.masroof.ui.theme.MasroofTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.baraa.masroof.testsupport.NoOpAppLog

@RunWith(AndroidJUnit4::class)
class MessagePatternsJourneyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun bankPagePreviewsPendingMessagesWithoutRemovingReviews() = runBlocking {
        val context = compose.activity
        val db = androidx.room.Room.inMemoryDatabaseBuilder(context, com.baraa.masroof.data.room.MasroofDatabase::class.java)
            .allowMainThreadQueries().build()
        val patternDb = Room.inMemoryDatabaseBuilder(context, MasroofDatabase::class.java).build()
        try {
            val store = MessagePatternStore(patternDb)
            val gate = DatabaseAccessGate()
            val raw = com.baraa.masroof.data.repository.RoomRawSmsRepository(db.rawSmsDao())
            val reviews = com.baraa.masroof.data.repository.RoomReviewRepository(db.reviewItemDao())
            val ingestion = com.baraa.masroof.application.review.IngestionReviewService(reviews,
                com.baraa.masroof.sms.time.InstantClock { java.time.Instant.parse("2026-08-01T00:00:00Z") })
            val body = "Payment\nAmount:10SAR"
            val pattern = com.baraa.masroof.engine.bank.patterns.SavedMessagePattern.fromChoices("purchase", "STC", "STC Bank", "PURCHASE", body,
                listOf(com.baraa.masroof.engine.bank.patterns.FieldChoice("amount", body.indexOf("10SAR"), body.length)))
            store.saveBank(0, BankMessagePatterns("STC", listOf("STC Bank"), "بنك التجربة", listOf(pattern)))
            for ((index, amount) in listOf("10", "250").withIndex()) {
                val text = body.replace("10SAR", "${amount}SAR")
                raw.insertIfAbsent(com.baraa.masroof.domain.model.RawSms("pending-$index", "STC Bank", text,
                    java.time.Instant.parse("2026-08-01T00:00:00Z"), "pending-$index", com.baraa.masroof.sms.hash.SmsBodyHasher.sha256Hex(text)))
                ingestion.requireReview("pending-$index", TransactionAssembler.REASON_UNSUPPORTED_FORMAT)
            }
            val workflow = MessagePatternsWorkflow(store, gate, pendingPreview = com.baraa.masroof.application.patterns.PendingPatternsWorkflow(
                store, gate, reviews, raw, com.baraa.masroof.data.repository.RoomParsedEventRepository(db.parsedEventDao()),
                com.baraa.masroof.data.repository.RoomUserDecisionRepository(db),
                com.baraa.masroof.data.repository.RoomFinancialTransactionRepository(db.financialTransactionDao(), db.parsedEventDao()),
                com.baraa.masroof.bank.BankSmsRegistry(emptyList())),
                appLogService = NoOpAppLog,)
            var openedReview: String? = null
            compose.setContent {
                val localized = AppLocaleContext.wrap(LocalContext.current, "ar")
                CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides localized.resources.configuration) {
                    MasroofTheme { Surface { MessagePatternsScreen(workflow, "STC", onOpenReview = { openedReview = it }, onBack = {}) } }
                }
            }
            compose.clickAr(R.string.pattern_pending_title)
            compose.waitUntil(10_000) { compose.onAllNodesWithText("مبلغ العملية: 250SAR").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("مبلغ العملية: 250SAR").performScrollTo().assertIsDisplayed()
            capture("pattern-pending-results")
            compose.onAllNodesWithText(compose.ar(R.string.pattern_pending_open))[0].performScrollTo().performClick()
            assertTrue(reviews.getById(requireNotNull(openedReview))!!.rawSmsId in listOf("pending-0", "pending-1"))
            assertEquals(2, reviews.listRequired().size)
            compose.onNodeWithContentDescription(compose.ar(R.string.settings_back)).performClick()
            compose.onNodeWithTag("pattern-open-STC-purchase").performScrollTo().performClick()
            compose.onNodeWithTag("pattern-toggle-STC-purchase").performScrollTo().performClick()
            compose.waitUntil(10_000) { !store.load().banks.single().currentPatterns.single().enabled }
            // Back is ignored while the screen is still busy saving the switch; retry until the bank page shows.
            compose.waitUntil(10_000) {
                val onBankPage = compose.onAllNodesWithText(compose.ar(R.string.pattern_pending_title)).fetchSemanticsNodes().isNotEmpty()
                if (!onBankPage) compose.onAllNodesWithContentDescription(compose.ar(R.string.teaching_saved_patterns)).fetchSemanticsNodes()
                    .firstOrNull()?.let { compose.onNodeWithContentDescription(compose.ar(R.string.teaching_saved_patterns)).performClick() }
                onBankPage
            }
            compose.clickAr(R.string.pattern_pending_title)
            compose.waitUntil(10_000) { compose.onAllNodesWithText("غير مطابق: 2").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(2, reviews.listRequired().size)
        } finally { db.close(); patternDb.close() }
        Unit
    }

    @Test fun stcBundledPatternsAppearAndKeepUserDisable() = runBlocking {
        val patternDb = Room.inMemoryDatabaseBuilder(compose.activity, MasroofDatabase::class.java).build()
        try {
            val banks = com.baraa.masroof.data.patterns.MessagePatternConfigurationCodec.decode(
                compose.activity.assets.open("bank-patterns/BANK_STC.patterns.json").bufferedReader().use { it.readText() }).banks
            val workflow = MessagePatternsWorkflow(MessagePatternStore(patternDb), DatabaseAccessGate(), bundledBanks = banks, appLogService = NoOpAppLog)
            compose.setContent {
                val localized = AppLocaleContext.wrap(LocalContext.current, "ar")
                CompositionLocalProvider(LocalContext provides localized, LocalConfiguration provides localized.resources.configuration) {
                    MasroofTheme { Surface { MessagePatternsScreen(workflow, "BANK_STC", onBack = {}) } }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("pattern-open-BANK_STC-stc-internal-in").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(12, workflow.load().banks.single().currentPatterns.size)
            capture("stc-ready-patterns")
            compose.onNodeWithTag("pattern-open-BANK_STC-stc-internal-in").performScrollTo().performClick()
            compose.onNodeWithTag("pattern-toggle-BANK_STC-stc-internal-in").performScrollTo().performClick()
            compose.waitUntil(10_000) { MessagePatternStore(patternDb).load().generation == 2L }
            val reopened = MessagePatternsWorkflow(MessagePatternStore(patternDb), DatabaseAccessGate(), bundledBanks = banks, appLogService = NoOpAppLog).load()
            assertEquals(2L, reopened.generation)
            assertEquals(1, reopened.banks.single().currentPatterns.count { !it.enabled })
        } finally { patternDb.close() }
        Unit
    }

    private fun capture(name: String) = ScreenshotArtifactWriter.capture(compose, "pattern-journey", name)
}
