package com.baraa.masroof.data.room.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.baraa.masroof.data.room.entity.RawSmsEntity
import com.baraa.masroof.data.room.entity.RawSmsProviderAliasEntity

@Dao
interface RawSmsDao {
    /**
     * Atomic insert gated by unique constraints (id, deviceMessageId, dedupeKey).
     * Returns the row id, or **-1** when ignored due to conflict.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: RawSmsEntity): Long

    @Query("SELECT * FROM raw_sms WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): RawSmsEntity?

    /** Callers keep [ids] under [RoomBatch.MAX_BIND_ARGS]. */
    @Query("SELECT * FROM raw_sms WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<RawSmsEntity>

    /** Callers keep [ids] under [RoomBatch.MAX_BIND_ARGS]. */
    @Query("SELECT id, receivedAtEpochMillis FROM raw_sms WHERE id IN (:ids)")
    suspend fun receivedAtByIds(ids: List<String>): List<RawSmsReceivedAt>

    @Query("SELECT * FROM raw_sms WHERE deviceMessageId = :deviceMessageId LIMIT 1")
    suspend fun findByDeviceMessageId(deviceMessageId: String): RawSmsEntity?

    @Query("SELECT id FROM raw_sms ORDER BY receivedAtEpochMillis ASC, id ASC")
    suspend fun listIdsByReceivedAt(): List<String>

    @Query("SELECT MAX(receivedAtEpochMillis) FROM raw_sms WHERE receivedAtEpochMillis <= :notAfterEpochMillis")
    suspend fun newestReceivedAtEpochMillis(notAfterEpochMillis: Long): Long?

    @Query(
        """
        SELECT r.id FROM raw_sms r
        WHERE NOT EXISTS (SELECT 1 FROM parsed_event p WHERE p.rawSmsId = r.id)
          AND NOT EXISTS (SELECT 1 FROM review_item v WHERE v.rawSmsId = r.id)
        ORDER BY r.receivedAtEpochMillis ASC, r.id ASC
        """,
    )
    suspend fun listIdsAwaitingProcessing(): List<String>

    @Query("SELECT * FROM raw_sms WHERE dedupeKey = :dedupeKey LIMIT 1")
    suspend fun findByDedupeKey(dedupeKey: String): RawSmsEntity?

    @Query(
        """
        SELECT * FROM raw_sms WHERE deviceMessageId = :providerMessageId
           OR id = (SELECT rawSmsId FROM raw_sms_provider_alias WHERE providerMessageId = :providerMessageId)
        """,
    )
    suspend fun findByProviderMessageId(providerMessageId: String): List<RawSmsEntity>

    @Query("SELECT providerMessageId FROM raw_sms_provider_alias WHERE rawSmsId = :rawSmsId ORDER BY providerMessageId ASC")
    suspend fun listProviderAliases(rawSmsId: String): List<String>

    /** The latest row an inbox id names wins; no RawSms row changes. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putProviderAlias(alias: RawSmsProviderAliasEntity)

    @Query(
        """
        SELECT * FROM raw_sms
        WHERE sender = :sender
          AND bodyHash = :bodyHash
          AND receivedAtEpochMillis BETWEEN :fromMillis AND :toMillis
        ORDER BY receivedAtEpochMillis ASC, id ASC
        """,
    )
    suspend fun listSameContent(sender: String, bodyHash: String, fromMillis: Long, toMillis: Long): List<RawSmsEntity>

    @Query(
        """
        SELECT * FROM raw_sms
        WHERE sender = :sender
          AND bodyHash = :bodyHash
          AND receivedAtEpochMillis BETWEEN :fromMillis AND :toMillis
          AND (
            (:requireDeviceMessageIdNull = 1 AND deviceMessageId IS NULL)
            OR
            (:requireDeviceMessageIdNull = 0 AND deviceMessageId IS NOT NULL)
          )
          AND (
            :requireDeviceMessageIdNull = 0
            OR NOT EXISTS (SELECT 1 FROM raw_sms_provider_alias a WHERE a.rawSmsId = raw_sms.id)
          )
        ORDER BY receivedAtEpochMillis ASC, id ASC
        LIMIT 2
        """,
    )
    suspend fun listCrossSourceNearDuplicates(
        sender: String,
        bodyHash: String,
        fromMillis: Long,
        toMillis: Long,
        requireDeviceMessageIdNull: Boolean,
    ): List<RawSmsEntity>
}

/** Projection of [com.baraa.masroof.data.room.entity.RawSmsEntity] for time-only lookups. */
data class RawSmsReceivedAt(val id: String, val receivedAtEpochMillis: Long)
