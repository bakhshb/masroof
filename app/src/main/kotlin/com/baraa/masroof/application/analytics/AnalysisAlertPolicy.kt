package com.baraa.masroof.application.analytics

import com.baraa.masroof.data.analytics.AnalysisAlertRow
import com.baraa.masroof.data.analytics.AnalysisPreferencesRow

internal object AnalysisAlertPolicy {
    /** Payment reminders do not need trustworthy spending figures; mid-import, a paid due could still look unpaid. */
    fun mayGoOut(kind: String, snapshot: AnalysisSnapshot): Boolean =
        snapshot.quality.reasons.none { it == "IMPORT_PENDING" || it == "IMPORT_RUNNING" } &&
            (kind == "DUE" || kind == "PAYMENT" || !snapshot.quality.blocked)
    /** Where the period stands against the purchase limit; the forecast tab and the alerts read the same answer. */
    fun budgetStatus(snapshot: AnalysisSnapshot, budget: Long?): String = when {
        budget == null -> "NONE"
        snapshot.actual > budget -> "ACTUAL"
        snapshot.budgetLower != null && snapshot.budgetLower > budget -> "EXPECTED"
        snapshot.actual.toDouble() >= budget * .8 || (snapshot.total ?: 0) >= budget -> "NEAR"
        else -> "WITHIN"
    }
    fun eligibleForPhone(row: AnalysisAlertRow, snapshot: AnalysisSnapshot, prefs: AnalysisPreferencesRow, now: Long): Boolean =
        prefs.phone && mayGoOut(row.kind, snapshot) && !row.resolved && row.confirmed && !row.read && row.lastNotified == 0L &&
            row.snoozedUntil <= now && row.sourceHash == snapshot.sourceHash && now - snapshot.issuedAt in 0..(6 * 3600_000L) &&
            (row.kind != "BUDGET" || (prefs.enabledAt > 0 && now - prefs.enabledAt >= 7 * 24 * 3600_000L))
    fun evaluate(snapshot: AnalysisSnapshot, candidates: List<AnalysisCandidate>, previous: List<AnalysisAlertRow>,
        prefs: AnalysisPreferencesRow, today: Long): List<AnalysisAlertRow> {
        val now = snapshot.issuedAt
        val current = mutableListOf<AnalysisAlertRow>()
        fun add(id: String, kind: String, title: String, amount: Long, confirmed: Boolean, evidence: String? = null) {
            val old = previous.firstOrNull { it.id == id }
            val continuous = old != null && !old.resolved && now - old.observedAt in 0..(12 * 3600_000L)
            current += (old ?: AnalysisAlertRow(id, kind, title, amount, now, now)).copy(title = title, amount = amount,
                firstSeen = if (kind == "BUDGET" && !continuous) now else minOf(old?.firstSeen ?: now, now),
                observedAt = now, confirmed = confirmed || (kind == "BUDGET" && continuous && now - old.firstSeen >= 6 * 3600_000L),
                resolved = false, sourceHash = snapshot.sourceHash, evidenceId = evidence)
        }
        val status = budgetStatus(snapshot, prefs.budget)
        if (mayGoOut("ACTUAL", snapshot)) prefs.budget?.takeIf { prefs.budgetAlerts && status == "ACTUAL" }?.let {
            add("budget-actual:${snapshot.periodStart}:$it", "ACTUAL", "", snapshot.actual, true)
        }
        if (mayGoOut("BUDGET", snapshot)) prefs.budget?.takeIf { prefs.budgetAlerts && status == "EXPECTED" }?.let {
            add("budget:${snapshot.periodStart}:$it", "BUDGET", "", snapshot.total!!, false)
        }
        if (prefs.dueAlerts && mayGoOut("DUE", snapshot)) snapshot.dues.filter { it.confirmed && it.day != null && it.day in today..(today + prefs.reminderDays) }
            .forEach { add(it.alertId, "DUE", it.name, it.amount, true) }
        if (prefs.paymentAlerts && mayGoOut("PAYMENT", snapshot)) candidates.filter { it.increased }.forEach {
            add("payment:${it.key}:${it.sourceIds.last()}", "PAYMENT", it.name, it.latestAmount, true, it.sourceIds.last())
        }
        return current + previous.filter { old -> current.none { it.id == old.id } }.map { it.copy(resolved = true) }
    }
}
