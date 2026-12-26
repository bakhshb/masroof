package com.baraa.masroof.application.patterns

import com.baraa.masroof.engine.bank.patterns.SenderIdentity
import com.baraa.masroof.data.patterns.MessagePatternStore
import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.engine.bank.patterns.BankMessagePatterns
import com.baraa.masroof.engine.bank.patterns.SavedMessagePattern
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Financial approval, import and eligible pending application are explicit actions. */
class MessagePatternsWorkflow(
    private val store: MessagePatternStore,
    private val accessGate: DatabaseAccessGate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pendingPreview: PendingPatternsWorkflow? = null,
    private val bundledBanks: List<BankMessagePatterns> = emptyList(),
    private val activation: PatternApprovalWorkflow? = null,
    private val appLogService: com.baraa.masroof.application.logging.AppLog,
) {
    /** Pattern screens report caught failures here so they reach the app log. */
    fun reportFailure(action: String, error: Throwable) {
        appLogService.failure(com.baraa.masroof.application.logging.AppLogCategories.PARSE, action, error)
    }

    /** Runs a step of the pattern screen [action]; a failure is reported and shown by [onFailed], never thrown. */
    suspend fun attempt(action: String, onFailed: () -> Unit, step: suspend () -> Unit) {
        try {
            step()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailure(action, e)
            onFailed()
        }
    }
    val canPreviewPending: Boolean get() = pendingPreview != null
    val canApplyPending: Boolean get() = pendingPreview?.canApply == true
    val canApprove: Boolean get() = activation != null
    suspend fun patternCards(bankId: String) = requireNotNull(activation).cards(bankId)
    suspend fun patternAccounts(bankId: String) = requireNotNull(activation).accounts(bankId)
    suspend fun confirmPatternAccount(bankId: String, last4: String) = requireNotNull(activation).confirmAccount(bankId, last4)
    suspend fun previewFinancial(generation: Long, bankId: String, patternId: String, operation: PatternOperation, accountId: String?,
        body: String, referenceField: String?, contextReferences: Set<String>, currency: com.baraa.masroof.core.money.Currency? = null, cardId: String? = null) =
        requireNotNull(activation).preview(generation, bankId, patternId, operation, accountId, body, referenceField, contextReferences, currency?.let { com.baraa.masroof.finance.value.Currency.valueOf(it.name) }, cardId)
    /** The approval, then any wallet links it enables; returns the configuration after both. */
    suspend fun saveFinancial(preview: PatternFinancialPreview): com.baraa.masroof.engine.bank.patterns.MessagePatternConfiguration {
        val saved = requireNotNull(activation).save(preview)
        linkWalletBuiltIns(setOf(preview.pattern.bankId))
        return withContext(ioDispatcher) { accessGate.withAccess { store.load() } }.takeIf { it.generation > saved.generation } ?: saved
    }

    /** Best effort: a failed link leaves the built-in patterns waiting for approval, never a half-saved approval. */
    suspend fun linkWalletBuiltIns(bankIds: Set<String>? = null) {
        val activation = activation ?: return
        try {
            load()
            activation.linkWalletBuiltIns(bundledBanks.flatMap { bank -> bank.patterns.map { it.id } }.toSet(), bankIds)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            reportFailure("linkWalletBuiltIns", e)
        }
    }
    suspend fun applyPending(bankId: String, generation: Long, patternId: String? = null) =
        requireNotNull(pendingPreview).apply(bankId, generation, patternId)
    suspend fun approvalExamples(bankId: String, generation: Long, patternId: String) =
        pendingPreview?.approvalExamples(bankId, generation, patternId).orEmpty()

    suspend fun previewPending(bankId: String, generation: Long, forceEnabledPatternId: String? = null) =
        requireNotNull(pendingPreview) { "Pending preview is unavailable" }.preview(bankId, generation, forceEnabledPatternId = forceEnabledPatternId)

    /** What the patterns of [bankId] say about one waiting review; null when they have nothing to add. */
    suspend fun reviewPatternState(bankId: String, reviewId: String): ReviewPatternState? =
        if (canApprove) pendingPreview?.reviewState(bankId, reviewId) else null

    suspend fun catalog(): PatternCatalog = load().toCatalog()

    suspend fun load() = withContext(ioDispatcher) {
        val existing = accessGate.withAccess { store.load() }
        if (bundledBanks.none { MessagePatternStore.installation(existing, it) != null }) existing
        else accessGate.withExclusiveAccess {
            store.installMissingBanks(bundledBanks)
        }
    }

    suspend fun addBank(generation: Long, name: String, sender: String, bankId: String? = null) = withContext(ioDispatcher) {
        accessGate.withExclusiveAccess {
            val current = store.load()
            val id = bankId ?: "BANK_${java.util.UUID.randomUUID().toString().replace("-", "")}"
            require(current.banks.none { it.bankId == id }) { "Bank already configured" }
            validateBankEdit(current.banks, id, name, listOf(sender.trim()))
            store.saveBank(generation, BankMessagePatterns(id, listOf(sender.trim()), name.trim())).toCatalog()
        }
    }

    suspend fun updateBank(generation: Long, bankId: String, name: String, senders: List<String>) = withContext(ioDispatcher) {
        accessGate.withExclusiveAccess {
            val current = store.load()
            val bank = current.banks.single { it.bankId == bankId }
            val addresses = senders.map(String::trim).distinctBy(SenderIdentity::key)
            validateBankEdit(current.banks, bankId, name, addresses)
            require(bank.currentPatterns.all { it.sender in addresses }) { "A sender is still used by a pattern" }
            store.saveBank(generation, bank.copy(displayName = name.trim(), senders = addresses, patterns = emptyList())).toCatalog()
        }
    }

    private fun validateBankEdit(banks: List<BankMessagePatterns>, bankId: String, name: String, senders: List<String>) {
        require(name.trim().isNotEmpty() && name.length <= 120)
        require(senders.isNotEmpty() && senders.size <= 16 && senders.all { it.isNotBlank() && it.length <= 120 })
        // Ownership uses the detection rule, so a sender can never be detected as two banks.
        require(senders.all { SenderIdentity.key(it).isNotEmpty() })
        val existing = banks.singleOrNull { it.bankId == bankId }
        val others = banks.filter { it.bankId != bankId }
        require(senders.filterNot { existing?.ownsSender(it) == true }.none { sender ->
            others.any { other -> other.senders.any { SenderIdentity.overlap(it, sender) } } }) {
            "Sender belongs to another bank"
        }
    }

    suspend fun setEnabled(generation: Long, bankId: String, patternId: String, enabled: Boolean) =
        revise(generation, bankId, patternId) { _, current -> current.copy(enabled = enabled) }

    suspend fun deletePattern(generation: Long, bankId: String, patternId: String) = withContext(ioDispatcher) {
        accessGate.withExclusiveAccess { store.deletePattern(generation, bankId, patternId).toCatalog() }
    }

    suspend fun restoreRevision(generation: Long, bankId: String, patternId: String, revision: Int) =
        revise(generation, bankId, patternId) { bank, current ->
            val restored = bank.patterns.single { it.id == patternId && it.revision == revision }
            // An older approval skipped today's account and message checks; only the current approval carries over.
            if (restored.roleProfile == null && restored.factContract != current.factContract) restored.copy(factContract = null) else restored
        }

    private suspend fun revise(generation: Long, bankId: String, patternId: String,
        definition: (BankMessagePatterns, SavedMessagePattern) -> SavedMessagePattern) = withContext(ioDispatcher) {
        accessGate.withExclusiveAccess {
            val snapshot = store.load()
            check(snapshot.generation == generation) { "Pattern configuration changed" }
            val bank = snapshot.banks.single { it.bankId == bankId }
            val current = bank.currentPatterns.single { it.id == patternId }
            val next = definition(bank, current).copy(revision = Math.addExact(current.revision, 1))
            // Two active approved patterns that read the same message would stop it; built-in role rules never collide so.
            fun SavedMessagePattern.canCollide() = enabled && roleProfile == null && factContract != null
            if (next.canCollide() && bank.currentPatterns.any { it.id != patternId && it.canCollide() &&
                    (overlaps(it, next, bankId) || overlaps(next, it, bankId)) })
                throw PatternApprovalException(PatternApprovalProblem.PATTERN_CONFLICT)
            store.saveBank(generation, bank.copy(patterns = listOf(next)))
        }
    }

    suspend fun saveBank(expectedGeneration: Long, bank: BankMessagePatterns) = withContext(ioDispatcher) {
        // ponytail: reuse the existing exclusive gate for rare edits; no second financial/configuration lock hierarchy.
        accessGate.withExclusiveAccess { store.saveBank(expectedGeneration, bank) }
    }
}
