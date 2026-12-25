package com.baraa.masroof.application.ingestion

import com.baraa.masroof.application.logging.AppLogCategories
import com.baraa.masroof.application.logging.AppLogFormatting
import com.baraa.masroof.application.logging.AppLog
import com.baraa.masroof.bank.BankRoutingResult
import com.baraa.masroof.bank.BankSmsRegistry
import com.baraa.masroof.domain.model.Bank
import com.baraa.masroof.domain.model.RawSms
import com.baraa.masroof.domain.repository.RawSmsInsertResult
import com.baraa.masroof.domain.repository.RawSmsRepository
import com.baraa.masroof.sms.model.ProviderSmsRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant

/**
 * Capture boundary: route bank → dedupe → persist immutable [RawSms] evidence.
 *
 * Returns as soon as the row is durable so long processing
 * ([ProcessStoredSmsUseCase]) can run later or elsewhere. Never parses, resolves
 * ownership, reconciles, or touches the dashboard. Idempotent: re-capturing the same
 * SMS (or its cross-source twin) is [BankSmsCaptureResult.Duplicate].
 */
class CaptureBankSmsUseCase(
    private val rawSmsRepository: RawSmsRepository,
    private val bankSmsRegistry: BankSmsRegistry,
    private val appLogService: AppLog,
) {
    private val insertMutex = Mutex()

    fun requireSupportedBank(bank: Bank) {
        require(bankSmsRegistry.adapterFor(bank) != null) { "Bank scope is not registered" }
    }

    /** [inbox] comes with an inbox row; without it every stored inbox id is trusted. An inbox that cannot answer is a failed capture. */
    suspend fun capture(rawSms: RawSms, logOutcome: Boolean = true,
        bankScopes: Set<Bank>? = null, inbox: InboxView? = null): BankSmsCaptureResult {
        bankScopes?.let { require(it.isNotEmpty()); it.forEach(::requireSupportedBank) }
        val route = try {
            bankSmsRegistry.route(rawSms.sender, rawSms.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failed(rawSms, e, logOutcome)
        }
        // Scope filters evidence; it never selects an adapter or resolves a collision.
        if (bankScopes != null && !when (route) {
                is BankRoutingResult.Matched -> route.adapter.bank in bankScopes
                is BankRoutingResult.Ambiguous -> route.banks.any { it in bankScopes }
                is BankRoutingResult.SuspectedBank, is BankRoutingResult.NotMatched -> false
            }) return BankSmsCaptureResult.NotRelevant(reason = "outside_bank_scope")
        if (route is BankRoutingResult.NotMatched) {
            if (logOutcome) {
                appLogService.info(
                    AppLogCategories.INGEST,
                    "Ignored non-bank SMS from ${AppLogFormatting.maskSender(rawSms.sender)} (${route.reason})",
                )
            }
            return BankSmsCaptureResult.NotRelevant(reason = route.reason)
        }

        val stored = try {
            insertMutex.withLock { storeUnlessKnown(rawSms, inbox) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return failed(rawSms, e, logOutcome)
        }

        if (logOutcome) {
            appLogService.info(
                AppLogCategories.INGEST,
                "${if (stored == null) "Duplicate" else "Inserted"} SMS from ${AppLogFormatting.maskSender(rawSms.sender)}",
            )
        }
        return if (stored == null) BankSmsCaptureResult.Duplicate else BankSmsCaptureResult.Captured(rawSms = stored, route = route)
    }

    private fun failed(rawSms: RawSms, e: Exception, logOutcome: Boolean): BankSmsCaptureResult.Failed {
        if (logOutcome) {
            appLogService.error(
                AppLogCategories.INGEST,
                "Ingest failed for ${AppLogFormatting.maskSender(rawSms.sender)} (${e.javaClass.simpleName})",
            )
        }
        return BankSmsCaptureResult.Failed(message = e.message ?: e::class.java.simpleName, cause = e)
    }

    /**
     * Stores [rawSms] unless it is already stored, directly or as a cross-source twin; the stored row, or null.
     *
     * An inbox id names a message only in this phone's inbox, and a restored row can carry another phone's id. So the
     * row an id names counts only when it is the same message and no other id holds it here, and an equal row this
     * inbox does not hold is what this copy is (a live SMS, or a message from another phone): the first copy claims
     * it, its id is stored as an alias and the RawSms row is not rewritten. A claimed row is held here, so the next
     * equal copy is stored as its own RawSms.
     */
    private suspend fun storeUnlessKnown(rawSms: RawSms, inbox: InboxView?): RawSms? {
        val providerId = rawSms.deviceMessageId?.takeIf { it.isNotBlank() }
            ?: return rawSms.takeIf { !hasInboxTwin(rawSms) && insert(rawSms) }
        val named = rawSmsRepository.findByProviderMessageId(providerId)
        if (named.any { it.isSameMessage(rawSms.sender, rawSms.body, rawSms.receivedAt, inbox?.row?.arrivedAt) &&
                holder(it, providerId, inbox) == providerId }) return null
        val known = listOfNotNull(rawSms.receivedAt, inbox?.row?.arrivedAt).distinct()
            .firstNotNullOfOrNull { nearestNotHeld(rawSms, it, inbox) }
            ?: sameContent(rawSms, rawSms.receivedAt, CROSS_SOURCE_UNIQUE_SKEW_TOLERANCE)
                .filter { it.deviceMessageId == null && holder(it, providerId, inbox) == null }.singleOrNull()
        if (known != null) {
            rawSmsRepository.rememberProviderAlias(providerId, known.id)
            return null
        }
        if (named.isEmpty()) return rawSms.takeIf { insert(it) }
        // The id is taken by another message. If the alias write is lost, the next scan claims this row again.
        val renamed = withFreeId(rawSms, providerId)
        if (!insert(renamed)) return null
        rawSmsRepository.rememberProviderAlias(providerId, renamed.id)
        return renamed
    }

    private suspend fun insert(rawSms: RawSms): Boolean =
        rawSmsRepository.insertIfAbsent(rawSms) == RawSmsInsertResult.Inserted

    /** `android-sms:7#2`: a reused id never touches the row, the decisions or the transactions of the first one. */
    private suspend fun withFreeId(rawSms: RawSms, providerId: String): RawSms {
        var number = 2
        while (rawSmsRepository.getById("${rawSms.id}#$number") != null) number++
        return rawSms.copy(id = "${rawSms.id}#$number", deviceMessageId = "$providerId#$number")
    }

    /** The nearest stored row equal to [rawSms] around [at] that this phone's inbox holds under none of the row's ids. */
    private suspend fun nearestNotHeld(rawSms: RawSms, at: Instant, inbox: InboxView?): RawSms? =
        sameContent(rawSms, at, CROSS_SOURCE_RECEIVED_AT_TOLERANCE)
            .sortedWith(compareBy({ Duration.between(it.receivedAt, at).abs() }, { it.id }))
            .firstOrNull { holder(it, rawSms.deviceMessageId, inbox) == null }

    /**
     * The id under which this phone's inbox holds [stored] now, or null: the row's own id, then its aliases in order.
     * Only one id holds a row, so another equal message whose id also names it is stored as its own. An id whose
     * message fits a live row only loosely does not hold it when that message is exactly another stored row.
     */
    private suspend fun holder(stored: RawSms, providerId: String?, inbox: InboxView?): String? {
        val ids = rawSmsRepository.providerMessageIds(stored)
        if (inbox == null) return ids.firstOrNull { it == providerId } ?: ids.firstOrNull()
        return ids.firstOrNull { id ->
            inbox.find(id)?.let { stored.isSameMessage(it) && !isExactlyAnotherRow(it, stored, inbox) } == true
        }
    }

    /** True when [message], further than the exact window from [stored], is within it of an equal row no other id holds here. */
    private suspend fun isExactlyAnotherRow(message: ProviderSmsRecord, stored: RawSms, inbox: InboxView): Boolean {
        if (stored.isSameMessage(message, CROSS_SOURCE_RECEIVED_AT_TOLERANCE)) return false
        return listOfNotNull(message.receivedAt, message.arrivedAt).distinct()
            .flatMap { sameContent(stored, it, CROSS_SOURCE_RECEIVED_AT_TOLERANCE) }
            .any { other ->
                rawSmsRepository.providerMessageIds(other).none { id ->
                    id != message.providerMessageId &&
                        inbox.find(id)?.let { other.isSameMessage(it, CROSS_SOURCE_RECEIVED_AT_TOLERANCE) } == true
                }
            }
    }

    /**
     * The stored time is one of the inbox row's two times: the network's, or the arrival that older imports stored.
     * A live row may be as far from them as the match that claims one; a repeat of the text later is another message.
     */
    private fun RawSms.isSameMessage(sender: String, body: String, vararg clocks: Instant?, tolerance: Duration = ownTolerance): Boolean =
        this.sender == sender && this.body == body &&
            clocks.any { it != null && Duration.between(receivedAt, it).abs() <= tolerance }

    private fun RawSms.isSameMessage(message: ProviderSmsRecord, tolerance: Duration = ownTolerance): Boolean =
        isSameMessage(message.sender, message.body, message.receivedAt, message.arrivedAt, tolerance = tolerance)

    private val RawSms.ownTolerance: Duration
        get() = if (deviceMessageId == null) CROSS_SOURCE_UNIQUE_SKEW_TOLERANCE else CROSS_SOURCE_RECEIVED_AT_TOLERANCE

    /** True when a live [rawSms] is already stored from the inbox. */
    private suspend fun hasInboxTwin(rawSms: RawSms): Boolean {
        val twins = sameContent(rawSms, rawSms.receivedAt, CROSS_SOURCE_UNIQUE_SKEW_TOLERANCE).filter { it.deviceMessageId != null }
        return twins.size == 1 || twins.any { it.isSameMessage(rawSms.sender, rawSms.body, rawSms.receivedAt) }
    }

    private suspend fun sameContent(rawSms: RawSms, at: Instant, tolerance: Duration): List<RawSms> =
        rawSmsRepository.listSameContent(rawSms.sender, rawSms.bodyHash, at.minus(tolerance), at.plus(tolerance))

    companion object {
        /**
         * Maximum |live receipt − historical DATE| that always counts as one SMS.
         * Same-source rows are never merged by this window alone.
         */
        val CROSS_SOURCE_RECEIVED_AT_TOLERANCE: Duration = Duration.ofSeconds(5)

        /**
         * Residual provider/device skew beyond the 5-second window. A match counts
         * only when exactly one opposite-source twin falls inside it; for an inbox
         * copy, one this phone's inbox does not hold. Two minutes is enough for a
         * late inbox clock and too short to treat a repeated notification as the
         * same SMS.
         */
        val CROSS_SOURCE_UNIQUE_SKEW_TOLERANCE: Duration = Duration.ofMinutes(2)
    }
}

/** This phone's inbox while one of its rows is captured: [row] itself, and the message it holds now under any other id, asked for once. */
class InboxView(val row: ProviderSmsRecord, private val ask: suspend (providerMessageId: String) -> ProviderSmsRecord?) {
    private val answers = mutableMapOf<String?, ProviderSmsRecord?>(row.providerMessageId to row)

    suspend fun find(providerMessageId: String): ProviderSmsRecord? {
        if (providerMessageId !in answers) answers[providerMessageId] = ask(providerMessageId)
        return answers[providerMessageId]
    }
}

/** Outcome of [CaptureBankSmsUseCase.capture]. Expected cases are values, not exceptions. */
sealed interface BankSmsCaptureResult {
    /** No registered bank adapter claimed the sender; nothing persisted. */
    data class NotRelevant(val reason: String) : BankSmsCaptureResult

    /** Already present as RawSms evidence (same row, cross-source twin, or a message from another phone). */
    data object Duplicate : BankSmsCaptureResult

    /**
     * Newly persisted evidence; [rawSms] is the row as stored, whose id differs when the inbox reused one. [route] is [BankRoutingResult.Matched],
     * [BankRoutingResult.Ambiguous], or [BankRoutingResult.SuspectedBank].
     */
    data class Captured(
        val rawSms: RawSms,
        val route: BankRoutingResult,
    ) : BankSmsCaptureResult {
        init {
            require(route !is BankRoutingResult.NotMatched) { "Captured evidence must have a bank route" }
        }

        val rawSmsId: String get() = rawSms.id
    }

    /** Persisting the RawSms failed; nothing is stored. */
    data class Failed(
        val message: String,
        val cause: Throwable? = null,
    ) : BankSmsCaptureResult
}
