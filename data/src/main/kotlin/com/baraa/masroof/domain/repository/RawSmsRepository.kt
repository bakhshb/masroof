package com.baraa.masroof.domain.repository

import com.baraa.masroof.domain.model.RawSms
import java.time.Instant

/**
 * Domain-facing RawSms persistence. Implementations live in the data layer.
 *
 * Duplicate-aware insertion supports safe ingestion without creating
 * duplicate evidence rows.
 */
interface RawSmsRepository {
    suspend fun insertIfAbsent(rawSms: RawSms): RawSmsInsertResult

    suspend fun getById(id: String): RawSms?

    /** Batch lookup; missing ids are skipped. Result order is unspecified. */
    suspend fun getByIds(ids: Collection<String>): List<RawSms> =
        ids.distinct().mapNotNull { getById(it) }

    /** Receipt time of each stored id in [ids], without loading SMS bodies. */
    suspend fun receivedAtByIds(ids: Collection<String>): Map<String, java.time.Instant> =
        getByIds(ids).associate { it.id to it.receivedAt }

    suspend fun findByDeviceMessageId(deviceMessageId: String): RawSms?

    /**
     * The rows a provider id names: the one that carries it and the one it is an alias of. Both exist when one of
     * the two ids came from another phone, so the caller compares the message itself.
     */
    suspend fun findByProviderMessageId(providerMessageId: String): List<RawSms> =
        listOfNotNull(findByDeviceMessageId(providerMessageId))

    /** Every provider id that names the stored row [rawSms]: its own and its aliases. */
    suspend fun providerMessageIds(rawSms: RawSms): List<String> = listOfNotNull(rawSms.deviceMessageId)

    /**
     * Records that [providerMessageId] names the already stored row [rawSmsId] in this phone's inbox, and no longer
     * the row it was an alias of before. Does not update any RawSms row.
     */
    suspend fun rememberProviderAlias(providerMessageId: String, rawSmsId: String) = Unit

    /** Every stored row with this sender and body received within [fromInclusive]…[toInclusive], oldest first. */
    suspend fun listSameContent(sender: String, bodyHash: String, fromInclusive: Instant, toInclusive: Instant): List<RawSms> =
        emptyList()

    /**
     * Every stored RawSms id, oldest receipt first. Used by bulk reprocessing so
     * evidence without a ParsedEvent is retried.
     */
    suspend fun listIdsByReceivedAt(): List<String>

    /**
     * Stored RawSms ids with no durable processing outcome yet (neither a ParsedEvent nor
     * a review row), oldest receipt first. Captured evidence whose processing was lost to
     * process death is found here and rescheduled.
     */
    suspend fun listIdsAwaitingProcessing(): List<String> = emptyList()

    /** Receipt time of the newest stored SMS not after [notAfter], or null when there is none. */
    suspend fun newestReceivedAt(notAfter: java.time.Instant): java.time.Instant? = null

    /**
     * Live↔historical near-duplicates: same sender + bodyHash within
     * [fromInclusive]…[toInclusive], opposite deviceMessageId nullness; up to two rows
     * so capture can tell a unique twin from an ambiguous pair. Ordered by receipt
     * time, then id. A live-row lookup skips rows that already carry a provider alias.
     *
     * @param lookingForLiveRow when true, match rows with null deviceMessageId
     * (incoming is historical). When false, match rows with non-null
     * deviceMessageId (incoming is live).
     */
    suspend fun listCrossSourceNearDuplicates(
        sender: String,
        bodyHash: String,
        fromInclusive: Instant,
        toInclusive: Instant,
        lookingForLiveRow: Boolean,
    ): List<RawSms>
}

/**
 * Explicit outcome for expected duplicate detection (not exceptional).
 */
sealed interface RawSmsInsertResult {
    data object Inserted : RawSmsInsertResult

    data object AlreadyExists : RawSmsInsertResult
}
