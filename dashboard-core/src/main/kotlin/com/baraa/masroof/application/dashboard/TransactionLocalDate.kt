package com.baraa.masroof.application.dashboard

import com.baraa.masroof.domain.assembly.BankTransactionTimePolicy
import com.baraa.masroof.domain.model.FinancialTransaction
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * The civil date of a bank movement, a salary period or a due date, always in
 * [BankTransactionTimePolicy.RIYADH]: a late-evening purchase stays on its own day when the phone travels.
 */
object TransactionLocalDate {
    val zone: ZoneId get() = BankTransactionTimePolicy.RIYADH

    // Invalid ids are cached too (as Optional.empty), so a bad stored zone is not re-parsed for every row.
    private val parsed = ConcurrentHashMap<String, java.util.Optional<ZoneId>>()

    fun storedZoneOrNull(tx: FinancialTransaction): ZoneId? {
        val id = tx.occurredAtZone ?: return null
        return parsed.getOrPut(id) { java.util.Optional.ofNullable(id.takeIf { it.isNotBlank() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }) }.orElse(null)
    }

    fun of(instant: Instant): LocalDate = instant.atZone(zone).toLocalDate()

    fun today(): LocalDate = of(Instant.now())
}
