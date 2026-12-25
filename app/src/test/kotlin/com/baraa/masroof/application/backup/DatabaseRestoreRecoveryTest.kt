package com.baraa.masroof.application.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.baraa.masroof.application.locale.AppLocale
import com.baraa.masroof.application.locale.AppLocalePreferences
import com.baraa.masroof.application.maintenance.MaintenancePreferences
import com.baraa.masroof.data.preferences.SharedPrefsOnboardingPreferencesRepository
import com.baraa.masroof.data.room.MasroofDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DatabaseRestoreRecoveryTest {
    private lateinit var context: Context
    private lateinit var live: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(MasroofDatabase.NAME)
        live = context.getDatabasePath(MasroofDatabase.NAME)
        live.parentFile?.mkdirs()
        DatabaseRestoreRecovery.deleteRestoreArtifacts(live)
        context.getSharedPreferences(SharedPrefsOnboardingPreferencesRepository.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences(MaintenancePreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context.getSharedPreferences(AppLocalePreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        DatabaseRestoreRecovery.afterJournalTempDurable = null
        DatabaseRestoreRecovery.afterOriginalRestoreStep = null
        DatabaseRestoreRecovery.duringIntegrityCopy = null
        SensitiveFileCleanup.beforeUnlink = null
        DatabaseRestoreRecovery.integrityCheckCount = 0
        DatabaseRestoreRecovery.deleteRestoreArtifacts(live)
        if (live.exists()) live.delete()
        context.deleteDatabase(MasroofDatabase.NAME)
    }

    @Test
    fun prepared_keepsOriginalAndDropsTheUncommittedIncomingFile() {
        writeDatabase(live, "original")
        writeDatabase(DatabaseRestoreRecovery.incomingFile(live), "incoming")
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.PREPARED, preservedRollback = false)

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(DatabaseRestoreRecovery.incomingFile(live).exists())
        assertFalse(journal().exists())
        assertFalse(liveWasReplacedWithEmptyFile())
    }

    @Test
    fun prepared_doesNotDeleteAPreexistingRollback() {
        writeDatabase(live, "current")
        val preserved = File(live.path + ".rollback.preserved")
        writeDatabase(preserved, "previous")
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.PREPARED, preservedRollback = true)

        DatabaseRestoreRecovery.recover(context)

        assertEquals("current", readMarker(live))
        assertEquals("previous", readMarker(File(live.path + ".rollback")))
        assertFalse(preserved.exists())
        assertFalse(journal().exists())
    }

    @Test
    fun oldParked_restoresOriginalWhenTheLiveFileIsMissing() {
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        writeDatabase(DatabaseRestoreRecovery.incomingFile(live), "incoming")
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.OLD_PARKED, preservedRollback = false)

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(rollback.exists())
        assertFalse(DatabaseRestoreRecovery.incomingFile(live).exists())
        assertFalse(journal().exists())
    }

    @Test
    fun oldParked_movesWalAndShmWithTheOriginalDatabase() {
        writeDatabase(live, "original")
        val db = SQLiteDatabase.openDatabase(live.path, null, SQLiteDatabase.OPEN_READWRITE)
        db.rawQuery("PRAGMA journal_mode = WAL", null).use { cursor -> cursor.moveToFirst() }
        db.execSQL("INSERT INTO marker(value) VALUES (?)", arrayOf("from-wal"))
        val wal = File(live.path + "-wal")
        val shm = File(live.path + "-shm")
        assertTrue(wal.isFile && wal.length() > 0L)
        assertTrue(shm.isFile)
        val heldWal = File(live.parentFile, "held-wal")
        val heldShm = File(live.parentFile, "held-shm")
        val heldMain = File(live.parentFile, "held-main")
        live.copyTo(heldMain, overwrite = true)
        wal.copyTo(heldWal, overwrite = true)
        shm.copyTo(heldShm, overwrite = true)
        db.close()
        if (live.exists()) live.delete()
        File(live.path + "-wal").delete()
        File(live.path + "-shm").delete()
        heldMain.copyTo(live, overwrite = true)
        heldWal.copyTo(wal, overwrite = true)
        heldShm.copyTo(shm, overwrite = true)

        DatabaseRestoreRecovery.parkOriginal(live)
        val rollback = File(live.path + ".rollback")
        assertFalse(live.exists())
        assertFalse(wal.exists())
        assertFalse(shm.exists())
        assertTrue(File(rollback.path + "-wal").isFile)
        assertTrue(File(rollback.path + "-shm").isFile)
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.OLD_PARKED, preservedRollback = false)

        DatabaseRestoreRecovery.recover(context)

        val markers = readMarkers(live)
        assertTrue(markers.contains("original"))
        assertTrue(markers.contains("from-wal"))
        assertFalse(rollback.exists())
        assertFalse(File(rollback.path + "-wal").exists())
        assertFalse(File(rollback.path + "-shm").exists())
        assertTrue(isValidSqlite(live))
        heldWal.delete()
        heldShm.delete()
        heldMain.delete()
    }

    @Test
    fun newInstalled_commitsIncomingPreferencesAndDropsTheOriginalCopy() {
        writeDatabase(live, "imported")
        writeDatabase(File(live.path + ".rollback"), "original")
        onboarding().edit().putBoolean("onboarding_completed", false).commit()
        maintenance().edit().putInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, 4).commit()
        DatabaseRestoreRecovery.writeSnapshots(
            live = live,
            original = DatabaseRestoreRecovery.capturePreferences(context),
            incoming = DatabaseRestoreRecovery.incomingPreferences(
                BackupPreferencesSnapshot(
                    onboardingStarted = true,
                    onboardingCompleted = true,
                    historicalImportStartEpochMillis = null,
                    historicalImportCompleted = true,
                    languageTag = AppLocale.TAG_EN,
                    themeMode = "SYSTEM",
                    onboardingSetup = "incoming-bank-selection",
                ),
            ),
        )
        onboarding().edit().putBoolean("onboarding_completed", false).commit()
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.NEW_INSTALLED,
            preservedRollback = false,
        )

        DatabaseRestoreRecovery.recover(context)

        assertEquals("imported", readMarker(live))
        assertFalse(File(live.path + ".rollback").exists())
        assertTrue(onboarding().getBoolean("onboarding_completed", false))
        assertEquals("incoming-bank-selection", onboarding().getString(SharedPrefsOnboardingPreferencesRepository.KEY_SETUP_DRAFT, null))
        assertEquals(AppLocale.TAG_EN, locale().getString(AppLocalePreferences.KEY_LANGUAGE_TAG, null))
        assertFalse(maintenance().contains(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION))
        assertFalse(journal().exists())
    }

    @Test
    fun newInstalled_invalidLiveDatabase_restoresOriginalDatabaseAndPreferences() {
        live.writeBytes(byteArrayOf(1, 2, 3))
        writeDatabase(File(live.path + ".rollback"), "original")
        onboarding().edit().putBoolean("onboarding_completed", true).commit()
        onboarding().edit().putString(SharedPrefsOnboardingPreferencesRepository.KEY_SETUP_DRAFT, "original-bank-selection").commit()
        val original = DatabaseRestoreRecovery.capturePreferences(context).copy(onboardingCompleted = false)
        DatabaseRestoreRecovery.writeSnapshots(
            live = live,
            original = original,
            incoming = original.copy(onboardingCompleted = true, onboardingSetup = "incoming-bank-selection"),
        )
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.NEW_INSTALLED,
            preservedRollback = false,
        )

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals("original-bank-selection", onboarding().getString(SharedPrefsOnboardingPreferencesRepository.KEY_SETUP_DRAFT, null))
        assertFalse(journal().exists())
    }

    @Test
    fun committed_removesRollbackWithoutReplacingTheLiveDatabase() {
        writeDatabase(live, "imported")
        writeDatabase(File(live.path + ".rollback"), "original")
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.COMMITTED, preservedRollback = false)

        DatabaseRestoreRecovery.recover(context)

        assertEquals("imported", readMarker(live))
        assertFalse(File(live.path + ".rollback").exists())
        assertFalse(journal().exists())
    }

    @Test
    fun missingJournal_restoresRollbackWhenTheLiveFileIsGone() {
        writeDatabase(File(live.path + ".rollback"), "original")

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(File(live.path + ".rollback").exists())
    }

    @Test
    fun missingJournal_keepsAValidLiveDatabaseAndItsPreexistingRollback() {
        writeDatabase(live, "current")
        writeDatabase(File(live.path + ".rollback"), "previous")

        DatabaseRestoreRecovery.recover(context)

        assertEquals("current", readMarker(live))
        assertEquals("previous", readMarker(File(live.path + ".rollback")))
    }

    @Test
    fun normalStartup_doesNotIntegrityCheckTheLiveDatabase() {
        writeDatabase(live, "current")
        DatabaseRestoreRecovery.integrityCheckCount = 0

        DatabaseRestoreRecovery.recover(context)
        DatabaseRestoreRecovery.recover(context)

        assertEquals(0, DatabaseRestoreRecovery.integrityCheckCount)
        assertEquals("current", readMarker(live))
    }

    @Test
    fun importInterruptedBeforeJournal_failedCleanupDoesNotBlockStartup() {
        writeDatabase(live, "current")
        val incoming = DatabaseRestoreRecovery.incomingFile(live)
        writeDatabase(incoming, "imported")
        val snapshot = preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeSnapshots(live, original = snapshot, incoming = snapshot)
        SensitiveFileCleanup.beforeUnlink = { file ->
            if (file.name.contains(".incoming") || file.name.contains(".prefs-")) error("disk full")
        }
        try {
            DatabaseRestoreRecovery.recover(context)
        } finally {
            SensitiveFileCleanup.beforeUnlink = null
        }

        assertEquals("current", readMarker(live))
    }

    @Test
    fun importInterruptedBeforeJournal_withRollbackAtRest_dropsStagedFilesAndKeepsRollback() {
        writeDatabase(live, "current")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "previous")
        val incoming = DatabaseRestoreRecovery.incomingFile(live)
        writeDatabase(incoming, "imported")
        val snapshot = preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeSnapshots(live, original = snapshot, incoming = snapshot)

        DatabaseRestoreRecovery.recover(context)

        assertEquals("current", readMarker(live))
        assertEquals("previous", readMarker(rollback))
        assertFalse(incoming.exists())
        assertFalse(File(live.path + ".prefs-original").exists())
        assertFalse(File(live.path + ".prefs-incoming").exists())
    }

    @Test
    fun importInterruptedBeforeJournal_dropsStagedFilesWithoutIntegrityCheck() {
        writeDatabase(live, "current")
        val incoming = DatabaseRestoreRecovery.incomingFile(live)
        writeDatabase(incoming, "imported")
        val snapshot = preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeSnapshots(live, original = snapshot, incoming = snapshot)
        DatabaseRestoreRecovery.integrityCheckCount = 0

        DatabaseRestoreRecovery.recover(context)

        assertEquals(0, DatabaseRestoreRecovery.integrityCheckCount)
        assertEquals("current", readMarker(live))
        assertFalse(incoming.exists())
        assertFalse(File(live.path + ".prefs-original").exists())
        assertFalse(File(live.path + ".prefs-incoming").exists())
    }

    @Test
    fun freshInstall_doesNotCreateADatabaseFile() {
        DatabaseRestoreRecovery.recover(context)

        assertFalse(live.exists())
    }

    @Test
    fun unrecoverableJournal_doesNotReplaceEitherCopy() {
        live.writeText("bad-live")
        val rollback = File(live.path + ".rollback")
        rollback.writeText("bad-rollback")
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.OLD_PARKED, preservedRollback = false)

        try {
            DatabaseRestoreRecovery.recover(context)
            org.junit.Assert.fail("expected incomplete restore")
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            assertTrue(error.message.orEmpty().contains("Parked original"))
        }

        assertEquals("bad-live", live.readText())
        assertEquals("bad-rollback", rollback.readText())
        assertTrue(journal().exists())
    }

    @Test
    fun advancingOldParkedToNewInstalled_interruptionKeepsOriginalDatabaseAndPreferences() {
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        writeDatabase(live, "imported")
        val original = preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 7)
        val incoming = preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null)
        DatabaseRestoreRecovery.writeSnapshots(live, original, incoming)
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 7)
        DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.OLD_PARKED, preservedRollback = false)
        DatabaseRestoreRecovery.afterJournalTempDurable = { stage ->
            if (stage == DatabaseRestoreRecovery.Stage.NEW_INSTALLED) {
                throw DatabaseRestoreRecovery.ProcessTerminated(stage)
            }
        }

        try {
            DatabaseRestoreRecovery.writeJournal(
                live,
                DatabaseRestoreRecovery.Stage.NEW_INSTALLED,
                preservedRollback = false,
            )
            org.junit.Assert.fail("expected interruption before the journal replace")
        } catch (error: DatabaseRestoreRecovery.ProcessTerminated) {
            assertEquals("NEW_INSTALLED", error.message?.substringAfterLast(' '))
        }

        assertTrue(journal().readText().contains("stage=OLD_PARKED"))
        assertTrue(journalTemp().readText().contains("stage=NEW_INSTALLED"))
        DatabaseRestoreRecovery.afterJournalTempDurable = null

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(7, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(rollback.exists())
        assertFalse(journal().exists())
        assertFalse(journalTemp().exists())
    }

    @Test
    fun advancingNewInstalledToCommitted_interruptionKeepsImportedDatabaseAndPreferences() {
        val rollback = File(live.path + ".rollback")
        writeDatabase(live, "imported")
        writeDatabase(rollback, "original")
        val original = preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 4)
        val incoming = preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null)
        DatabaseRestoreRecovery.writeSnapshots(live, original, incoming)
        applyMixedPreferences(onboardingCompleted = false, reparsedSchemaVersion = 4)
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.NEW_INSTALLED,
            preservedRollback = false,
        )
        DatabaseRestoreRecovery.afterJournalTempDurable = { stage ->
            if (stage == DatabaseRestoreRecovery.Stage.COMMITTED) {
                throw DatabaseRestoreRecovery.ProcessTerminated(stage)
            }
        }

        try {
            DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.COMMITTED, preservedRollback = false)
            org.junit.Assert.fail("expected interruption before the journal replace")
        } catch (error: DatabaseRestoreRecovery.ProcessTerminated) {
            assertEquals("COMMITTED", error.message?.substringAfterLast(' '))
        }

        assertTrue(journal().readText().contains("stage=NEW_INSTALLED"))
        assertTrue(journalTemp().readText().contains("stage=COMMITTED"))
        DatabaseRestoreRecovery.afterJournalTempDurable = null

        DatabaseRestoreRecovery.recover(context)

        assertEquals("imported", readMarker(live))
        assertTrue(onboarding().getBoolean("onboarding_completed", false))
        assertFalse(maintenance().contains(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION))
        assertFalse(rollback.exists())
        assertFalse(journal().exists())
    }

    @Test
    fun corruptJournal_restoresOriginalDatabaseAndPreferencesTogether() {
        val rollback = File(live.path + ".rollback")
        writeDatabase(live, "imported")
        writeDatabase(rollback, "original")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 9),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 9)
        journal().writeText("stage=NEW_INST")

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(9, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(rollback.exists())
        assertFalse(journal().exists())
    }

    @Test
    fun corruptJournal_whenNeitherDatabaseIsValid_failsClosed() {
        live.writeText("bad-live")
        val rollback = File(live.path + ".rollback")
        rollback.writeText("bad-rollback")
        journal().writeText("stage=COMMITTED\npreservedRollback=tru")

        try {
            DatabaseRestoreRecovery.recover(context)
            org.junit.Assert.fail("expected fail closed")
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            assertTrue(error.message.orEmpty().contains("unreadable"))
        }

        assertEquals("bad-live", live.readText())
        assertEquals("bad-rollback", rollback.readText())
        assertFalse(live.readText().startsWith("SQLite format 3"))
    }

    @Test
    fun committedInvalidLive_restoresOriginalDatabaseAndPreferencesTogether() {
        resumeCommittedFallback(stopAfter = null)
    }

    @Test
    fun committedInvalidLive_missingRollback_doesNotPromotePreservedRollback() {
        assertPreservedRollbackIsNotTheCurrentOriginal(expectedRollback = null)
    }

    @Test
    fun committedInvalidLive_corruptRollback_doesNotPromotePreservedRollback() {
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "corrupt")
        val truncated = rollback.readBytes().copyOf(100)
        assertPreservedRollbackIsNotTheCurrentOriginal(truncated)
    }

    @Test
    fun committedFallback_invalidAfterMove_keepsEvidenceAndImportedPreferences() {
        live.writeText("imported-broken")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 6),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.COMMITTED,
            preservedRollback = false,
        )
        DatabaseRestoreRecovery.afterOriginalRestoreStep = { step ->
            if (step == DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_DATABASE) {
                live.writeText("torn-after-move")
            }
        }

        try {
            DatabaseRestoreRecovery.cleanupCommitted(context, live)
            org.junit.Assert.fail("expected the moved database to fail verification")
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            assertTrue(error.message.orEmpty().contains("not valid"))
        }
        DatabaseRestoreRecovery.afterOriginalRestoreStep = null

        assertEquals("torn-after-move", live.readText())
        assertTrue(journal().readText().startsWith("stage=ORIGINAL_SELECTED"))
        assertTrue(File(live.path + ".prefs-original").exists())
        assertTrue(File(live.path + ".prefs-incoming").exists())
        assertTrue(onboarding().getBoolean("onboarding_completed", false))
        assertEquals(1, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))

        try {
            DatabaseRestoreRecovery.recover(context)
            org.junit.Assert.fail("expected restart to stay fail closed")
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            assertTrue(error.message.orEmpty().contains("not valid"))
        }

        assertEquals("torn-after-move", live.readText())
        assertTrue(journal().exists())
        assertTrue(File(live.path + ".prefs-original").exists())
        assertTrue(onboarding().getBoolean("onboarding_completed", false))
        assertEquals(1, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
    }

    @Test
    fun committedInvalidLive_keepsPreexistingRollbackBesideTheRestoredOriginal() {
        live.writeText("imported-broken")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        val preserved = File(live.path + ".rollback.preserved")
        writeDatabase(preserved, "previous")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 6),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.COMMITTED,
            preservedRollback = true,
        )

        DatabaseRestoreRecovery.cleanupCommitted(context, live)

        assertEquals("original", readMarker(live))
        assertEquals("previous", readMarker(rollback))
        assertFalse(preserved.exists())
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(6, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(journal().exists())
    }

    @Test
    fun committedFallback_crashAfterOriginalMainMoves_finishesOriginalRestore() {
        resumeCommittedFallback(stopAfter = DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_MAIN)
    }

    @Test
    fun rollbackWithoutJournal_crashAfterMainMoves_keepsOriginalPreferences() {
        live.writeText("imported-broken")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        File(rollback.path + "-wal").writeText("wal-bytes")
        File(rollback.path + "-shm").writeText("shm-bytes")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 6),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.afterOriginalRestoreStep = { step ->
            if (step == DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_MAIN) {
                throw DatabaseRestoreRecovery.ProcessTerminated(DatabaseRestoreRecovery.Stage.ORIGINAL_SELECTED)
            }
        }

        try {
            DatabaseRestoreRecovery.recover(context)
            org.junit.Assert.fail("expected interruption after the original main file moved")
        } catch (error: DatabaseRestoreRecovery.ProcessTerminated) {
            assertTrue(journal().readText().startsWith("stage=ORIGINAL_SELECTED"))
        }
        DatabaseRestoreRecovery.afterOriginalRestoreStep = null

        DatabaseRestoreRecovery.recover(context)

        assertEquals("wal-bytes", File(live.path + "-wal").readText())
        assertEquals("shm-bytes", File(live.path + "-shm").readText())
        File(live.path + "-wal").delete()
        File(live.path + "-shm").delete()
        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(6, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(journal().exists())
        assertFalse(rollback.exists())
    }

    @Test
    fun originalRollback_eachInterruptionFinishesOriginalDatabaseAndPreferences() {
        listOf(
            DatabaseRestoreRecovery.OriginalRestoreStep.BEFORE_MAIN,
            DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_MAIN,
            DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_WAL,
            DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_SHM,
            DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_DATABASE,
            DatabaseRestoreRecovery.OriginalRestoreStep.AFTER_PREFERENCES,
        ).forEach { step ->
            DatabaseRestoreRecovery.deleteRestoreArtifacts(live)
            if (live.exists()) live.delete()
            File(live.path + "-wal").delete()
            File(live.path + "-shm").delete()
            File(live.path + "-journal").delete()
            resumeOriginalRollback(step)
        }
    }

    @Test
    fun crashAfterMovingRollbackMain_beforeWal_restoresTheWholeBundleAndImportCanStart() {
        recoverPartialRollbackMove(moveWal = false)
    }

    @Test
    fun crashAfterMovingRollbackWal_beforeShm_restoresTheWholeBundleAndImportCanStart() {
        recoverPartialRollbackMove(moveWal = true)
    }

    @Test
    fun crashAfterPreservingRollback_beforePrepared_keepsLiveAndPreexistingRollback() {
        writeDatabase(live, "current")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "previous")
        assertTrue(DatabaseRestoreRecovery.preserveExistingRollback(live))
        assertFalse(rollback.exists())
        assertTrue(File(live.path + ".rollback.preserved").exists())
        assertFalse(journal().exists())

        DatabaseRestoreRecovery.recover(context)

        assertEquals("current", readMarker(live))
        assertEquals("previous", readMarker(rollback))
        assertFalse(File(live.path + ".rollback.preserved").exists())
    }

    @Test
    fun corruptJournal_keepsOriginalLiveDatabaseWithOriginalPreferences() {
        writeDatabase(live, "original")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 3),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        journal().writeText("stage=PREPA")
        assertFalse(File(live.path + ".rollback").exists())

        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(3, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(journal().exists())
        assertFalse(File(live.path + ".rollback").exists())
    }

    @Test
    fun missingJournal_whenLiveFileIsNotSqlite_failsClosed() {
        live.writeText("bad-live")

        try {
            DatabaseRestoreRecovery.recover(context)
            org.junit.Assert.fail("expected fail closed")
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            assertTrue(error.message.orEmpty().contains("neither copy"))
        }

        assertEquals("bad-live", live.readText())
        assertFalse(File(live.path + ".rollback").exists())
    }

    /**
     * A database that cannot be copied for its check is not a damaged one. Each row stops one copy, expects
     * [opens] with every file left as it was, then expects [ends] once the copy can be made.
     */
    private data class UncheckedRow(
        /** A stage name, "CORRUPT", or null for no journal. */
        val journal: String?,
        val live: String?,
        val rollback: String?,
        val unchecked: String,
        val opens: Boolean,
        val ends: String,
        val incomingPreferences: Boolean = true,
        val originalPreferences: Boolean = true,
    )

    @Test
    fun uncheckedDatabase_changesNoDatabaseFile_andALaterLaunchFinishes() {
        listOf(
            UncheckedRow("COMMITTED", "imported", "original", unchecked = "live", opens = true, ends = "imported"),
            UncheckedRow("COMMITTED", DAMAGED, "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("NEW_INSTALLED", "imported", "original", unchecked = "live", opens = true, ends = "imported"),
            UncheckedRow("NEW_INSTALLED", "imported", "original", unchecked = "live", opens = false, ends = "original", incomingPreferences = false),
            UncheckedRow("NEW_INSTALLED", "imported", "original", unchecked = "rollback", opens = false, ends = "original", incomingPreferences = false),
            UncheckedRow("NEW_INSTALLED", DAMAGED, "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("PREPARED", "original", null, unchecked = "live", opens = true, ends = "original"),
            UncheckedRow("PREPARED", null, "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("PREPARED", DAMAGED, "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("OLD_PARKED", null, "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("OLD_PARKED", "imported", "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("ORIGINAL_SELECTED", "imported", "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("CORRUPT", "imported", "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow("CORRUPT", "original", null, unchecked = "live", opens = true, ends = "original"),
            UncheckedRow("CORRUPT", "original", DAMAGED, unchecked = "live", opens = false, ends = "original"),
            UncheckedRow("CORRUPT", "imported", null, unchecked = "live", opens = false, ends = "closed", originalPreferences = false),
            UncheckedRow(null, "original", "previous", unchecked = "live", opens = true, ends = "original"),
            UncheckedRow(null, DAMAGED, "original", unchecked = "rollback", opens = false, ends = "original"),
            UncheckedRow(null, null, "original", unchecked = "rollback", opens = false, ends = "original"),
        ).forEach { row ->
            tearDown()
            setUp()
            arrange(row)
            val unchecked = if (row.unchecked == "live") live else File(live.path + ".rollback")
            DatabaseRestoreRecovery.duringIntegrityCopy = { if (it == unchecked) throw java.io.IOException("No space left on device") }
            val before = restoreFiles()

            val stopped = recoverFailure()

            assertEquals("$row: ${stopped?.message}", row.opens, stopped == null)
            if (stopped != null) assertTrue("$row: ${stopped.message}", stopped.message.orEmpty().contains("could not be checked"))
            assertEquals("$row", before - JOURNAL_NAME, restoreFiles() - JOURNAL_NAME)
            if (row.journal == "NEW_INSTALLED" && row.opens) {
                assertTrue("$row", journal().readText().startsWith("stage=COMMITTED"))
                assertTrue("$row", onboarding().getBoolean("onboarding_completed", false))
            } else {
                assertEquals("$row", before[JOURNAL_NAME], restoreFiles()[JOURNAL_NAME])
            }

            DatabaseRestoreRecovery.duringIntegrityCopy = null
            val later = recoverFailure()
            if (row.ends == "closed") {
                assertTrue("$row: ${later?.message}", later?.message.orEmpty().contains("cannot pair"))
            } else {
                assertEquals("$row", null, later)
                assertEquals("$row", row.ends, readMarker(live))
                assertEquals("$row", row.ends == "imported", onboarding().getBoolean("onboarding_completed", false))
                assertFalse("$row", journal().exists())
                assertFalse("$row", File(live.path + ".prefs-original").exists())
                // A rollback that was never this restore's original stays where it was.
                assertEquals("$row", row.rollback == "previous" || row.rollback == DAMAGED, File(live.path + ".rollback").exists())
            }
        }
    }

    @Test
    fun committed_whenTheCheckFailsForAnotherReason_keepsTheFinishedImport() {
        listOf(
            android.database.sqlite.SQLiteFullException(),
            android.database.sqlite.SQLiteDiskIOException(),
            android.database.sqlite.SQLiteCantOpenDatabaseException(),
            android.database.sqlite.SQLiteOutOfMemoryException(),
            IllegalStateException("no cursor window"),
        ).forEach { error ->
            tearDown()
            setUp()
            arrange(UncheckedRow("COMMITTED", "imported", "original", unchecked = "live", opens = true, ends = "imported"))
            DatabaseRestoreRecovery.duringIntegrityCopy = { if (it == live) throw error }

            DatabaseRestoreRecovery.recover(context)

            assertEquals("imported", readMarker(live))
            assertEquals("original", readMarker(File(live.path + ".rollback")))
            assertTrue(journal().readText().startsWith("stage=COMMITTED"))
        }
    }

    @Test
    fun failedScratchCleanup_neitherChangesTheCheckNorLeavesTheCopy() {
        arrange(UncheckedRow("COMMITTED", "imported", "original", unchecked = "", opens = true, ends = "imported"))
        SensitiveFileCleanup.beforeUnlink = { if (it.path.contains(".integrity-check")) error("disk full") }

        DatabaseRestoreRecovery.recover(context)

        assertEquals("imported", readMarker(live))
        assertFalse(File(live.path + ".rollback").exists())
        assertFalse(journal().exists())
        assertFalse(File(live.path + ".integrity-check").exists())
    }

    @Test
    fun selectedOriginal_uncheckedAfterItMoved_finishesOnALaterLaunch() {
        arrange(UncheckedRow("ORIGINAL_SELECTED", "imported", "original", unchecked = "live", opens = false, ends = "original"))
        onboarding().edit().putBoolean("onboarding_completed", true).commit()
        DatabaseRestoreRecovery.duringIntegrityCopy = { if (it == live) throw java.io.IOException("No space left on device") }

        assertTrue(recoverFailure()?.message.orEmpty().contains("could not be checked"))
        assertTrue(journal().readText().startsWith("stage=ORIGINAL_SELECTED"))
        assertTrue(File(live.path + ".prefs-original").exists())

        DatabaseRestoreRecovery.duringIntegrityCopy = null
        DatabaseRestoreRecovery.recover(context)

        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertFalse(journal().exists())
    }

    @Test
    fun abortedImport_uncheckedOriginal_leavesTheRestoreForTheNextLaunch() {
        arrange(UncheckedRow("PREPARED", "original", null, unchecked = "live", opens = true, ends = "original"))
        DatabaseRestoreRecovery.duringIntegrityCopy = { if (it == live) throw java.io.IOException("No space left on device") }
        val before = restoreFiles()

        DatabaseRestoreRecovery.failImport(context, live)

        assertEquals(before, restoreFiles())
    }

    @Test
    fun committed_damagedLiveWithASqliteHeader_goesBackToTheOriginal() {
        val truncated = File(live.path + ".truncated")
        SQLiteDatabase.openOrCreateDatabase(truncated, null).use { db ->
            db.execSQL("CREATE TABLE marker(value TEXT NOT NULL)")
            repeat(200) { db.execSQL("INSERT INTO marker(value) VALUES (?)", arrayOf("x".repeat(200))) }
        }
        val half = truncated.readBytes().let { it.copyOf(it.size / 2) }
        truncated.delete()
        for (bytes in listOf(half, DAMAGED_CONTENT.toByteArray())) {
            tearDown()
            setUp()
            arrange(UncheckedRow("COMMITTED", "imported", "original", unchecked = "", opens = true, ends = "original"))
            live.writeBytes(bytes)

            DatabaseRestoreRecovery.recover(context)

            assertEquals("original", readMarker(live))
            assertFalse(onboarding().getBoolean("onboarding_completed", true))
        }
    }

    private fun arrange(row: UncheckedRow) {
        fun put(file: File, content: String?) {
            if (content == DAMAGED) file.writeText(DAMAGED_CONTENT) else if (content != null) writeDatabase(file, content)
        }
        put(live, row.live)
        put(File(live.path + ".rollback"), row.rollback)
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = null),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        if (!row.originalPreferences) File(live.path + ".prefs-original").delete()
        if (!row.incomingPreferences) File(live.path + ".prefs-incoming").delete()
        onboarding().edit().putBoolean("onboarding_completed", row.journal == "COMMITTED").commit()
        when (row.journal) {
            null -> Unit
            "CORRUPT" -> journal().writeText("stage=")
            else -> DatabaseRestoreRecovery.writeJournal(live, DatabaseRestoreRecovery.Stage.valueOf(row.journal), preservedRollback = false)
        }
    }

    private fun recoverFailure(): DatabaseRestoreRecovery.IncompleteRestoreException? =
        try {
            DatabaseRestoreRecovery.recover(context)
            null
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            error
        }

    /** Every file and folder of the live database and its restore, by name. */
    private fun restoreFiles(): Map<String, List<Byte>> =
        live.parentFile!!.listFiles().orEmpty().filter { it.name.startsWith(live.name) }
            .associate { it.name to if (it.isFile) it.readBytes().toList() else emptyList() }

    private fun assertPreservedRollbackIsNotTheCurrentOriginal(expectedRollback: ByteArray?) {
        live.writeText("imported-broken")
        val rollback = File(live.path + ".rollback")
        if (expectedRollback == null) {
            rollback.delete()
        } else {
            rollback.writeBytes(expectedRollback)
        }
        val preserved = File(live.path + ".rollback.preserved")
        writeDatabase(preserved, "older")
        val preservedWal = File(preserved.path + "-wal")
        preservedWal.writeText("older-wal")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 6),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.COMMITTED,
            preservedRollback = true,
        )
        val journalText = journal().readText()

        try {
            DatabaseRestoreRecovery.recover(context)
            org.junit.Assert.fail("expected fail closed")
        } catch (error: DatabaseRestoreRecovery.IncompleteRestoreException) {
            assertTrue(error.message.orEmpty().contains("no valid database"))
        }

        assertEquals("imported-broken", live.readText())
        if (expectedRollback == null) {
            assertFalse(rollback.exists())
        } else {
            assertTrue(expectedRollback.contentEquals(rollback.readBytes()))
        }
        assertEquals("older", readMarker(preserved))
        assertEquals("older-wal", preservedWal.readText())
        assertEquals(journalText, journal().readText())
        assertTrue(journalText.startsWith("stage=COMMITTED"))
        assertTrue(File(live.path + ".prefs-original").exists())
        assertTrue(File(live.path + ".prefs-incoming").exists())
        assertTrue(onboarding().getBoolean("onboarding_completed", false))
        assertEquals(1, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
    }

    private fun resumeCommittedFallback(stopAfter: DatabaseRestoreRecovery.OriginalRestoreStep?) {
        live.writeText("imported-broken")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        File(rollback.path + "-wal").writeText("wal-bytes")
        File(rollback.path + "-shm").writeText("shm-bytes")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 6),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.COMMITTED,
            preservedRollback = false,
        )
        if (stopAfter != null) {
            DatabaseRestoreRecovery.afterOriginalRestoreStep = { step ->
                if (step == stopAfter) {
                    throw DatabaseRestoreRecovery.ProcessTerminated(DatabaseRestoreRecovery.Stage.ORIGINAL_SELECTED)
                }
            }
        }
        try {
            DatabaseRestoreRecovery.cleanupCommitted(context, live)
            if (stopAfter != null) {
                org.junit.Assert.fail("expected interruption after $stopAfter")
            }
        } catch (error: DatabaseRestoreRecovery.ProcessTerminated) {
            if (stopAfter == null) throw error
            assertTrue(journal().readText().startsWith("stage=ORIGINAL_SELECTED"))
            assertTrue(onboarding().getBoolean("onboarding_completed", false))
            assertEquals(1, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
            assertTrue(File(live.path + ".prefs-original").exists())
        }
        DatabaseRestoreRecovery.afterOriginalRestoreStep = null
        if (stopAfter != null) {
            DatabaseRestoreRecovery.recover(context)
        }

        assertEquals("wal-bytes", File(live.path + "-wal").readText())
        assertEquals("shm-bytes", File(live.path + "-shm").readText())
        File(live.path + "-wal").delete()
        File(live.path + "-shm").delete()
        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(6, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(journal().exists())
        assertFalse(rollback.exists())
        assertFalse(File(live.path + ".prefs-original").exists())
        assertFalse(File(live.path + ".prefs-incoming").exists())
    }

    private fun resumeOriginalRollback(stopAfter: DatabaseRestoreRecovery.OriginalRestoreStep) {
        writeDatabase(live, "imported")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "original")
        File(rollback.path + "-wal").writeText("wal-bytes")
        File(rollback.path + "-shm").writeText("shm-bytes")
        DatabaseRestoreRecovery.writeSnapshots(
            live,
            preferenceSnapshot(onboardingCompleted = false, reparsedSchemaVersion = 6),
            preferenceSnapshot(onboardingCompleted = true, reparsedSchemaVersion = null),
        )
        applyMixedPreferences(onboardingCompleted = true, reparsedSchemaVersion = 1)
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.NEW_INSTALLED,
            preservedRollback = false,
        )
        DatabaseRestoreRecovery.afterOriginalRestoreStep = { step ->
            if (step == stopAfter) throw DatabaseRestoreRecovery.ProcessTerminated(DatabaseRestoreRecovery.Stage.ORIGINAL_SELECTED)
        }

        try {
            DatabaseRestoreRecovery.restoreOriginalFilesForTest(context, live)
            org.junit.Assert.fail("expected interruption at $stopAfter")
        } catch (error: DatabaseRestoreRecovery.ProcessTerminated) {
            assertTrue(journal().readText().startsWith("stage=ORIGINAL_SELECTED"))
        }
        DatabaseRestoreRecovery.afterOriginalRestoreStep = null

        DatabaseRestoreRecovery.recover(context)

        assertEquals("wal-bytes", File(live.path + "-wal").readText())
        assertEquals("shm-bytes", File(live.path + "-shm").readText())
        File(live.path + "-wal").delete()
        File(live.path + "-shm").delete()
        assertEquals("original", readMarker(live))
        assertFalse(onboarding().getBoolean("onboarding_completed", true))
        assertEquals(6, maintenance().getInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, -1))
        assertFalse(journal().exists())
        assertFalse(rollback.exists())
        assertFalse(File(rollback.path + "-wal").exists())
        assertFalse(File(rollback.path + "-shm").exists())
    }

    private fun recoverPartialRollbackMove(moveWal: Boolean) {
        writeDatabase(live, "current")
        val rollback = File(live.path + ".rollback")
        writeDatabase(rollback, "previous")
        val rollbackWal = File(rollback.path + "-wal")
        val rollbackShm = File(rollback.path + "-shm")
        rollbackWal.writeText("wal-bytes")
        rollbackShm.writeText("shm-bytes")
        val preserved = File(live.path + ".rollback.preserved")
        assertTrue(rollback.renameTo(preserved))
        if (moveWal) {
            assertTrue(rollbackWal.renameTo(File(preserved.path + "-wal")))
        }
        DatabaseRestoreRecovery.writeJournal(
            live,
            DatabaseRestoreRecovery.Stage.PREPARED,
            preservedRollback = true,
        )

        DatabaseRestoreRecovery.recover(context)

        assertEquals("wal-bytes", rollbackWal.readText())
        assertEquals("shm-bytes", rollbackShm.readText())
        assertFalse(preserved.exists())
        assertFalse(File(preserved.path + "-wal").exists())
        assertFalse(File(preserved.path + "-shm").exists())
        assertTrue(DatabaseRestoreRecovery.hasPreexistingRollback(live))
        assertTrue(DatabaseRestoreRecovery.preserveExistingRollback(live))
        assertFalse(rollback.exists())
        assertFalse(rollbackWal.exists())
        assertFalse(rollbackShm.exists())
        assertEquals("wal-bytes", File(preserved.path + "-wal").readText())
        assertEquals("shm-bytes", File(preserved.path + "-shm").readText())
        assertEquals("current", readMarker(live))
        assertEquals("previous", readMarker(preserved))
        DatabaseRestoreRecovery.parkOriginal(live)
        assertEquals("current", readMarker(rollback))
    }

    private fun journal(): File = File(live.path + ".restore-journal")

    private fun journalTemp(): File = File(journal().path + ".tmp")

    private fun preferenceSnapshot(
        onboardingCompleted: Boolean,
        reparsedSchemaVersion: Int?,
    ): DatabaseRestoreRecovery.PreferenceSnapshot {
        val captured = DatabaseRestoreRecovery.capturePreferences(context)
        return captured.copy(
            onboardingCompleted = onboardingCompleted,
            reparsedSchemaVersion = reparsedSchemaVersion,
        )
    }

    private fun applyMixedPreferences(onboardingCompleted: Boolean, reparsedSchemaVersion: Int) {
        onboarding().edit().putBoolean("onboarding_completed", onboardingCompleted).commit()
        maintenance().edit()
            .putInt(MaintenancePreferences.KEY_LAST_REPARSED_SCHEMA_VERSION, reparsedSchemaVersion)
            .commit()
    }

    private fun onboarding() =
        context.getSharedPreferences(SharedPrefsOnboardingPreferencesRepository.PREFS_NAME, Context.MODE_PRIVATE)

    private fun maintenance() =
        context.getSharedPreferences(MaintenancePreferences.PREFS_NAME, Context.MODE_PRIVATE)

    private fun locale() =
        context.getSharedPreferences(AppLocalePreferences.PREFS_NAME, Context.MODE_PRIVATE)

    private fun liveWasReplacedWithEmptyFile(): Boolean = live.exists() && live.length() == 0L

    private fun writeDatabase(file: File, marker: String) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE marker(value TEXT NOT NULL)")
            db.execSQL("INSERT INTO marker(value) VALUES (?)", arrayOf(marker))
        }
    }

    private fun readMarker(file: File): String = readMarkers(file).single()

    private fun readMarkers(file: File): List<String> =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT value FROM marker ORDER BY rowid", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.getString(0))
                }
            }
        }

    private fun isValidSqlite(file: File): Boolean =
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("PRAGMA integrity_check", null).use { cursor ->
                cursor.moveToFirst() && cursor.getString(0) == "ok"
            }
        }

    private companion object {
        const val DAMAGED = "damaged"

        /** A valid header, so only SQLite itself can tell that the rest is damaged. */
        val DAMAGED_CONTENT = "SQLite format 3\u0000" + "damaged".repeat(1_000)
        const val JOURNAL_NAME = MasroofDatabase.NAME + ".restore-journal"
    }
}
