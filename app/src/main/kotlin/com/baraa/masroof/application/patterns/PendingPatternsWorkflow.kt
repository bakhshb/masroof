package com.baraa.masroof.application.patterns

import com.baraa.masroof.bank.BankRoutingResult
import com.baraa.masroof.bank.BankSmsRegistry
import com.baraa.masroof.data.patterns.MessagePatternStore
import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.ParseStatus
import com.baraa.masroof.domain.repository.FinancialTransactionRepository
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.domain.repository.ReviewRepository
import com.baraa.masroof.domain.repository.UserDecisionRepository
import com.baraa.masroof.parsing.repository.ParsedEventRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import com.baraa.masroof.application.ingestion.SmsIngestionResult
import com.baraa.masroof.application.sms.HistoricalSmsBatchProcessor
import com.baraa.masroof.application.sms.HistoricalBatchDerivedResult
import com.baraa.masroof.domain.model.ReviewItem
import com.baraa.masroof.domain.model.ReviewStatus
import com.baraa.masroof.engine.bank.MessageInput
import com.baraa.masroof.engine.bank.ParseStatus as EngineParseStatus
import com.baraa.masroof.engine.bank.MoneyDirection
import com.baraa.masroof.engine.bank.patterns.MessagePatternConfiguration
import com.baraa.masroof.engine.bank.patterns.PatternAccountBinding
import com.baraa.masroof.engine.bank.patterns.PatternAccountRole
import com.baraa.masroof.engine.bank.patterns.PatternFactInterpreter
import com.baraa.masroof.finance.value.BankId

/** [LINK_NEEDED]: a pattern reads everything except the account or card its approval links. Never processed as it is. */
enum class PendingPatternStatus { MATCHED, NO_MATCH, PATTERN_CONFLICT, BANK_CONFLICT, INCOMPLETE, LINK_NEEDED }
data class PendingPatternRow(val reviewId: String, val status: PendingPatternStatus, val matches: List<PatternMatch>) {
    /** Approving [patternId] reads this message: it matches already, or only its link is missing. */
    fun awaits(patternId: String) = (status == PendingPatternStatus.MATCHED || status == PendingPatternStatus.LINK_NEEDED) &&
        matches.single().patternId == patternId
}
data class PendingPatternReport(val generation: Long, val bankId: String, val rows: List<PendingPatternRow>, val limited: Boolean,
    val requiredReviewCount: Int = rows.size) {
    /** Waiting messages [patternId] would read once it is approved with an account or card. */
    fun approvableCount(patternId: String) = rows.count { it.awaits(patternId) }
    fun matchingCount(patternId: String) = rows.count { it.status == PendingPatternStatus.MATCHED && it.matches.single().patternId == patternId }
    /** Patterns that overlap another pattern on at least one pending message. */
    val conflictingPatternIds: Set<String> get() =
        rows.filter { it.status == PendingPatternStatus.PATTERN_CONFLICT }.flatMapTo(hashSetOf()) { row -> row.matches.map { it.patternId } }
}
data class PendingPatternApplyReport(val processed: Int, val posted: Int, val failed: Int?, val incomplete: Boolean, val limited: Boolean,
    val reviewsBefore: Int? = null, val reviewsAfter: Int? = null, val pendingAfter: PendingPatternReport? = null)
/** [awaitingApproval]: the pattern whose approval is all the review needs. [conflict]: two active patterns stopped it. */
data class ReviewPatternState(val awaitingApproval: String? = null, val conflict: Boolean = false)
data class PatternApprovalExample(val reviewId: String, val body: String, val fields: Map<String, PatternText>)

/** Read-only preview; explicit apply rechecks eligibility and delegates to the existing batch pipeline. */
class PendingPatternsWorkflow(
    private val store: MessagePatternStore,
    private val accessGate: DatabaseAccessGate,
    private val reviews: ReviewRepository,
    private val rawMessages: RawSmsRepository,
    private val parsedEvents: ParsedEventRepository,
    private val decisions: UserDecisionRepository,
    private val transactions: FinancialTransactionRepository,
    private val registry: BankSmsRegistry,
    private val batches: HistoricalSmsBatchProcessor? = null,
    private val inTransaction: (suspend (suspend () -> SmsIngestionResult) -> SmsIngestionResult)? = null,
    private val markParseFailed: (suspend (String) -> Unit)? = null,
    private val onChanged: suspend () -> Unit = {},
) {
    val canApply: Boolean get() = batches != null && inTransaction != null

    /** Up to ten waiting messages; the one the approval was opened from, [reviewId], comes first. */
    suspend fun approvalExamples(bankId: String, generation: Long, patternId: String, reviewId: String? = null): List<PatternApprovalExample> = withContext(Dispatchers.IO) {
        accessGate.withAccess {
            // Patterns may be approved while off; read this one as on so its examples can be found.
            val opened = reviewId?.let { preview(bankId, generation, it, patternId).rows }.orEmpty()
            val eligible = (opened + preview(bankId, generation, forceEnabledPatternId = patternId).rows)
                .filter { it.awaits(patternId) }.distinctBy { it.reviewId }.take(10)
            val reviewRows = eligible.mapNotNull { row -> reviews.getById(row.reviewId)?.let { row to it } }
            val raw = rawMessages.getByIds(reviewRows.map { it.second.rawSmsId }).associateBy { it.id }
            reviewRows.mapNotNull { (row, review) -> raw[review.rawSmsId]?.let {
                PatternApprovalExample(row.reviewId, it.body, row.matches.single().fields)
            } }
        }
    }

    /** Why this waiting review was not read, when an approval or switching a pattern off would help; otherwise null. */
    suspend fun reviewState(bankId: String, reviewId: String): ReviewPatternState? = withContext(Dispatchers.IO) {
        accessGate.withAccess {
            val configuration = store.load()
            val bank = configuration.banks.singleOrNull { it.bankId == bankId } ?: return@withAccess null
            val row = preview(bankId, configuration.generation, reviewId).rows.singleOrNull() ?: return@withAccess null
            val patternId = row.matches.singleOrNull()?.patternId
            when (row.status) {
                PendingPatternStatus.LINK_NEEDED -> ReviewPatternState(patternId)
                PendingPatternStatus.MATCHED -> patternId?.takeIf { id -> bank.currentPatterns.single { it.id == id }.factContract == null }
                    ?.let { ReviewPatternState(it) }
                PendingPatternStatus.PATTERN_CONFLICT -> ReviewPatternState(conflict = true)
                else -> null
            }
        }
    }

    /**
     * Runs to the end once started: leaving the screen must not stop between the reparse, which
     * stores SUCCESS rows, and the batch finish that posts them or records their retry.
     */
    suspend fun apply(bankId: String, generation: Long, patternId: String? = null): PendingPatternApplyReport = withContext(Dispatchers.IO + NonCancellable) {
        accessGate.withAccess {
            val before = preview(bankId, generation)
            val current = store.load().banks.single { it.bankId == bankId }
            val approved = current.currentPatterns.filter { it.enabled && it.factContract != null }.map { it.id }.toSet()
            val batch = requireNotNull(batches).startBatch(Bank(bankId))
            val processed = mutableListOf<String>()
            var failed = 0
            val derived = try {
                for (row in before.rows.filter { it.status == PendingPatternStatus.MATCHED && it.matches.single().patternId in approved &&
                        (patternId == null || it.matches.single().patternId == patternId) }) {
                    requireNotNull(inTransaction).invoke {
                        val review = reviews.getById(row.reviewId) ?: return@invoke SmsIngestionResult.Duplicate
                        val decided = decisions.effectiveFor(review.rawSmsId)
                        if (review.status != ReviewStatus.REQUIRED || review.resolutionKind != null ||
                            decided.corrections.isNotEmpty() || transactions.isRawSmsLinked(review.rawSmsId)) {
                            return@invoke SmsIngestionResult.Duplicate
                        }
                        val event = parsedEvents.findByRawSmsId(review.rawSmsId)?.event
                        if (event?.parseStatus == ParseStatus.SUCCESS) return@invoke SmsIngestionResult.Duplicate
                        val raw = rawMessages.getById(review.rawSmsId) ?: return@invoke SmsIngestionResult.Duplicate
                        val selected = decided.selectedBankId ?: event?.bank?.takeUnless { it == Bank.UNKNOWN }?.id
                        if (selected != null && selected != bankId) return@invoke SmsIngestionResult.Duplicate
                        if (selected == null) {
                            val route = registry.route(raw.sender, raw.body)
                            if (route !is BankRoutingResult.Matched || route.adapter.bank.id != bankId) return@invoke SmsIngestionResult.Duplicate
                        }
                        batch.reprocess(raw).also {
                            if (it is SmsIngestionResult.Failed) { failed++; markParseFailed?.invoke(raw.id) }
                            else if (it !is SmsIngestionResult.Duplicate && it !is SmsIngestionResult.NotRelevant) processed += raw.id
                        }
                    }
                }
                batch.finish()
            } finally {
                batch.recoverIfUnfinished()
            }
            var posted = 0
            for (id in processed) if (transactions.isRawSmsLinked(id)) posted++
            val financialFailed = batch.reconciliationSummary?.failed
            val failureCount = if (derived is HistoricalBatchDerivedResult.Incomplete && (financialFailed ?: 0) == 0) null
                else failed + (financialFailed ?: 0)
            // Posted rows must reach other screens even if the refreshed preview fails.
            val after = try { preview(bankId, generation) } finally { onChanged() }
            PendingPatternApplyReport(processed.size, posted, failureCount,
                failed > 0 || derived is HistoricalBatchDerivedResult.Incomplete, before.limited || after.limited,
                before.requiredReviewCount, after.requiredReviewCount, after)
        }
    }
    suspend fun preview(bankId: String, generation: Long, reviewId: String? = null,
        forceEnabledPatternId: String? = null): PendingPatternReport = withContext(Dispatchers.IO) {
        accessGate.withAccess {
            val stored = store.load()
            check(stored.generation == generation) { "Pattern configuration changed" }
            val configuration = if (forceEnabledPatternId == null) stored else stored.copy(banks = stored.banks.map { bank ->
                val current = bank.currentPatterns.singleOrNull { it.id == forceEnabledPatternId && bank.bankId == bankId }
                if (current == null) bank else bank.copy(patterns = bank.patterns.map { if (it === current) it.copy(enabled = true) else it })
            })
            require(configuration.banks.any { it.bankId == bankId }) { "Unknown bank" }
            val interpreter = PatternFactInterpreter(configuration)
            // Only asks which readings a link would complete; its accounts are placeholders and are never shown or stored.
            val linkedInterpreter by lazy { PatternFactInterpreter(configuration.withPlaceholderLinks(bankId)) }
            val required = if (reviewId == null) reviews.listRequired()
                else listOfNotNull(reviews.getById(reviewId)?.takeIf { it.status == ReviewStatus.REQUIRED })
            val rows = mutableListOf<PendingPatternRow>()
            var requiredReviewCount = 0
            var limited = false
            // Bound shown rows per bank after routing, so another bank's queue cannot hide this one.
            scan@ for (batch in required.chunked(200)) {
                val parsed = parsedEvents.listByRawSmsIds(batch.map { it.rawSmsId }).associateBy { it.event.rawSmsId }
                val decided = decisions.effectiveFor(batch.map { it.rawSmsId })
                fun storedBankOf(review: ReviewItem) = decided.getValue(review.rawSmsId).selectedBankId
                    ?: parsed[review.rawSmsId]?.event?.bank?.takeUnless { it == Bank.UNKNOWN }?.id
                // Another bank's stored review is never a candidate; skip its body reads.
                val relevant = batch.filter { storedBankOf(it).let { stored -> stored == null || stored == bankId } }
                val ids = relevant.map { it.rawSmsId }
                val protected = ids.filterTo(hashSetOf()) { decided.getValue(it).corrections.isNotEmpty() }
                val raw = rawMessages.getByIds(ids).associateBy { it.id }
                for (review in relevant) {
                    val event = parsed[review.rawSmsId]?.event
                    val message = raw[review.rawSmsId] ?: continue
                    val storedBank = storedBankOf(review)
                    val candidates = if (storedBank != null) setOf(storedBank) else {
                        val routed = when (val route = registry.route(message.sender, message.body)) {
                            is BankRoutingResult.Matched -> setOf(route.adapter.bank.id)
                            is BankRoutingResult.Ambiguous -> route.banks.mapTo(hashSetOf()) { it.id }
                            else -> emptySet()
                        }
                        routed + configuration.banks.filter { it.ownsSender(message.sender) }.map { it.bankId }
                    }
                    if (bankId !in candidates) continue
                    requiredReviewCount++
                    if (review.resolutionKind != null || review.rawSmsId in protected || transactions.isRawSmsLinked(review.rawSmsId) ||
                        event?.parseStatus == ParseStatus.SUCCESS) continue
                    if (rows.size >= 1_000) { limited = true; break@scan }
                    if (candidates.size != 1) {
                        rows += PendingPatternRow(review.id, PendingPatternStatus.BANK_CONFLICT, emptyList())
                        continue
                    }
                    // One engine pass gives the matched patterns and the decision processing would make.
                    val input = MessageInput(message.id, message.sender, message.body, message.receivedAt, durableSmsReceipt = true)
                    val routed = interpreter.previewRouted(input, BankId(bankId))
                    val matches = routed.matches.map { (pattern, preview) ->
                        PatternMatch(pattern.id, pattern.revision, pattern.label, preview.fields.displayFields())
                    }
                    // The one unapproved taught match stays a plain match, even beside a bundled role, so approval can use
                    // it as an example. Otherwise follow the interpreter: a taught pattern may complete a bundled role,
                    // and a match that still cannot finish the message would only return to review when processed.
                    val unapproved = routed.matches.filter { it.first.roleProfile == null }.singleOrNull()
                        ?.takeIf { it.first.factContract == null }?.first?.id
                    val interpretation = routed.interpretation.takeUnless { unapproved != null }
                    val chosen = matches.filter { it.patternId == (unapproved ?: interpretation?.patternProvenance?.patternId) }
                    val status = when {
                        matches.isEmpty() -> PendingPatternStatus.NO_MATCH
                        chosen.size == 1 && (interpretation == null || interpretation.status == EngineParseStatus.SUCCESS) ->
                            PendingPatternStatus.MATCHED
                        chosen.size == 1 && linkedInterpreter.interpretRouted(input, BankId(bankId)).let {
                            it.status == EngineParseStatus.SUCCESS && it.patternProvenance?.patternId == chosen.single().patternId
                        } -> PendingPatternStatus.LINK_NEEDED
                        chosen.size == 1 || matches.size == 1 -> PendingPatternStatus.INCOMPLETE
                        else -> PendingPatternStatus.PATTERN_CONFLICT
                    }
                    rows += PendingPatternRow(review.id, status, if (status == PendingPatternStatus.MATCHED ||
                        status == PendingPatternStatus.LINK_NEEDED) chosen else matches)
                }
            }
            PendingPatternReport(generation, bankId, rows, limited, requiredReviewCount)
        }
    }
}

/** Every unlinked built-in rule and unpaid purchase of [bankId] with the links approval could give it; the engine decides which one a message takes. */
private fun MessagePatternConfiguration.withPlaceholderLinks(bankId: String) = copy(banks = banks.map { bank ->
    if (bank.bankId != bankId) bank else bank.copy(patterns = bank.currentPatterns.map { pattern ->
        val contract = pattern.factContract
        if (contract == null || contract.accountBindings.isNotEmpty() || pattern.roleProfile == null && !pattern.isUnpaidPurchase()) pattern else {
            val account = if (contract.direction == MoneyDirection.INCOMING) PatternAccountRole.DESTINATION else PatternAccountRole.SOURCE
            pattern.copy(factContract = contract.copy(version = 2, accountBindings = listOf(account, PatternAccountRole.CARD)
                .map { PatternAccountBinding(it, BankId(bankId), "0000") }))
        }
    })
})
