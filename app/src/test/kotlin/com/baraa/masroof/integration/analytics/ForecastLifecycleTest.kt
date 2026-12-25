package com.baraa.masroof.integration.analytics

import androidx.room.withTransaction
import android.Manifest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.AppContainer
import com.baraa.masroof.application.analytics.*
import com.baraa.masroof.data.analytics.AnalyticsDatabase
import com.baraa.masroof.data.room.entity.CardRegistryEntity
import com.baraa.masroof.data.room.entity.FinancialTransactionEntity
import com.baraa.masroof.domain.period.FinancialPeriodPolicy
import com.baraa.masroof.testsupport.uniqueStorageContext
import com.baraa.masroof.testsupport.runOffMainThread
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.*

/** The forecast pair over a salary period: captured once, settled, never rewritten. Moved from the device suite (plan 7.3). */
@RunWith(RobolectricTestRunner::class)
class ForecastLifecycleTest {
    private class MovingClock(var day: LocalDate, private val zone: ZoneId) : Clock() {
        override fun getZone() = zone
        override fun withZone(zone: ZoneId): Clock = MovingClock(day,zone)
        override fun instant(): Instant = day.atTime(12,0).atZone(zone).toInstant()
    }
    @Test fun repairedCoverageRestoresHistoryAndPublishedPairsAreSettledWithoutRewritingForecasts() = runOffMainThread {
        forecastJourney(7)
    }
    @Test fun missedDayEightWaitsForValidCoverageAndCapturesOnlyOneRealLateOrigin() = runOffMainThread {
        forecastJourney(10, deferForGap = true)
    }
    @Test fun anExistingDayEightPairIsNotReplacedByTheNewLateOriginPolicy() = runOffMainThread {
        forecastJourney(10, legacyPair = true)
    }
    @Test fun aRefreshReplacesTheSpendingObservationsTogetherWithTheirSnapshot() = runOffMainThread {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.READ_SMS)
        val context=uniqueStorageContext("analysis-refresh")
        val c=startedContainer(context)
        val zone=ZoneId.systemDefault()
        // The first refresh falls in the previous salary period, so the second has a settled period to report.
        val clock=MovingClock(LocalDate.of(2026,9,20),zone)
        val workflow=AnalyticsWorkflow(c,context,clock)
        try {
            val today=LocalDate.of(2026,10,10)
            importedWithOwnedCard(c, today.minusDays(300))
            for (index in 0..8) c.storage.database.financialTransactionDao().insertTransactionIfAbsent(FinancialTransactionEntity(
                "observed-$index","EXPENSE",if(index == 0) "90.00" else "40.00","SAR",
                today.minusDays(index*7L).atTime(10,0).atZone(zone).toInstant().toEpochMilli(),
                "card:BANK_ALJAZIRA:1234",null,"Observation merchant",null,null))
            workflow.refresh()
            clock.day=today
            workflow.refresh()
            val shown=workflow.state.value
            assertTrue(shown.observations.isNotEmpty() && shown.historyActuals.isNotEmpty() && shown.purchasePeriods.isNotEmpty())
            val states=java.util.concurrent.CopyOnWriteArrayList<AnalysisUiState>()
            // Unconfined: the collector runs inside each write, so no state in between is conflated away.
            val collector=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { workflow.state.collect { states += it } }
            val payment=c.storage.financialTransactionRepository.getById("observed-0")!!
            c.storage.financialTransactionRepository.update(payment.copy(amount=com.baraa.masroof.core.money.Money.of(
                java.math.BigDecimal("40.00"),payment.amount.currency)))
            workflow.refresh()
            collector.cancel()
            val replaced=workflow.state.value
            assertNotEquals(shown.snapshot!!.sourceHash,replaced.snapshot!!.sourceHash)
            assertTrue(replaced.observations.isEmpty())
            fun shows(state: AnalysisUiState)=listOf(state.snapshot?.sourceHash,state.observations,state.historyActuals,state.purchasePeriods)
            states.forEach { assertTrue(shows(it).toString(),shows(it) == shows(shown) || shows(it) == shows(replaced)) }
        } finally { workflow.close();c.close();androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase();context.getDatabasePath("masroof.db").parentFile?.deleteRecursively() }
    }
    private suspend fun startedContainer(context: com.baraa.masroof.testsupport.TestStorageContext): AppContainer {
        val c=AppContainer(context)
        // The analysis waits for startup maintenance, which the app runs at launch.
        androidx.work.testing.WorkManagerTestInitHelper.initializeTestWorkManager(context, androidx.work.Configuration.Builder()
            .setExecutor(androidx.work.testing.SynchronousExecutor()).setWorkerFactory(com.baraa.masroof.application.container.appWorkerFactory(c)).build())
        c.maintenance.runStartupMaintenance()
        c.maintenance.awaitPostStartupBackgroundWorkForTesting()
        c.stopAnalytics()
        return c
    }
    private suspend fun importedWithOwnedCard(c: AppContainer, from: LocalDate) {
        c.storage.onboardingPreferencesRepository.setOnboardingStarted(true)
        c.storage.onboardingPreferencesRepository.setOnboardingCompleted(true)
        c.storage.onboardingPreferencesRepository.setHistoricalImportStartEpochMillis(from.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
        c.storage.onboardingPreferencesRepository.setHistoricalImportCompleted(true)
        c.storage.database.cardRegistryDao().insertFacilityIfAbsent("forecast-facility","BANK_ALJAZIRA","1234")
        c.storage.database.cardRegistryDao().insertIfAbsent(CardRegistryEntity("forecast-card","BANK_ALJAZIRA","1234","OWNED",cardType="CREDIT",
            cardRole="PRIMARY",creditFacilityId="forecast-facility",firstSeenRawSmsId=null,lastSeenRawSmsId=null))
    }
    private suspend fun forecastJourney(offset: Long, deferForGap: Boolean = false, legacyPair: Boolean = false) {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.READ_SMS)
        val context=uniqueStorageContext("forecast-lifecycle")
        val c=startedContainer(context)
        val zone=ZoneId.systemDefault()
        val period=FinancialPeriodPolicy.periodContaining(LocalDate.now(zone))
        var origin=period.startDate.plusDays(offset)
        val clock=MovingClock(origin,zone)
        val workflow=AnalyticsWorkflow(c,context,clock)
        val sidecar=AnalyticsDatabase.open(context)
        val first=origin.minusDays(300)
        suspend fun seed(from: LocalDate,through: LocalDate) = seedDaily(c,first,from,through)
        // An open gap makes the analysis schedule an inbox re-read from the gap's first day; let the attempt end, so
        // its import gate cannot skip the next refresh.
        suspend fun awaitGapRescan(gap: LocalDate) {
            val name=com.baraa.masroof.application.sms.LiveCaptureRecoveryWorker.uniqueWorkName(gap.atStartOfDay(zone).toInstant())
            kotlinx.coroutines.withTimeout(30_000) {
                while(true) {
                    val infos=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        androidx.work.WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get() }
                    // Without a real inbox the attempt may end in a retry; either way it is no longer running.
                    if(infos.isNotEmpty() && infos.all { it.state.isFinished || (it.state == androidx.work.WorkInfo.State.ENQUEUED && it.runAttemptCount > 0) }) break
                    kotlinx.coroutines.delay(20)
                }
            }
        }
        try {
            importedWithOwnedCard(c, first)
            if (deferForGap) {
                clock.day=period.startDate.plusDays(6)
                seed(first,clock.day)
                workflow.refresh()
                assertTrue(sidecar.analytics().comparisons().isEmpty())
                clock.day=origin
                seed(period.startDate.plusDays(7),origin)
                val missing=period.startDate.plusDays(8)
                val prefs=sidecar.analytics().preferences()!!
                sidecar.analytics().preferences(prefs.copy(gapDays=missing.toEpochDay().toString()))
                workflow.refresh()
                assertTrue(sidecar.analytics().comparisons().isEmpty())
                awaitGapRescan(missing)
                origin=origin.plusDays(1)
                clock.day=origin
                seed(origin,origin)
                AnalysisCoverageStore.recordScan(context,missing.atStartOfDay(zone).toInstant(),clock.instant(),zone)
            } else seed(first,origin)
            val legacy = if (legacyPair) com.baraa.masroof.data.analytics.ForecastComparisonRow(
                "legacy",period.startDate.toEpochDay(),period.endDateExclusive.toEpochDay(),
                period.startDate.plusDays(7).atTime(12,0).atZone(zone).toInstant().toEpochMilli(),"a".repeat(64),
                com.baraa.masroof.analytics.AnalyticsVersion.MODEL,ForecastPerformancePolicy.LEGACY_VERSION,200,300,
                originDay=period.startDate.plusDays(7).toEpochDay()) else null
            legacy?.let { sidecar.analytics().comparison(it) }
            workflow.refresh()
            val snapshot=requireNotNull(workflow.state.value.snapshot)
            assertEquals("reason=${snapshot.modelReason} used=${snapshot.quality.used} blocked=${snapshot.quality.blocked}",
                com.baraa.masroof.analytics.AnalyticsVersion.MODEL,snapshot.method)
            val original=sidecar.analytics().comparisons().single()
            assertEquals(legacy?.originDay ?: origin.toEpochDay(),original.originDay)
            if(legacy != null) assertEquals(legacy,original)
            else {
                assertEquals(clock.millis(),original.issuedAt)
                // A cached presentation snapshot must not prevent capturing a missing pair.
                sidecar.analytics().clearComparisons()
                workflow.refresh()
                assertEquals(original,sidecar.analytics().comparisons().single())
            }
            assertEquals(com.baraa.masroof.analytics.AnalyticsVersion.MODEL,workflow.state.value.snapshot!!.method)
            val gap=origin.minusDays(10)
            val prefs=sidecar.analytics().preferences()!!
            sidecar.analytics().preferences(prefs.copy(gapDays=gap.toEpochDay().toString()))
            workflow.refresh()
            assertEquals("COVERAGE_GAPS",workflow.state.value.snapshot!!.modelReason)
            awaitGapRescan(gap)
            AnalysisCoverageStore.recordScan(context,gap.atStartOfDay(zone).toInstant(),clock.instant(),zone)
            workflow.refresh()
            assertEquals(com.baraa.masroof.analytics.AnalyticsVersion.MODEL,workflow.state.value.snapshot!!.method)
            assertEquals(original,sidecar.analytics().comparisons().single())
            assertEquals("",sidecar.analytics().preferences()!!.gapDays)
            seed(origin.plusDays(1),period.endDateExclusive.minusDays(1))
            clock.day=period.endDateExclusive
            workflow.refresh()
            val settled=sidecar.analytics().comparisons().single()
            assertNotNull(settled.actual)
            assertEquals(original.personalTotal,settled.personalTotal)
            assertEquals(original.baselineTotal,settled.baselineTotal)
            val id="trend:${origin.plusDays(1)}"
            val tx=c.storage.financialTransactionRepository.getById(id)!!
            c.storage.financialTransactionRepository.update(tx.copy(amount=com.baraa.masroof.core.money.Money.of(tx.amount.amount.add(java.math.BigDecimal.TEN),tx.amount.currency)))
            workflow.refresh()
            val corrected=sidecar.analytics().comparisons().single()
            assertEquals(settled.actual!!+1000,corrected.actual)
            assertEquals(original.personalTotal,corrected.personalTotal)
            assertEquals(original.baselineTotal,corrected.baselineTotal)
            c.storage.database.openHelper.readableDatabase.query("PRAGMA user_version").use { it.moveToFirst();assertEquals(com.baraa.masroof.data.room.MasroofDatabase.VERSION,it.getInt(0)) }
            val beforeRent=workflow.state.value.snapshot!!
            // A regular transfer (rent) is a recurring payment like a card subscription.
            c.storage.database.withTransaction { for(month in 3L downTo 1L) c.storage.database.financialTransactionDao().insertTransactionIfAbsent(
                FinancialTransactionEntity("rent:$month","EXTERNAL_TRANSFER_OUT","2500.00","SAR",
                    clock.day.minusMonths(month).atTime(9,0).atZone(zone).toInstant().toEpochMilli(),"account:BANK_ALJAZIRA:9999",null,null,"Landlord",null)) }
            workflow.refresh()
            assertEquals(listOf("Landlord" to "MONTHLY"),workflow.state.value.snapshot!!.candidates.map { it.name to it.cadence })
            // Transfers are actual spending only: the estimate neither learns from them nor predicts them...
            assertNotNull(beforeRent.remaining)
            assertEquals(beforeRent.remaining,workflow.state.value.snapshot!!.remaining)
            // ...until one is a registered commitment still due in this period, which is known and added whole.
            assertEquals(com.baraa.masroof.application.commitment.CommitmentCreationResult.Success,
                c.dashboard.dashboardCommitmentsWorkflow.createFromTransaction("rent:1"))
            workflow.refresh()
            val withRent=workflow.state.value.snapshot!!
            // Exactly the unpaid dues the commitments list shows for this period (a 31-day period can hold two).
            val rentDue=withRent.dues.filter { it.name=="Landlord" && it.confirmed }.sumOf { it.amount }
            assertTrue(rentDue>=250000)
            assertEquals(beforeRent.remaining!!+rentDue,withRent.remaining)
            assertEquals(beforeRent.total!!+rentDue,withRent.total)
            // The chart draws each due transfer on its day, so the estimated bars rise by exactly the same amount.
            fun estimated(snapshot: com.baraa.masroof.application.analytics.AnalysisSnapshot)=snapshot.days.mapNotNull { it.forecast }.sum()
            assertEquals(estimated(beforeRent)+rentDue,estimated(withRent))
            withRent.dues.filter { it.name=="Landlord" && it.confirmed }.forEach { due ->
                assertEquals(beforeRent.days.single { it.day==due.day && it.forecast!=null }.forecast!!+due.amount,
                    withRent.days.single { it.day==due.day && it.forecast!=null }.forecast)
            }
            // A settled period that loses a day's coverage keeps no actual to judge the two forecasts by.
            val lost=origin.plusDays(1)
            sidecar.analytics().preferences(sidecar.analytics().preferences()!!.copy(gapDays=lost.toEpochDay().toString()))
            workflow.refresh()
            assertNull(sidecar.analytics().comparisons().single().actual)
            awaitGapRescan(lost)
        } finally { workflow.close();sidecar.close();c.close();androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase();context.getDatabasePath("masroof.db").parentFile?.deleteRecursively() }
    }

    @Test fun theSettingsFormWaitsForTheStoredBudget() = runOffMainThread {
        withDailyPurchases(purchaseDays = 1, importedDays = 1) {
            workflow.updatePreferences(com.baraa.masroof.data.analytics.AnalysisPreferencesRow(budget = 500_000))
            assertFalse(workflow.state.value.preferencesLoaded)
            workflow.refresh()
            assertTrue(workflow.state.value.preferencesLoaded)
            assertEquals(500_000L, workflow.state.value.preferences.budget)
        }
    }

    @Test fun coverageStartsAtHisFirstTransactionNotAtTheImportDateHeAskedFor() = runOffMainThread {
        withDailyPurchases(purchaseDays = 75, importedDays = 300) {
            workflow.refresh()
            val quality = workflow.state.value.snapshot!!.quality
            assertEquals(76, quality.coveredDays)
            assertEquals(origin.minusDays(75).toEpochDay(), quality.historyFrom)
        }
    }

    @Test fun theSavedPairIncludesTheKnownTransferTheShownTotalIncludes() = runOffMainThread {
        withDailyPurchases(purchaseDays = 300, importedDays = 300) {
            val due = origin.plusDays(11)
            for (month in 3L downTo 1L) c.storage.database.financialTransactionDao().insertTransactionIfAbsent(
                FinancialTransactionEntity("rent:$month","EXTERNAL_TRANSFER_OUT","2500.00","SAR",
                    due.minusMonths(month).atTime(9,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),"account:BANK_ALJAZIRA:9999",null,null,"Landlord",null))
            workflow.refresh()
            val without = sidecar.analytics().comparisons().single()
            assertEquals(com.baraa.masroof.application.commitment.CommitmentCreationResult.Success,
                c.dashboard.dashboardCommitmentsWorkflow.createFromTransaction("rent:1"))
            sidecar.analytics().clearComparisons()
            workflow.refresh()
            val shown = workflow.state.value.snapshot!!
            val rent = shown.dues.filter { it.name == "Landlord" && it.confirmed }.sumOf { it.amount }
            assertTrue(rent >= 250_000)
            val pair = sidecar.analytics().comparisons().single()
            assertEquals(shown.total, pair.personalTotal)
            assertEquals(without.baselineTotal + rent, pair.baselineTotal)
        }
    }

    @Test fun aComparisonOlderThanTheReadWindowKeepsItsActual() = runOffMainThread {
        withDailyPurchases(purchaseDays = 75, importedDays = 76) {
            val old = FinancialPeriodPolicy.periodContaining(origin.minusMonths(14))
            val start = old.startDate.toEpochDay()
            sidecar.analytics().comparison(com.baraa.masroof.data.analytics.ForecastComparisonRow("old", start, old.endDateExclusive.toEpochDay(), 1,
                "a".repeat(64), com.baraa.masroof.analytics.AnalyticsVersion.MODEL, ForecastPerformancePolicy.VERSION, 100, 200,
                actual = 150, actualSourceHash = "b".repeat(64), evaluatedAt = 1, originDay = start + 7))
            workflow.refresh()
            assertEquals(150L, sidecar.analytics().comparisons().single().actual)
        }
    }

    @Test fun withoutAPersonalModelAnUnchangedRefreshStoresNothingNew() = runOffMainThread {
        withDailyPurchases(purchaseDays = 75, importedDays = 76) {
            workflow.refresh()
            assertTrue(sidecar.analytics().comparisons().isEmpty())
            // A second instance, as on the next app start, a minute later.
            val next = AnalyticsWorkflow(c, context, Clock.offset(clock, Duration.ofMinutes(1)))
            try { next.refresh() } finally { next.close() }
            assertEquals(1, sidecar.analytics().snapshots().size)
        }
    }

    @Test fun evidenceIdsAreOrderedNewestFirstWithUnknownOnesLast() = runOffMainThread {
        withDailyPurchases(purchaseDays = 3, importedDays = 3) {
            val today = "trend:$origin"; val before = "trend:${origin.minusDays(1)}"
            assertEquals(listOf(today, before, "missing"), workflow.sortEvidenceIds(listOf(before, "missing", today, before)))
            assertEquals(listOf(before, today), workflow.evidence(listOf(before, today)).map { it.id })
        }
    }

    private class DailyWorld(val c: AppContainer, val context: com.baraa.masroof.testsupport.TestStorageContext,
        val workflow: AnalyticsWorkflow, val sidecar: AnalyticsDatabase, val origin: LocalDate, val clock: Clock)
    /** Nine days into this salary period, one purchase a day for [purchaseDays] days, an import asked [importedDays] back. */
    private suspend fun withDailyPurchases(purchaseDays: Long, importedDays: Long, block: suspend DailyWorld.() -> Unit) {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.READ_SMS)
        val context=uniqueStorageContext("analysis-daily")
        val c=startedContainer(context)
        val zone=ZoneId.systemDefault()
        val origin=FinancialPeriodPolicy.periodContaining(LocalDate.now(zone)).startDate.plusDays(9)
        val clock=MovingClock(origin,zone)
        val workflow=AnalyticsWorkflow(c,context,clock)
        val sidecar=AnalyticsDatabase.open(context)
        try {
            importedWithOwnedCard(c, origin.minusDays(importedDays))
            seedDaily(c, origin.minusDays(purchaseDays), origin.minusDays(purchaseDays), origin)
            DailyWorld(c,context,workflow,sidecar,origin,clock).block()
        } finally { workflow.close();sidecar.close();c.close();androidx.work.testing.WorkManagerTestInitHelper.closeWorkDatabase();context.getDatabasePath("masroof.db").parentFile?.deleteRecursively() }
    }
    /** A purchase on each day of [from]..[through], a little larger each day since [first]. */
    private suspend fun seedDaily(c: AppContainer, first: LocalDate, from: LocalDate, through: LocalDate) = c.storage.database.withTransaction {
        var day=from
        while(!day.isAfter(through)) {
            val index=day.toEpochDay()-first.toEpochDay()
            val amount=java.math.BigDecimal.valueOf(1000+index*50,2).toPlainString()
            c.storage.database.financialTransactionDao().insertTransactionIfAbsent(FinancialTransactionEntity("trend:$day","EXPENSE",amount,"SAR",
                day.atTime(10,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),"card:BANK_ALJAZIRA:1234",null,"Test",null,null))
            day=day.plusDays(1)
        }
    }
}
