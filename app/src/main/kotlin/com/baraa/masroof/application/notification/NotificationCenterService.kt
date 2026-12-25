package com.baraa.masroof.application.notification

class NotificationCenterService(
    private val preferencesRepository: NotificationPreferencesRepository,
) {
    fun build(snapshot: NotificationCenterSnapshot): NotificationCenterResult {
        val candidates = buildCandidates(snapshot)
        pruneStaleReadIds(candidates.associateBy { it.id })

        val readIds = preferencesRepository.getReadIds()
        val items = candidates.map { candidate ->
            candidate.copy(isRead = readKey(candidate) in readIds)
        }
        return NotificationCenterResult(
            items = items,
            unreadCount = items.count { !it.isRead },
        )
    }

    fun markRead(item: NotificationItem) {
        preferencesRepository.markRead(readKey(item))
    }

    /** A notice whose count can grow is read up to the count seen, so it lights again when more arrive. */
    private fun readKey(item: NotificationItem): String =
        if (item.type in GROWING_TYPES) "${item.id}$SEEN_COUNT_SEPARATOR${item.count}" else item.id

    private fun buildCandidates(snapshot: NotificationCenterSnapshot): List<NotificationItem> {
        val items = mutableListOf<NotificationItem>()

        if (!snapshot.smsPermissionGranted) {
            items += NotificationItem(
                id = ID_SMS_PERMISSION,
                type = NotificationType.SMS_PERMISSION,
                action = NotificationAction.REQUEST_SMS_PERMISSION,
            )
        }

        if (snapshot.reviewRequiredCount > 0) {
            items += NotificationItem(
                id = ID_REVIEW_REQUIRED,
                type = NotificationType.REVIEW_REQUIRED,
                count = snapshot.reviewRequiredCount,
                action = NotificationAction.OPEN_REVIEW,
            )
        }

        if (snapshot.unregisteredCardCount > 0) {
            items += NotificationItem(
                id = ID_UNREGISTERED_CARDS,
                type = NotificationType.UNREGISTERED_CARDS,
                count = snapshot.unregisteredCardCount,
                action = NotificationAction.OPEN_SETTINGS_CARDS,
            )
        }

        if (snapshot.unregisteredAccountCount > 0) {
            items += NotificationItem(
                id = ID_UNREGISTERED_ACCOUNTS,
                type = NotificationType.UNREGISTERED_ACCOUNTS,
                count = snapshot.unregisteredAccountCount,
                action = NotificationAction.OPEN_SETTINGS_ACCOUNTS,
            )
        }

        if (snapshot.excludedForeignCurrencyCount > 0) {
            items += NotificationItem(
                id = foreignCurrencyId(snapshot.periodKey),
                type = NotificationType.FOREIGN_CURRENCY,
                count = snapshot.excludedForeignCurrencyCount,
                periodLabel = snapshot.periodLabel,
                action = NotificationAction.MARK_READ_ONLY,
            )
        }

        snapshot.updateReadyVersion?.let { version ->
            items += NotificationItem(
                id = updateReadyId(version),
                type = NotificationType.APP_UPDATE_READY,
                updateVersion = version,
                action = NotificationAction.OPEN_SETTINGS_ABOUT,
            )
        } ?: snapshot.updateAvailableVersion?.let { version ->
            items += NotificationItem(
                id = updateAvailableId(version),
                type = NotificationType.APP_UPDATE_AVAILABLE,
                updateVersion = version,
                action = NotificationAction.OPEN_SETTINGS_ABOUT,
            )
        }

        return items
    }

    private fun pruneStaleReadIds(active: Map<String, NotificationItem>) {
        val readIds = preferencesRepository.getReadIds()
        // A foreign-currency notice belongs to one period; browsing another period must not forget it was read.
        // Only the newest periods are kept, so the stored set stays bounded.
        val keptPeriods = readIds.mapNotNull(::foreignCurrencyPeriodStart)
            .sortedDescending()
            .take(MAX_KEPT_FOREIGN_CURRENCY_PERIODS)
            .toSet()
        val pruned = readIds.mapNotNullTo(mutableSetOf()) { entry ->
            val item = active[entry.substringBefore(SEEN_COUNT_SEPARATOR)]
            when {
                // The seen count follows the count down; an id stored without one counts as seeing today's.
                item != null && item.type in GROWING_TYPES -> {
                    val seen = entry.substringAfter(SEEN_COUNT_SEPARATOR, "").toIntOrNull() ?: item.count
                    readKey(item.copy(count = minOf(seen, item.count)))
                }
                item != null -> entry
                else -> entry.takeIf { foreignCurrencyPeriodStart(it)?.let { start -> start in keptPeriods } == true }
            }
        }
        if (pruned != readIds) {
            preferencesRepository.setReadIds(pruned)
        }
    }

    // Old ids carried a translated period title; only the period-start form survives pruning.
    private fun foreignCurrencyPeriodStart(id: String): java.time.LocalDate? =
        if (!id.startsWith(FOREIGN_CURRENCY_PREFIX)) null
        else runCatching { java.time.LocalDate.parse(id.removePrefix(FOREIGN_CURRENCY_PREFIX)) }.getOrNull()

    companion object {
        const val ID_SMS_PERMISSION: String = "sms_permission"
        const val ID_REVIEW_REQUIRED: String = "review_required"
        const val ID_UNREGISTERED_CARDS: String = "unregistered_cards"
        const val ID_UNREGISTERED_ACCOUNTS: String = "unregistered_accounts"

        private const val SEEN_COUNT_SEPARATOR = '#'
        private val GROWING_TYPES = setOf(
            NotificationType.REVIEW_REQUIRED,
            NotificationType.UNREGISTERED_CARDS,
            NotificationType.UNREGISTERED_ACCOUNTS,
        )

        private const val FOREIGN_CURRENCY_PREFIX: String = "foreign_currency:"

        /** Read foreign-currency notices kept for periods not currently shown (about a year of salary periods). */
        internal const val MAX_KEPT_FOREIGN_CURRENCY_PERIODS: Int = 12

        fun foreignCurrencyId(periodKey: String): String = "$FOREIGN_CURRENCY_PREFIX$periodKey"

        fun updateAvailableId(version: String): String = "update_available:$version"

        fun updateReadyId(version: String): String = "update_ready:$version"
    }
}
