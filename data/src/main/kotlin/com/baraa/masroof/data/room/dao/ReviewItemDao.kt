package com.baraa.masroof.data.room.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.baraa.masroof.data.room.entity.ReviewItemEntity

@Dao
interface ReviewItemDao {
    @Query("SELECT * FROM review_item WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ReviewItemEntity?

    @Query("SELECT * FROM review_item WHERE rawSmsId = :rawSmsId LIMIT 1")
    suspend fun findByRawSmsId(rawSmsId: String): ReviewItemEntity?

    /** Callers keep [rawSmsIds] under [RoomBatch.MAX_BIND_ARGS]. */
    @Query("SELECT * FROM review_item WHERE rawSmsId IN (:rawSmsIds)")
    suspend fun findByRawSmsIds(rawSmsIds: List<String>): List<ReviewItemEntity>

    @Query("SELECT * FROM review_item WHERE status = :status ORDER BY createdAtEpochMillis, id")
    suspend fun listByStatus(status: String): List<ReviewItemEntity>

    @Query("SELECT COUNT(*) FROM review_item WHERE status = :status")
    suspend fun countByStatus(status: String): Int

    @Query("SELECT * FROM review_item ORDER BY createdAtEpochMillis, id")
    suspend fun listAll(): List<ReviewItemEntity>

    @Query(
        """
        SELECT * FROM review_item
        WHERE status = 'RESOLVED' AND resolutionKind = 'USER_NON_FINANCIAL'
        ORDER BY resolvedAtEpochMillis DESC, id
        """,
    )
    suspend fun listIgnored(): List<ReviewItemEntity>

    /**
     * REQUIRED rows whose encoded reasons contain [reason], oldest RawSms receipt first.
     * RESOLVED rows are excluded, including an explicit user resolution. The caller
     * decodes the reasons to decide the exact match.
     */
    @Query(
        """
        SELECT v.rawSmsId AS rawSmsId, v.reasons AS reasons FROM review_item v
        INNER JOIN raw_sms r ON r.id = v.rawSmsId
        WHERE v.status = 'REQUIRED'
          AND v.resolutionKind IS NULL
          AND instr(v.reasons, :reason) > 0
        ORDER BY r.receivedAtEpochMillis ASC, r.id ASC
        """,
    )
    suspend fun listRequiredReasonsContaining(reason: String): List<ReviewRawSmsReasons>

    /** Only an automatic settlement is reopened; a user's resolution never is. */
    @Query(
        """
        UPDATE review_item SET status = 'REQUIRED', updatedAtEpochMillis = :updatedAtEpochMillis,
          resolvedAtEpochMillis = NULL, resolutionKind = NULL, resolvedTransactionId = NULL
        WHERE rawSmsId = :rawSmsId AND status = 'RESOLVED' AND resolutionKind = :resolutionKind
        """,
    )
    suspend fun reopen(rawSmsId: String, resolutionKind: String, updatedAtEpochMillis: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ReviewItemEntity): Long

    @Query(
        """
        UPDATE review_item SET
          kind = :kind,
          status = :status,
          reasons = :reasons,
          updatedAtEpochMillis = :updatedAtEpochMillis,
          resolvedAtEpochMillis = :resolvedAtEpochMillis,
          resolutionKind = :resolutionKind,
          resolvedTransactionId = :resolvedTransactionId
        WHERE id = :id
        """,
    )
    suspend fun updateRow(
        id: String,
        kind: String,
        status: String,
        reasons: String,
        updatedAtEpochMillis: Long,
        resolvedAtEpochMillis: Long?,
        resolutionKind: String?,
        resolvedTransactionId: String?,
    ): Int

    /** The user restored this message (its latest outcome decision) and no transaction links it. */
    @Query(
        "SELECT COALESCE((" + LATEST_OUTCOME_KIND_SQL + "(d.rawSmsId = :rawSmsId OR d.pairedRawSmsId = :rawSmsId)" +
            " ORDER BY d.sequence DESC LIMIT 1), '') = 'RESTORE'" +
            " AND NOT EXISTS (SELECT 1 FROM financial_transaction_raw_sms_link l WHERE l.rawSmsId = :rawSmsId)",
    )
    suspend fun isRestoredUnposted(rawSmsId: String): Boolean

    @Transaction
    suspend fun upsertRequired(entity: ReviewItemEntity): ReviewItemEntity {
        val inserted = insertIfAbsent(entity)
        if (inserted != -1L) {
            return entity
        }
        val stored = findByRawSmsId(entity.rawSmsId)
            ?: getById(entity.id)
            ?: return entity

        // Durable history: a RESOLVED row stays, except a restored message nothing was posted for. No list would show it.
        val existing = when {
            stored.status != "RESOLVED" -> stored
            isRestoredUnposted(stored.rawSmsId) ->
                stored.copy(resolvedAtEpochMillis = null, resolutionKind = null, resolvedTransactionId = null)
            else -> return stored
        }

        if (existing.status == entity.status &&
            existing.kind == entity.kind &&
            existing.reasons == entity.reasons
        ) {
            return existing
        }
        updateRow(
            id = existing.id,
            kind = entity.kind,
            status = entity.status,
            reasons = entity.reasons,
            updatedAtEpochMillis = entity.updatedAtEpochMillis,
            resolvedAtEpochMillis = existing.resolvedAtEpochMillis,
            resolutionKind = existing.resolutionKind,
            resolvedTransactionId = existing.resolvedTransactionId,
        )
        return existing.copy(
            kind = entity.kind,
            status = entity.status,
            reasons = entity.reasons,
            updatedAtEpochMillis = entity.updatedAtEpochMillis,
        )
    }

    /**
     * Resolve only when the row is still REQUIRED. Returns rows updated (0 or 1).
     */
    @Query(
        """
        UPDATE review_item SET
          status = :status,
          updatedAtEpochMillis = :updatedAtEpochMillis,
          resolvedAtEpochMillis = :resolvedAtEpochMillis,
          resolutionKind = :resolutionKind,
          resolvedTransactionId = :resolvedTransactionId
        WHERE id = :id AND status = 'REQUIRED'
        """,
    )
    suspend fun resolveIfRequired(
        id: String,
        status: String,
        resolutionKind: String,
        resolvedAtEpochMillis: Long,
        resolvedTransactionId: String?,
        updatedAtEpochMillis: Long,
    ): Int

    @Transaction
    suspend fun markResolvedAtomic(
        id: String,
        status: String,
        resolutionKind: String,
        resolvedAtEpochMillis: Long,
        resolvedTransactionId: String?,
        updatedAtEpochMillis: Long,
    ): ReviewItemEntity? {
        val existing = getById(id) ?: return null
        // The report was built before the restore: only a transaction or the user closes a restored message.
        if (resolutionKind == "AUTO_NO_LONGER_REQUIRED" && isRestoredUnposted(existing.rawSmsId)) return null
        if (existing.status == "RESOLVED") {
            val overridesIgnore = resolutionKind == "USER_NON_FINANCIAL" &&
                (existing.resolutionKind != resolutionKind || existing.resolvedTransactionId != resolvedTransactionId)
            val upgradesAutomatic = existing.resolutionKind == "AUTO_NO_LONGER_REQUIRED" &&
                resolutionKind != "AUTO_NO_LONGER_REQUIRED"
            if (!overridesIgnore && !upgradesAutomatic) return existing

            // Explicit ignore wins first and clears old linkage; only an auto-settlement
            // upgrade retains its transaction id when the new command supplies none.
            val transactionId = if (!overridesIgnore && upgradesAutomatic) {
                resolvedTransactionId ?: existing.resolvedTransactionId
            } else resolvedTransactionId
            updateRow(
                id = id,
                kind = existing.kind,
                status = status,
                reasons = existing.reasons,
                updatedAtEpochMillis = updatedAtEpochMillis,
                resolvedAtEpochMillis = resolvedAtEpochMillis,
                resolutionKind = resolutionKind,
                resolvedTransactionId = transactionId,
            )
            return existing.copy(
                status = status,
                updatedAtEpochMillis = updatedAtEpochMillis,
                resolvedAtEpochMillis = resolvedAtEpochMillis,
                resolutionKind = resolutionKind,
                resolvedTransactionId = transactionId,
            )
        }
        val updated = resolveIfRequired(
            id = id,
            status = status,
            resolutionKind = resolutionKind,
            resolvedAtEpochMillis = resolvedAtEpochMillis,
            resolvedTransactionId = resolvedTransactionId,
            updatedAtEpochMillis = updatedAtEpochMillis,
        )
        if (updated == 0) return null
        return existing.copy(
            status = status,
            updatedAtEpochMillis = updatedAtEpochMillis,
            resolvedAtEpochMillis = resolvedAtEpochMillis,
            resolutionKind = resolutionKind,
            resolvedTransactionId = resolvedTransactionId,
        )
    }
}

/** Projection of a review row's RawSms id and its encoded reasons. */
data class ReviewRawSmsReasons(val rawSmsId: String, val reasons: String)
