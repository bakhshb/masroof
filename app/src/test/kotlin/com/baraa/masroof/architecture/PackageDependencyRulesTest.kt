package com.baraa.masroof.architecture

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Enforces package-level policy across app and the extracted financial core.
 *
 * Temporary exceptions represent existing dependency debt and must be removed by the roadmap
 * PR named alongside each exception. New exceptions are not permitted.
 */
class PackageDependencyRulesTest {

    @Test
    fun patternPresentation_consumesApplicationModelsOnly() {
        assertPackagesDoNotImport(
            packages = listOf("presentation/patterns"),
            forbiddenImports = listOf("com.baraa.masroof.engine.", "com.baraa.masroof.finance.value."),
        )
    }

    @Test
    fun core_hasNoMasroofDependencies() {
        assertPackagesDoNotImport(
            packages = listOf("core"),
            forbiddenImports = listOf("import com.baraa.masroof."),
        )
    }

    @Test
    fun domainCoreParsingBank_doNotImportAndroidFrameworks() {
        assertPackagesDoNotImport(
            packages = listOf("domain", "core", "parsing", "bank"),
            forbiddenImports = listOf("import android.", "import androidx."),
        )
    }

    @Test
    fun domain_doesNotDependOnHigherLayers() {
        assertPackagesDoNotImport(
            packages = listOf("domain"),
            forbiddenImports = listOf(
                "import com.baraa.masroof.parsing",
                "import com.baraa.masroof.bank",
                "import com.baraa.masroof.data",
                "import com.baraa.masroof.presentation",
                "import android.",
            ),
        )
    }

    @Test
    fun parsing_doesNotDependOnOuterLayers() {
        assertPackagesDoNotImport(
            packages = listOf("parsing"),
            forbiddenImports = outerLayerImports,
        )
    }

    @Test
    fun bank_doesNotDependOnApplicationOrInfrastructure() {
        assertPackagesDoNotImport(
            packages = listOf("bank"),
            forbiddenImports = listOf(
                "import com.baraa.masroof.application.",
                "import com.baraa.masroof.data.",
                "import com.baraa.masroof.presentation.",
                "import com.baraa.masroof.sms.",
            ),
        )
    }

    @Test
    fun data_doesNotDependOnUiOrSms() {
        assertPackagesDoNotImport(
            packages = listOf("data"),
            forbiddenImports = listOf(
                "import com.baraa.masroof.presentation.",
                "import com.baraa.masroof.sms.",
            ),
        )
    }

    @Test
    fun application_doesNotDependOnPresentationOutsideTemporaryExceptions() {
        assertPackagesDoNotImport(
            packages = listOf("application"),
            forbiddenImports = listOf("import com.baraa.masroof.presentation."),
        )
    }

    @Test
    fun sms_doesNotOrchestrateApplicationOutsideTemporaryExceptions() {
        assertPackagesDoNotImport(
            packages = listOf("sms"),
            forbiddenImports = listOf("import com.baraa.masroof.application."),
        )
    }

    @Test
    fun application_dashboard_doesNotDependOnBank() {
        assertPackagesDoNotImport(
            packages = listOf("application/dashboard"),
            forbiddenImports = listOf("import com.baraa.masroof.bank."),
        )
    }

    /**
     * Screens show prepared facts: identity, ownership, policy, ledger rules and pure engines stay in
     * application and below. No import prefix: a fully qualified name used inline is caught too.
     */
    @Test
    fun presentation_doesNotDependOnInnerLayersOrPureEngines() {
        assertPackagesDoNotImport(
            packages = listOf("presentation"),
            forbiddenImports = presentationBannedPackages,
        )
    }

    /** An application typealias would let presentation use a banned type under an application name. */
    @Test
    fun application_doesNotAliasTypesPresentationMayNotUse() {
        val alias = Regex("""^\s*(?:(?:public|internal|private)\s+)?typealias\s+\w+(?:<[^=]*>)?\s*=\s*(.+)$""")
        val name = Regex("""[A-Za-z_][\w.]*""")
        kotlinFilesIn("application").forEach { file ->
            val source = file.readText()
            // Every type named on the right side counts, including generic arguments (List<FinancialPeriod>).
            source.lineSequence().mapNotNull { alias.find(it)?.groupValues?.get(1) }.flatMap { name.findAll(it).map { m -> m.value } }.forEach { target ->
                val head = target.substringBefore('.')
                val qualified = if (target.startsWith("com.baraa.masroof.")) target
                    else Regex("""^import\s+([\w.]+\.$head)\s*$""", RegexOption.MULTILINE).find(source)?.groupValues?.get(1) ?: target
                assertFalse(
                    "${sourceRelativePath(file)} aliases '$target', which presentation may not use. Add an application type instead.",
                    presentationBannedPackages.any { qualified.startsWith(it) },
                )
            }
        }
    }

    @Test
    fun presentation_navigation_doesNotConstructFinancialContainerIds() {
        assertPackagesDoNotImport(
            packages = listOf("presentation/navigation"),
            forbiddenImports = listOf("com.baraa.masroof.domain.ids.", "FinancialContainerIdFactory"),
        )
    }

    @Test
    fun presentation_viewModels_consumePreparedFinancialFacts() {
        assertFilesDoNotImport(
            files = kotlinFilesIn("presentation").filter { it.name.endsWith("ViewModel.kt") },
            forbiddenImports = listOf(
                "com.baraa.masroof.domain.ids.",
                "FinancialContainerIdFactory",
                "FinancialContainerIdParser",
                "ForeignPurchaseSarConverter",
                "TransactionSarEquivalentResolver",
                "AppliedExchangeRateSyncer",
                "CardTransactionInvolvementResolver",
                "LoanRepaymentAttribution",
                "DebitCardSpendClassifier",
                "DashboardTransactionFactsBuilder",
                ".convertsToSar(",
            ),
        )
    }

    @Test
    fun parsing_validationFirewall_doesNotResolveOwnershipOrTransactionMeaning() {
        listOf("parsing/validator", "parsing/finalize").forEach { pkg ->
            assertTrue("$pkg must exist", kotlinFilesIn(pkg).isNotEmpty())
        }
        assertPackagesDoNotImport(
            packages = listOf("parsing/validator", "parsing/finalize"),
            forbiddenImports = listOf(
                "import com.baraa.masroof.domain.ownership.",
                "import com.baraa.masroof.domain.assembly.",
                "import com.baraa.masroof.domain.matching.",
                "import com.baraa.masroof.domain.repository.",
                "import com.baraa.masroof.domain.model.FinancialTransactionType",
                "import com.baraa.masroof.domain.model.TransferOwnershipType",
            ),
        )
    }

    @Test
    fun liveSmsWork_isExecutionAdapterOnly() {
        val files = listOf(
            "LiveSmsProcessingWorker.kt",
            "LiveSmsWorkScheduler.kt",
            "ExchangeRateEnrichmentScheduler.kt",
        )
            .map { File(sourceRoot, "application/sms/$it") }
        files.forEach { assertTrue("${it.path} must exist", it.isFile) }
        assertFilesDoNotImport(
            files = files,
            forbiddenImports = listOf(
                "import com.baraa.masroof.bank.",
                "import com.baraa.masroof.parsing.",
                "import com.baraa.masroof.data.",
                "import com.baraa.masroof.domain.ownership.",
                "import com.baraa.masroof.domain.assembly.",
                "import com.baraa.masroof.domain.matching.",
                "import com.baraa.masroof.application.transaction.",
            ),
        )
    }

    @Test
    fun dashboardProjection_isReadOnly() {
        val files = listOf(
            "DashboardService.kt",
            "DashboardProjectionBuilder.kt",
            "DashboardEvidenceScope.kt",
            "AppliedExchangeRateSyncer.kt",
            "AnalysisDashboardProjection.kt",
            "AccountsDashboardProjection.kt",
            "CardsDashboardProjection.kt",
            "CommitmentsDashboardProjection.kt",
        ).map { sourceFile("application/dashboard/$it") }
        val writeCalls = listOf(
            ".save(",
            ".update(",
            ".updateAppliedExchangeRate(",
            ".replaceConfirmedHistoricalMerchantRate(",
            ".deleteIfExclusiveRawSmsLink(",
            ".unlinkRawSms(",
        )
        files.forEach { file ->
            assertTrue("${file.path} must exist", file.isFile)
            val source = file.readText()
            writeCalls.forEach { call ->
                assertFalse(
                    "${file.path} must not call '$call'; persist enrichment in an application workflow",
                    source.contains(call),
                )
            }
        }
    }

    @Test
    fun domain_statement_doesNotDependOnOuterLayers() {
        assertPackagesDoNotImport(
            packages = listOf("domain/statement"),
            forbiddenImports = outerLayerImports,
        )
    }

    @Test
    fun statementReconciliation_readsLedgerWithoutWritingIt() {
        val files = listOf(
            "StatementReconciliationService.kt",
            "ImportStatementUseCase.kt",
            "StatementReconciliationWorkflow.kt",
        ).map { File(sourceRoot, "application/statement/$it") }
        val writes = listOf(
            ".save(",
            ".update(",
            ".updateAppliedExchangeRate(",
            ".deleteIfExclusiveRawSmsLink(",
            ".unlinkRawSms(",
        )
        files.forEach { file ->
            assertTrue("${file.path} must exist", file.isFile)
            val source = file.readText()
            writes.forEach { call ->
                assertFalse(
                    "${file.path} must not call '$call'",
                    source.contains(call),
                )
            }
        }
    }

    @Test
    fun domain_loan_hasNoProductionSources() {
        val productionSources = kotlinFilesIn("domain/loan")
        assertTrue(
            "Loan label mapping belongs in bank adapters at parse time",
            productionSources.isEmpty(),
        )
    }

    @Test
    fun application_dashboard_doesNotClassifyBankWordingFromSmsBody() {
        val files = listOf(
            "application/dashboard/CurrentAccountTransactionScope.kt",
            "application/dashboard/DebitCardSpendClassifier.kt",
        ).map(::sourceFile)
        val forbidden = listOf(
            ".body",
            "سداد فاتورة",
            "المفوتر",
            "سداد بطاقة",
            "سحب نقدي",
            "خصمت",
            "تسديد",
        )
        files.forEach { file ->
            assertTrue("${file.path} must exist", file.isFile)
            val source = file.readText()
            forbidden.forEach { phrase ->
                assertFalse(
                    "${file.name} must classify from persisted parse facts, not '$phrase'",
                    source.contains(phrase),
                )
            }
        }
    }

    @Test
    fun application_dashboard_doesNotMapArabicLoanLabels() {
        val forbidden = listOf("تمويل شخصي", "سيارة", "عقار")
        kotlinFilesIn("application/dashboard").forEach { file ->
            val relativePath = sourceRelativePath(file)
            val source = file.readText()
            forbidden.forEach { label ->
                assertFalse(
                    "$relativePath must not map Arabic loan labels; use ParsedEventDetails.loanType",
                    label in source,
                )
            }
        }
    }

    /** Bank days, salary periods and due dates are Riyadh's on every phone; only the app's own log shows phone time. */
    @Test
    fun onlyTheAppLogReadsThePhonesTimeZone() {
        assertFilesDoNotImport(
            files = kotlinFilesIn("."),
            forbiddenImports = listOf("ZoneId.systemDefault(", "Clock.systemDefaultZone(", "LocalDate.now()"),
            allowedFiles = setOf("application/logging/AppLogService.kt", "presentation/settings/SettingsLogsScreen.kt"),
        )
    }

    private fun assertPackagesDoNotImport(
        packages: List<String>,
        forbiddenImports: List<String>,
        allowedFiles: Set<String> = emptySet(),
    ) = assertFilesDoNotImport(
        files = packages.flatMap(::kotlinFilesIn),
        forbiddenImports = forbiddenImports,
        allowedFiles = allowedFiles,
    )

    private fun assertFilesDoNotImport(
        files: List<File>,
        forbiddenImports: List<String>,
        allowedFiles: Set<String> = emptySet(),
    ) {
        assertTrue("Expected Kotlin sources", files.isNotEmpty())
        files.forEach { file ->
            val relativePath = sourceRelativePath(file)
            if (relativePath in allowedFiles) return@forEach
            val source = file.readText()
            forbiddenImports.forEach { forbiddenImport ->
                assertFalse(
                    "$relativePath must not contain '$forbiddenImport'. " +
                        "Add no exceptions; remove the documented temporary exception in its roadmap PR.",
                    source.contains(forbiddenImport),
                )
            }
        }
    }

    private fun kotlinFilesIn(packageName: String): List<File> = sourceRoots.flatMap { source ->
        File(source, packageName).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    // The file in whichever source root holds it; a missing file resolves under app so its "must exist" check fails.
    private fun sourceFile(path: String): File =
        sourceRoots.map { File(it, path) }.firstOrNull { it.isFile } ?: File(sourceRoot, path)

    private fun sourceRelativePath(file: File): String =
        file.canonicalFile.relativeTo(sourceRoots.first { file.canonicalFile.startsWith(it.canonicalFile) }.canonicalFile)
            .invariantSeparatorsPath

    private companion object {
        val sourceRoot = File("src/main/kotlin/com/baraa/masroof")
        val sourceRoots = listOf(
            sourceRoot,
            File("../finance-core/src/main/kotlin/com/baraa/masroof"),
            File("../dashboard-core/src/main/kotlin/com/baraa/masroof"),
            File("../data/src/main/kotlin/com/baraa/masroof"),
        )

        val presentationBannedPackages = listOf(
            "com.baraa.masroof.data.",
            "com.baraa.masroof.sms.",
            "com.baraa.masroof.engine.",
            "com.baraa.masroof.bank.",
            "com.baraa.masroof.parsing.",
            "com.baraa.masroof.analytics.",
            "com.baraa.masroof.ml.",
            "com.baraa.masroof.domain.period.",
            "com.baraa.masroof.domain.ids.",
            "com.baraa.masroof.domain.rules.",
            "com.baraa.masroof.domain.repository.",
            "com.baraa.masroof.domain.ownership.",
            "com.baraa.masroof.domain.assembly.",
            "com.baraa.masroof.domain.matching.",
        )

        val outerLayerImports = listOf(
            "import com.baraa.masroof.application.",
            "import com.baraa.masroof.bank.",
            "import com.baraa.masroof.data.",
            "import com.baraa.masroof.presentation.",
            "import com.baraa.masroof.sms.",
        )
    }
}
