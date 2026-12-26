package com.baraa.masroof.data.repository

import com.baraa.masroof.data.room.DatabaseAccessGate
import com.baraa.masroof.data.room.dao.ProcessingRetryDao
import com.baraa.masroof.data.room.dao.RoomBatch
import com.baraa.masroof.data.room.entity.ProcessingRetryEntity
import com.baraa.masroof.domain.model.ProcessingRetryMode
import com.baraa.masroof.domain.repository.ProcessingRetryRepository
import java.time.Instant

class RoomProcessingRetryRepository(
    private val dao: ProcessingRetryDao,
    private val accessGate: DatabaseAccessGate = DatabaseAccessGate(),
) : ProcessingRetryRepository {
    override suspend fun markRequired(rawSmsId: String, createdAt: Instant, mode: ProcessingRetryMode): Unit = accessGate.withAccess<Unit> {
        dao.upsert(entity(rawSmsId, createdAt, mode))
    }

    override suspend fun markRequired(
        rawSmsIds: List<String>,
        createdAt: Instant,
        mode: ProcessingRetryMode,
    ): Unit = accessGate.withAccess<Unit> {
        if (rawSmsIds.isEmpty()) return@withAccess
        dao.upsertAllAtomic(rawSmsIds.distinct().map { entity(it, createdAt, mode) })
    }

    override suspend fun clear(rawSmsIds: List<String>): Unit = accessGate.withAccess<Unit> {
        when (rawSmsIds.size) {
            0 -> Unit
            // A complete live pass clears its one id; a single delete is already atomic.
            1 -> dao.delete(rawSmsIds.single())
            else -> dao.deleteAllAtomic(rawSmsIds)
        }
    }

    override suspend fun marks(rawSmsIds: List<String>): Map<String, Instant> = accessGate.withAccess {
        rawSmsIds.distinct().chunked(RoomBatch.MAX_BIND_ARGS).flatMap { dao.listByRawSmsIds(it) }
            .associate { it.rawSmsId to Instant.ofEpochMilli(it.createdAtEpochMillis) }
    }

    override suspend fun clear(marks: Map<String, Instant>): Unit = accessGate.withAccess<Unit> {
        if (marks.isNotEmpty()) dao.deleteMarksAtomic(marks.mapValues { it.value.toEpochMilli() })
    }

    override suspend fun listRetryableRawSmsIds(): List<String> = accessGate.withAccess {
        dao.listRetryableRawSmsIds()
    }

    override suspend fun listRetryableRawSmsIds(mode: ProcessingRetryMode): List<String> = accessGate.withAccess {
        dao.listRetryableRawSmsIdsByMode(mode.name)
    }

    private fun entity(rawSmsId: String, createdAt: Instant, mode: ProcessingRetryMode) =
        ProcessingRetryEntity(
            rawSmsId = rawSmsId,
            createdAtEpochMillis = createdAt.toEpochMilli(),
            mode = mode.name,
        )
}
